package io.pulse.core;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 告警引擎：阈值判定、持续超标防抖、静音抑制与补报、服务退出/重启检测。
 *
 * <p>只依赖「系统指标 + 服务列表 + 配置」，不关心数据是从本机采集还是别的
 * 采集器推来的，所以采集层与 Web 层可以各自独立部署。
 *
 * <p>多主机：一个引擎实例只管一台机器，并且所有对外暴露的 key 都带
 * {@code <host>|} 前缀（如 {@code web-01|svc:runtime:java:/opt/pay/app.jar:cpu}）。
 * 两台机器跑同一个 jar 时 key 不会互相覆盖，前端/通知/事件流都能按主机区分。
 */
public final class AlertEngine {

    /** 一次静音操作的返回结果（Java 8 无 record，用不可变类等价替代）。 */
    public static final class MuteResult {
        private final double until;
        private final int restored;

        public MuteResult(double until, int restored) {
            this.until = until;
            this.restored = restored;
        }

        public double until() {
            return until;
        }

        public int restored() {
            return restored;
        }
    }

    /** 服务上一帧的进程集合与监控状态（label 用于「已退出」时还能叫出名字）。 */
    private static final class Life {
        private final Set<Integer> pids;
        private final boolean watched;
        private final String label;

        Life(Set<Integer> pids, boolean watched, String label) {
            this.pids = pids;
            this.watched = watched;
            this.label = label;
        }

        Set<Integer> pids() {
            return pids;
        }

        boolean watched() {
            return watched;
        }

        String label() {
            return label;
        }
    }

    private final Config config;
    /** 主机名：仅用于给告警 key 加前缀，空串表示不加固（单机/旧调用方）。 */
    private final String host;

    private final Deque<Map<String, Object>> events = new ArrayDeque<>();
    private long eventSeq;
    private final Map<String, Double> notifyAt = new HashMap<>();
    private final Map<String, String> active = new HashMap<>();
    private final Map<String, Double> aboveSince = new HashMap<>();
    private final Map<String, Life> life = new HashMap<>();
    /** 静音期间被抑制的告警（key -> 事件），解除静音时汇总补报一次。 */
    private final Map<String, Map<String, Object>> suppressed = new LinkedHashMap<>();
    private boolean muted;

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    public AlertEngine(Config config) {
        this(config, "");
    }

    public AlertEngine(Config config, String host) {
        this.config = config;
        this.host = host == null ? "" : host.trim();
    }

    public String host() {
        return host;
    }

    /** 告警 key 的主机作用域：{@code web-01|svc:...}；没有主机名时保持原样（兼容单机）。 */
    private String k(String key) {
        return host.isEmpty() ? key : host + "|" + key;
    }

    /** 静音状态由 Hub 统一写入，保证多主机在同一时刻静音 / 解除。 */
    public synchronized void setMuted(boolean on) {
        this.muted = on;
    }

    public synchronized boolean muted() {
        return System.currentTimeMillis() / 1000.0 < config.muteUntil();
    }

    public synchronized List<Map<String, Object>> recentEvents(int limit) {
        List<Map<String, Object>> all = new ArrayList<>(events);
        int from = Math.max(0, all.size() - limit);
        return new ArrayList<>(all.subList(from, all.size()));
    }

    // ------------------------------------------------------------------ 评估

