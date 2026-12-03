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

    /** 服务上一帧的进程集合、监听端口与监控状态（label 用于「已退出」时还能叫出名字）。 */
    private static final class Life {
        private final Set<Integer> pids;
        private final Set<Integer> ports;
        private final boolean watched;
        private final String label;

        Life(Set<Integer> pids, Set<Integer> ports, boolean watched, String label) {
            this.pids = pids;
            this.ports = ports;
            this.watched = watched;
            this.label = label;
        }

        Set<Integer> pids() {
            return pids;
        }

        Set<Integer> ports() {
            return ports;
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
    /** 端口消失的起点时间：key = svc:<id>:port:<port>:gone。 */
    private final Map<String, Double> portGoneSince = new HashMap<>();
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
        trimEvents();
        List<Map<String, Object>> all = new ArrayList<>(events);
        int from = Math.max(0, all.size() - Math.max(0, limit));
        return new ArrayList<>(all.subList(from, all.size()));
    }

    /** 配置调小后立即淘汰旧事件，不必等下一条告警产生。 */
    public synchronized void trimEvents() {
        int limit = config.eventLimit();
        while (events.size() > limit) {
            events.removeFirst();
        }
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
        double backlogTh = M.d(th.get("port_backlog"), 0);
        double portSustain = M.d(th.get("port_sustain_seconds"), 15);
        double portGap = Math.max(0, M.d(th.get("port_gap_seconds"), 30));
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
                checkCount(k("svc:" + id + ":count"), label, "实例数", count, expected, now,
                        M.d(th.get("instance_sustain_seconds"), 15), activeAlerts, seenKeys);
            }

            // 监控端口白名单：非空时，端口维度的判定（消失 / 积压 / 端口数）只看这些端口。
            // 空集合 = 该服务的全部监听端口 —— 和没有这个功能之前的行为一致
            Set<Integer> watchPorts = portSet(s.get("watch_ports"));
            Set<Integer> allPorts = portSet(s.get("ports"));

            // 监听端口数偏离期望：pid 少一个但进程还在（线程池没退出、端口没释放）时，
            // 实例数看不出来，端口数会先掉。口径跟着监控端口走，否则「只盯 8080」时数字对不上
            int expectedPorts = M.i(s.get("expected_ports"), 0);
            if (expectedPorts > 0) {
                Set<Integer> counted = new LinkedHashSet<>(allPorts);
                if (!watchPorts.isEmpty()) {
                    counted.retainAll(watchPorts);
                }
                checkCount(k("svc:" + id + ":portcount"), label, "监听端口数",
                        counted.size(),
                        expectedPorts, now, M.d(th.get("instance_sustain_seconds"), 15),
                        activeAlerts, seenKeys);
            }

            // 端口积压：LISTEN 队列里未被 accept 的连接数。
            // 进程 CPU 可能只有 5%，但连接已经排满 —— 这是「活着但处理不过来」的早期信号
            if (backlogTh > 0) {
                int worst = 0;
                int worstPort = 0;
                List<Object> ps = M.asList(s.get("port_stats"));
                if (ps != null) {
                    for (Object o : ps) {
                        Map<String, Object> st = M.asMap(o);
                        if (st == null) {
                            continue;
                        }
                        int b = M.i(st.get("backlog"), 0);
                        int port = M.i(st.get("port"), 0);
                        // 配了监控端口就只看这些端口：别的端口积压不归这条规则管
                        if (!watchPorts.isEmpty() && !watchPorts.contains(port)) {
                            continue;
                        }
                        if (b > worst) {
                            worst = b;
                            worstPort = port;
                        }
                    }
                }
                check(k("svc:" + id + ":backlog"), label + " 端口积压", worst, backlogTh,
                        " 个连接", now, portSustain, activeAlerts, seenKeys,
                        worstPort > 0 ? "端口 " + worstPort : "");
            }

            // 实例级阈值：按「哪一项显式配过」逐项判（cpu_own / mem_own / backlog_own）。
            // 只配了积压的实例，CPU 阈值虽然是服务级回退值，也不能按实例再报一条
            List<Object> instList = M.asList(s.get("instances"));
            if (instList != null) {
                for (Object o : instList) {
                    Map<String, Object> inst = M.asMap(o);
                    if (inst == null) {
                        continue;
                    }
                    String iid = M.s(inst.get("id"), "");
                    Map<String, Object> ith = M.asMap(inst.get("thresholds"));
                    if (iid.isEmpty() || ith == null) {
                        continue;
                    }
                    String portLbl = "端口 " + M.s(inst.get("port"), "?");
                    String shared = M.b(inst.get("shared"), false)
                            ? "多进程共享该端口，数值为合计" : "";
                    if (M.b(inst.get("cpu_own"), false)) {
                        double iCpuTh = M.d(ith.get("cpu"), 0);
                        if (iCpuTh > 0) {
                            check(k("svc:" + id + "@" + iid + ":cpu"), label + " " + portLbl + " CPU",
                                    M.d(inst.get("cpu"), 0), iCpuTh, "%", now, sustain,
                                    activeAlerts, seenKeys, shared);
                        }
                    }
                    if (M.b(inst.get("mem_own"), false)) {
                        double iMemTh = M.d(ith.get("mem_mb"), 0);
                        if (iMemTh > 0) {
                            check(k("svc:" + id + "@" + iid + ":mem"), label + " " + portLbl + " 内存",
                                    M.d(inst.get("mem_mb"), 0), iMemTh, "MB", now, sustain,
                                    activeAlerts, seenKeys, shared);
                        }
                    }
                    // 实例级积压：只有用户显式写了 backlog 才判。否则会退回全局 port_backlog，
                    // 和上面对整个服务的积压告警说的是同一件事，只是多了一条
                    if (M.b(inst.get("backlog_own"), false)) {
                        double iBlTh = M.d(ith.get("backlog"), 0);
                        if (iBlTh > 0) {
                            check(k("svc:" + id + "@" + iid + ":backlog"),
                                    label + " " + portLbl + " 端口积压",
                                    M.i(inst.get("backlog"), 0), iBlTh, " 个连接",
                                    now, portSustain, activeAlerts, seenKeys, shared);
                        }
                    }
                }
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
            Set<Integer> prevPorts = prev == null ? Collections.<Integer>emptySet() : prev.ports();
            boolean wasWatched = prev != null && prev.watched();
            Set<Integer> nowPids = pidSet(s.get("pids"));
            Set<Integer> nowPorts = portSet(s.get("ports"));
            // 监控端口白名单：只在白名单内的端口上判「消失」，白名单外的不吵
            Set<Integer> scopePorts = portSet(s.get("watch_ports"));
            if (watched && wasWatched) {
                Set<Integer> prevScoped = new LinkedHashSet<>(prevPorts);
                Set<Integer> nowScoped = new LinkedHashSet<>(nowPorts);
                if (!scopePorts.isEmpty()) {
                    prevScoped.retainAll(scopePorts);
                    nowScoped.retainAll(scopePorts);
                }
                Set<Integer> gonePorts = new LinkedHashSet<>(prevScoped);
                gonePorts.removeAll(nowScoped);
                // 端口消失比 pid 变化更接近事实：进程可能还在，但已经不再对外提供服务
                for (Integer p : gonePorts) {
                    checkPortGone(id, label, p, now, portGap, activeAlerts, seenKeys);
                }
                for (Integer p : nowPorts) {
                    String key = k("svc:" + id + ":port:" + p + ":gone");
                    portGoneSince.remove(key);
                    if (active.remove(key) != null) {
                        emit(key, "ok", label + " 端口 " + p,
                                label + " 端口 " + p + " 恢复监听", p, p, muted, now);
                    }
                }
                // 端口没变（或本来就没有端口）时，才用 pid 差集判断重启；
                // 端口变了说明是实例增减，再报「可能已重启」只会误导
                if (gonePorts.isEmpty()) {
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
            }
            life.put(id, new Life(nowPids, nowPorts, watched, label));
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
                portGoneSince.remove(key);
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
     * 数量类判定（实例数 / 监听端口数）：与阈值不同，这里要判「不等于」而不是「大于」，
     * 且恢复条件是回到期望值。
     *
     * <p>防抖单独一套（{@code instance_sustain_seconds}）：发布滚动重启的十几秒里实例数
     * 一定会短暂变少，用 CPU 那套 4 秒防抖会每天产出一堆误报。
     */
    private void checkCount(String key, String label, String what, int count, int expected,
                            double now, double sustain,
                            List<Map<String, Object>> activeAlerts, Set<String> seenKeys) {
        seenKeys.add(key);
        if (count == expected) {
            aboveSince.remove(key);
            if (active.remove(key) != null) {
                suppressed.remove(key);
                emit(key, "ok", label + " " + what,
                        label + " " + what + "已恢复（" + count + " 个）",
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
        String title = label + (missing ? " " + what + "不足" : " " + what + "超出");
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

    private static Set<Integer> portSet(Object raw) {
        Set<Integer> out = new LinkedHashSet<>();
        List<Object> list = M.asList(raw);
        if (list != null) {
            for (Object o : list) {
                int p = (int) M.l(o, 0);
                if (p > 0) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    /**
     * 端口从「在监听」变为「消失」：持续 {@code gap} 秒才报。
     *
     * <p>不复用 {@link #check}：那边判的是「数值超过阈值」，这里判的是「状态一直没回来」，
     * 恢复条件也不同（重新 LISTEN，而不是数值回落）。
     */
    private void checkPortGone(String id, String label, int port, double now, double gap,
                               List<Map<String, Object>> activeAlerts, Set<String> seenKeys) {
        String key = k("svc:" + id + ":port:" + port + ":gone");
        seenKeys.add(key);
        double since = portGoneSince.computeIfAbsent(key, x -> now);
        double missing = now - since;
        if (missing < gap) {
            return;
        }
        boolean isNew = !active.containsKey(key);
        String title = label + " 端口 " + port + " 已停止监听";
        String msg = title + "：" + duration(missing) + "内没有新的 LISTEN，"
                + "进程可能已退出或绑定失败";
        activeAlerts.add(M.of(
                "key", key, "host", host, "title", title, "level", "warn",
                "value", Math.round(missing), "threshold", gap,
                "message", msg, "ts", now, "muted", muted));
        double last = notifyAt.getOrDefault(key, 0.0);
        if (isNew || now - last >= config.cooldown()) {
            if (!muted) {
                notifyAt.put(key, now);
            }
            alert(key, "warn", title, msg, missing, gap, muted, now);
        }
        active.put(key, "warn");
    }

    private static String duration(double seconds) {
        if (seconds >= 120) {
            return Math.round(seconds / 60) + " 分钟";
        }
        return Math.round(seconds) + " 秒";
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
        trimEvents();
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
