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

    /** 服务上一帧的进程集合与监控状态。 */
    private static final class Life {
        private final Set<Integer> pids;
        private final boolean watched;

        Life(Set<Integer> pids, boolean watched) {
            this.pids = pids;
            this.watched = watched;
        }

        Set<Integer> pids() {
            return pids;
        }

        boolean watched() {
            return watched;
        }
    }

    private final Config config;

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
        this.config = config;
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
        check("system_cpu", "系统 CPU 使用率", M.d(system.get("cpu"), 0),
                M.d(th.get("system_cpu"), 0), "%", now, sustain, activeAlerts, seenKeys);
        check("system_mem", "系统内存使用率", mem == null ? 0 : M.d(mem.get("percent"), 0),
                M.d(th.get("system_mem"), 0), "%", now, sustain, activeAlerts, seenKeys);
        check("disk", "磁盘使用率", disk == null ? 0 : M.d(disk.get("percent"), 0),
                M.d(th.get("disk"), 0), "%", now, sustain, activeAlerts, seenKeys);

        boolean alertAll = M.b(th.get("alert_all_services"), false);
        for (Map<String, Object> s : services) {
            boolean watched = M.b(s.get("watched"), false);
            boolean systemSvc = M.b(s.get("system"), false);
            if (!(watched || (alertAll && !systemSvc))) {
                continue;
            }
            String name = M.s(s.get("name"), "unknown");
            Map<String, Object> sth = M.asMap(s.get("thresholds"));
            double cpuTh = sth == null ? M.d(th.get("service_cpu"), 0) : M.d(sth.get("cpu"), 0);
            double memTh = sth == null ? M.d(th.get("service_mem_mb"), 0) : M.d(sth.get("mem_mb"), 0);
            check("svc:" + name + ":cpu", name + " CPU", M.d(s.get("cpu"), 0), cpuTh,
                    "%", now, sustain, activeAlerts, seenKeys);
            check("svc:" + name + ":mem", name + " 内存", M.d(s.get("mem_mb"), 0), memTh,
                    "MB", now, sustain, activeAlerts, seenKeys);
        }

        // 监控名单里的服务：重启 / 退出检测
        Set<String> namesNow = new HashSet<>();
        for (Map<String, Object> s : services) {
            String name = M.s(s.get("name"), "unknown");
            namesNow.add(name);
            boolean watched = M.b(s.get("watched"), false);
            Life prev = life.get(name);
            Set<Integer> prevPids = prev == null ? Collections.<Integer>emptySet() : prev.pids();
            boolean wasWatched = prev != null && prev.watched();
            Set<Integer> nowPids = pidSet(s.get("pids"));
            if (watched && wasWatched) {
                Set<Integer> created = new LinkedHashSet<>(nowPids);
                created.removeAll(prevPids);
                Set<Integer> gone = new LinkedHashSet<>(prevPids);
                gone.removeAll(nowPids);
                if (!created.isEmpty() && !gone.isEmpty() && allowLife(name, now)) {
                    emit("life:" + name, "info", name + " 可能已重启",
                            "新实例 " + created.size() + " 个、退出 " + gone.size() + " 个",
                            created.size(), 0, muted, now);
                }
            }
            life.put(name, new Life(nowPids, watched));
        }

        // 整个服务消失（最后一个实例也退出）时上面的循环看不到它，需要单独判断
        for (Map.Entry<String, Life> e : new ArrayList<>(life.entrySet())) {
            String name = e.getKey();
            if (namesNow.contains(name)) {
                continue;
            }
            Life prev = e.getValue();
            if (prev.watched() && !prev.pids().isEmpty() && allowLife(name, now)) {
                // 静音期间也要留痕，否则服务在静音期退出后就彻底无感知
                alert("life:" + name, "warn", name + " 已退出",
                        "服务 " + name + " 的所有实例已消失", 0, 0, muted, now);
            }
            life.remove(name);
            notifyAt.remove("life:" + name);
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
                       Set<String> seenKeys) {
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
        String msg = title + "：" + num(value) + unit + "，超过阈值 " + num(threshold) + unit;
        activeAlerts.add(M.of(
                "key", key, "title", title, "level", level,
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

    private boolean allowLife(String name, double now) {
        if (now - notifyAt.getOrDefault("life:" + name, 0.0) <= 30) {
            return false;
        }
        notifyAt.put("life:" + name, now);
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
                "id", eventSeq, "key", key, "level", level, "title", title,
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
        emit("mute:summary", "info", "静音结束",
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