    public synchronized List<Map<String, Object>> evaluate(
            Map<String, Object> system, List<Map<String, Object>> services) {

        Map<String, Object> th = config.thresholds();
        double now = System.currentTimeMillis() / 1000.0;
        double sustain = M.d(th.get("sustain_seconds"), 0);
        boolean nowMuted = now < config.muteUntil();
        if (muted && !nowMuted) {
            // 静音自然到期：补一条汇总，让用户知道这期间漏掉了什么
            flushMuted();
        }
        muted = nowMuted;

        List<Map<String, Object>> activeAlerts = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        Map<String, Object> mem = M.asMap(system.get("mem"));
        Map<String, Object> disk = M.asMap(system.get("disk"));
        check(k("system_cpu"), "系统 CPU 使用率", M.d(system.get("cpu"), 0),
                M.d(th.get("system_cpu"), 0), "%", now, sustain, activeAlerts, seenKeys, "");
        check(k("system_mem"), "系统内存使用率", mem == null ? 0 : M.d(mem.get("percent"), 0),
                M.d(th.get("system_mem"), 0), "%", now, sustain, activeAlerts, seenKeys, "");
        check(k("disk"), "磁盘使用率", disk == null ? 0 : M.d(disk.get("percent"), 0),
                M.d(th.get("disk"), 0), "%", now, sustain, activeAlerts, seenKeys, "");

        boolean alertAll = M.b(th.get("alert_all_services"), false);
        for (Map<String, Object> s : services) {
            boolean watched = M.b(s.get("watched"), false);
            boolean systemSvc = M.b(s.get("system"), false);
            if (!(watched || (alertAll && !systemSvc))) {
                continue;
            }
            String id = idOf(s);
            String label = M.s(s.get("name"), id);
            Map<String, Object> sth = M.asMap(s.get("thresholds"));
            double cpuTh = sth == null ? M.d(th.get("service_cpu"), 0) : M.d(sth.get("cpu"), 0);
            double memTh = sth == null ? M.d(th.get("service_mem_mb"), 0) : M.d(sth.get("mem_mb"), 0);
            // 多实例服务按单实例峰值判定：20 个各 10% 的实例不应该凑成 200% 触发 60% 的阈值
            int count = Math.max(1, M.i(s.get("count"), 1));
            double cpuSum = M.d(s.get("cpu"), 0);
            double memSum = M.d(s.get("mem_mb"), 0);
            boolean cpuBySum = bySum(M.s(s.get("cpu_mode"), M.s(th.get("cpu_mode"), "max")));
            boolean memBySum = bySum(M.s(s.get("mem_mode"), M.s(th.get("mem_mode"), "max")));
            double cpuVal = cpuBySum ? cpuSum : M.d(s.get("cpu_max"), cpuSum);
            double memVal = memBySum ? memSum : M.d(s.get("mem_max"), memSum);
            String cpuTitle = label + " CPU" + (count > 1 && !cpuBySum ? "峰值" : "");
            String memTitle = label + " 内存" + (count > 1 && !memBySum ? "峰值" : "");
            String cpuNote = count > 1 && !cpuBySum
                    ? count + " 个实例，合计 " + num(cpuSum) + "%" : "";
            String memNote = count > 1 && !memBySum
                    ? count + " 个实例，合计 " + num(memSum) + "MB" : "";
            check(k("svc:" + id + ":cpu"), cpuTitle, cpuVal, cpuTh,
                    "%", now, sustain, activeAlerts, seenKeys, cpuNote);
            check(k("svc:" + id + ":mem"), memTitle, memVal, memTh,
                    "MB", now, sustain, activeAlerts, seenKeys, memNote);

            // 实例数偏离期望：比阈值更早发现「20 个里悄悄挂了 2 个」
            int expected = M.i(s.get("expected_instances"), 0);
            if (expected > 0) {
                checkCount(k("svc:" + id + ":count"), label, count, expected, now,
                        M.d(th.get("instance_sustain_seconds"), 15), activeAlerts, seenKeys);
            }
        }

        // 监控名单里的服务：重启 / 退出检测
        Set<String> namesNow = new HashSet<>();
        for (Map<String, Object> s : services) {
            String id = idOf(s);
            String label = M.s(s.get("name"), id);
            namesNow.add(id);
            boolean watched = M.b(s.get("watched"), false);
            Life prev = life.get(id);
            Set<Integer> prevPids = prev == null ? Collections.<Integer>emptySet() : prev.pids();
            boolean wasWatched = prev != null && prev.watched();
            Set<Integer> nowPids = pidSet(s.get("pids"));
            if (watched && wasWatched) {
                Set<Integer> created = new LinkedHashSet<>(nowPids);
                created.removeAll(prevPids);
                Set<Integer> gone = new LinkedHashSet<>(prevPids);
                gone.removeAll(nowPids);
                if (!created.isEmpty() && !gone.isEmpty() && allowLife(id, now)) {
                    emit(k("life:" + id), "info", label + " 可能已重启",
                            "新实例 " + created.size() + " 个、退出 " + gone.size() + " 个",
                            created.size(), 0, muted, now);
                }
            }
            life.put(id, new Life(nowPids, watched, label));
        }

        // 整个服务消失（最后一个实例也退出）时上面的循环看不到它，需要单独判断
        for (Map.Entry<String, Life> e : new ArrayList<>(life.entrySet())) {
            String id = e.getKey();
            if (namesNow.contains(id)) {
                continue;
            }
            Life prev = e.getValue();
            if (prev.watched() && !prev.pids().isEmpty() && allowLife(id, now)) {
                // 静音期间也要留痕，否则服务在静音期退出后就彻底无感知
                alert(k("life:" + id), "warn", prev.label() + " 已退出",
                        "服务 " + prev.label() + " 的所有实例已消失", 0, 0, muted, now);
            }
            life.remove(id);
            notifyAt.remove(k("life:" + id));
        }

        // 清理消失的告警状态
        for (String key : new ArrayList<>(active.keySet())) {
            if (!seenKeys.contains(key)) {
                active.remove(key);
                aboveSince.remove(key);
                notifyAt.remove(key);
            }
        }
        return activeAlerts;
    }

    private void check(String key, String title, double value, double threshold, String unit,
                       double now, double sustain, List<Map<String, Object>> activeAlerts,
                       Set<String> seenKeys, String note) {
        if (threshold <= 0) {
            return;
        }
        seenKeys.add(key);
        if (value <= threshold) {
            aboveSince.remove(key);
            if (active.remove(key) != null) {
                suppressed.remove(key);
                emit(key, "ok", title,
                        title + "已恢复（" + num(value) + unit + " ≤ " + num(threshold) + unit + "）",
                        value, threshold, muted, now);
            }
            return;
        }
        double since = aboveSince.computeIfAbsent(key, k -> now);
        if (sustain > 0 && now - since < sustain) {
            return; // 还没连续超标够时长，先不报，避免抖动误报
        }
        String level = value > threshold * 1.25 ? "critical" : "warn";
        String msg = title + "：" + num(value) + unit + "，超过阈值 " + num(threshold) + unit
                + (note == null || note.isEmpty() ? "" : "（" + note + "）");
        activeAlerts.add(M.of(
                "key", key, "host", host, "title", title, "level", level,
                "value", M.round(value, 1), "threshold", threshold,
                "message", msg, "ts", now, "muted", muted));
        boolean isNew = !active.containsKey(key);
        double last = notifyAt.getOrDefault(key, 0.0);
        if (isNew || now - last >= config.cooldown()) {
            // 静音期间不更新冷却时间戳，这样解除静音后仍超标的项会立刻补推
            if (!muted) {
                notifyAt.put(key, now);
            }
            alert(key, level, title, msg, value, threshold, muted, now);
        }
        active.put(key, level);
    }

    /**
     * 实例数判定：与阈值不同，这里要判「不等于」而不是「大于」，且恢复条件是回到期望值。
     *
     * <p>防抖单独一套（{@code instance_sustain_seconds}）：发布滚动重启的十几秒里实例数
     * 一定会短暂变少，用 CPU 那套 4 秒防抖会每天产出一堆误报。
     */
    private void checkCount(String key, String label, int count, int expected,
                            double now, double sustain,
                            List<Map<String, Object>> activeAlerts, Set<String> seenKeys) {
        seenKeys.add(key);
        if (count == expected) {
            aboveSince.remove(key);
            if (active.remove(key) != null) {
                suppressed.remove(key);
                emit(key, "ok", label + " 实例数",
                        label + " 实例数已恢复（" + count + " 个）",
                        count, expected, muted, now);
            }
            return;
        }
        double since = aboveSince.computeIfAbsent(key, k -> now);
        if (sustain > 0 && now - since < sustain) {
            return;
        }
        boolean missing = count < expected;
        // 一个不剩，或者少于一半：这两种情况基本就是服务挂了，直接 critical
        String level = count == 0 || count * 2 <= expected ? "critical" : "warn";
        String title = label + (missing ? " 实例不足" : " 实例数超出");
        String msg = title + "：" + count + " 个，期望 " + expected + " 个（"
                + (missing ? "缺 " + (expected - count) : "多 " + (count - expected)) + " 个）";
        activeAlerts.add(M.of(
                "key", key, "host", host, "title", title, "level", level,
                "value", count, "threshold", expected,
                "message", msg, "ts", now, "muted", muted));
        boolean isNew = !active.containsKey(key);
        double last = notifyAt.getOrDefault(key, 0.0);
        if (isNew || now - last >= config.cooldown()) {
            if (!muted) {
                notifyAt.put(key, now);
            }
            alert(key, level, title, msg, count, expected, muted, now);
        }
        active.put(key, level);
    }

    /** 服务身份：新快照带 key，旧采集器只有 name，两者都能用。 */
    private static String idOf(Map<String, Object> s) {
        String key = M.s(s.get("key"), "");
        return key.isEmpty() ? M.s(s.get("name"), "unknown") : key;
    }

    private static boolean bySum(String mode) {
        return "sum".equals(mode == null ? "" : mode.trim());
    }

    private boolean allowLife(String id, double now) {
        String key = k("life:" + id);
        if (now - notifyAt.getOrDefault(key, 0.0) <= 30) {
            return false;
        }
        notifyAt.put(key, now);
        return true;
    }

    private static Set<Integer> pidSet(Object raw) {
        Set<Integer> out = new LinkedHashSet<>();
        List<Object> list = M.asList(raw);
        if (list != null) {
            for (Object o : list) {
                out.add((int) M.l(o, 0));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 事件

    private void alert(String key, String level, String title, String message,
                       double value, double threshold, boolean isMuted, double now) {
        if (!isMuted) {
            emit(key, level, title, message, value, threshold, false, now);
            return;
        }
        // 静音：只记账，不推送
        suppressed.put(key, M.of("level", level, "title", title, "message", message, "ts", now));
    }

    private Map<String, Object> emit(String key, String level, String title, String message,
                                     double value, double threshold, boolean isMuted, double now) {
        eventSeq++;
        Map<String, Object> event = M.of(
                "id", eventSeq, "key", key, "host", host, "level", level, "title", title,
                "message", message, "value", M.round(value, 1), "threshold", threshold,
                "ts", now, "time", HMS.format(Instant.ofEpochSecond((long) now)),
                "muted", isMuted);
        events.addLast(event);
        while (events.size() > 200) {
            events.removeFirst();
        }
        return event;
    }

    /** 解除静音：把静音期间被抑制的告警汇总成一条事件，并让仍超标的项立刻重推。 */
    public synchronized int flushMuted() {
        Map<String, Map<String, Object>> items = new LinkedHashMap<>(suppressed);
        suppressed.clear();
        muted = false;
        if (items.isEmpty()) {
            return 0;
        }
        for (String key : items.keySet()) {
            notifyAt.remove(key); // 清冷却，下一帧仍超标就重推
        }
        List<String> titles = new ArrayList<>();
        for (Map<String, Object> v : items.values()) {
            titles.add(M.s(v.get("title"), ""));
        }
        String head = titles.subList(0, Math.min(5, titles.size())).stream()
                .reduce((a, b) -> a + "、" + b).orElse("");
        String more = titles.size() > 5 ? " 等 " + titles.size() + " 项" : "";
        emit(k("mute:summary"), "info", "静音结束",
                "静音期间抑制了 " + titles.size() + " 条告警：" + head + more,
                0, 0, false, System.currentTimeMillis() / 1000.0);
        return titles.size();
    }

    /** minutes<=0 表示取消静音；forever=true 表示永久静音。 */
    public synchronized MuteResult setMute(double minutes, boolean forever) {
        double until;
        if (forever) {
            until = Config.MUTE_FOREVER_UNTIL;
        } else {
            double m = Math.max(0, Math.min(24 * 60.0, minutes));
            until = m > 0 ? System.currentTimeMillis() / 1000.0 + m * 60 : 0.0;
        }
        config.update(M.of("mute_until", until));
        if (until > System.currentTimeMillis() / 1000.0) {
            muted = true;
            return new MuteResult(until, 0);
        }
        int restored = flushMuted();
        return new MuteResult(until, restored);
    }

    /** 85.0 -> "85"，85.5 -> "85.5"：和界面上显示的数值保持一致。 */
    static String num(double v) {
        String s = String.format("%.1f", v);
        if (s.endsWith(".0")) {
            s = s.substring(0, s.length() - 2);
        }
        return s;
    }
}
