package io.pulse.web;

import io.pulse.core.AlertEngine;
import io.pulse.core.Config;
import io.pulse.core.Http;
import io.pulse.core.Json;
import io.pulse.core.M;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 快照中枢：接收采集器推送（或内嵌采集器产出），补齐业务字段、跑告警、留历史、广播 SSE。
 *
 * <p>采集器只上报「事实」，监控名单、阈值、静音这些配置全部由 Web 层持有并下发，
 * 所以多台机器接同一个 Web 时行为一致。
 */
public final class Hub {

    /** 由采集器上报后补齐的完整快照（Java 8 无 record，用不可变类等价替代）。 */
    public static final class Ingested {
        private final Map<String, Object> snapshot;
        /** 采集机自报的采样时间，只用于展示与历史横轴。 */
        private final double ts;
        /** Web 收到这一帧的时间。跨机判断存活只能用它——两台机器的时钟未必同步。 */
        private final double rx;
        private final String agentBase;

        public Ingested(Map<String, Object> snapshot, double ts, double rx, String agentBase) {
            this.snapshot = snapshot;
            this.ts = ts;
            this.rx = rx;
            this.agentBase = agentBase;
        }

        public Map<String, Object> snapshot() {
            return snapshot;
        }

        public double ts() {
            return ts;
        }

        public double rx() {
            return rx;
        }

        public String agentBase() {
            return agentBase;
        }
    }

    /** 明细来源：进程列表 + 失败原因。空列表且 error 为空才是真的「进程已退出」。 */
    public static final class Detail {
        private final List<Map<String, Object>> processes;
        private final String error;

        public Detail(List<Map<String, Object>> processes, String error) {
            this.processes = processes == null ? Collections.<Map<String, Object>>emptyList() : processes;
            this.error = error == null ? "" : error;
        }

        public List<Map<String, Object>> processes() {
            return processes;
        }

        public String error() {
            return error;
        }
    }

    private final Config config;
    private final SseHub sse;
    /** 内嵌采集器的主机名；null 表示纯 Web 模式。 */
    private final String localHost;
    private final Map<String, Ingested> hosts = new ConcurrentHashMap<>();
    /** 每台机器一个告警引擎：告警状态、重启检测、静音补报都按主机隔离。 */
    private final Map<String, AlertEngine> engines = new ConcurrentHashMap<>();
    /** 历史键统一是 {@code <host>|<serviceKey>}，系统曲线用 {@code <host>|__system__}。 */
    private final Map<String, Deque<double[]>> serviceHistory = new ConcurrentHashMap<>();
    private final DetailProvider detailProvider;
    /** 旧 name 规则的迁移提示只打一次，避免每 2 秒刷屏。 */
    private final Set<String> legacyHinted = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private volatile String activeHost;
    private volatile long version;

    /** 超过这个时长没推送的主机从内存里剔除（24 小时），避免换过名字的旧条目永久挂在「离线」。 */
    private static final double FORGET_AFTER_SECONDS = 24 * 3600;

    /** 内嵌模式下直接从采样引擎取进程明细；分离模式下退化为 HTTP 代理。 */
    public interface DetailProvider {
        List<Map<String, Object>> processes(String name);
    }

    public Hub(Config config, SseHub sse, DetailProvider detailProvider) {
        this(config, sse, detailProvider, null);
    }

    public Hub(Config config, SseHub sse, DetailProvider detailProvider, String localHost) {
        this.config = config;
        this.sse = sse;
        this.detailProvider = detailProvider;
        this.localHost = localHost;
    }

    /** 每台机器独立一个引擎：同名服务不会互相挤掉告警状态与重启检测基线。 */
    private AlertEngine engineOf(String host) {
        return engines.computeIfAbsent(host, h -> new AlertEngine(config, h));
    }

    /** 当前展示主机的告警引擎；静音这类全局操作请走 {@link #setMute}。 */
    public AlertEngine alerts() {
        String h = activeHost;
        return engineOf(h == null ? "" : h);
    }

    public long version() {
        return version;
    }

    public String activeHostName() {
        return activeHost;
    }

    /**
     * 静音是全局的（一份配置），但要写进每个引擎的实例状态：
     * 否则 A 机静音、B 机照推，前端会看到一半灰一半亮。
     */
    public synchronized AlertEngine.MuteResult setMute(double minutes, boolean forever) {
        double now = System.currentTimeMillis() / 1000.0;
        double until;
        if (forever) {
            until = Config.MUTE_FOREVER_UNTIL;
        } else {
            double m = Math.max(0, Math.min(24 * 60.0, minutes));
            until = m > 0 ? now + m * 60 : 0.0;
        }
        config.update(M.of("mute_until", until));
        boolean on = until > now;
        int restored = 0;
        for (AlertEngine engine : engines.values()) {
            if (on) {
                engine.setMuted(true);
            } else {
                restored += engine.flushMuted();
            }
        }
        return new AlertEngine.MuteResult(until, restored);
    }

    /** 配置保存后立刻按新容量裁剪所有主机，并刷新缓存快照，不等下一帧采集数据。 */
    public synchronized void refreshEventWindow() {
        List<Map<String, Object>> refreshed = new ArrayList<>();
        for (Map.Entry<String, Ingested> e : hosts.entrySet()) {
            AlertEngine engine = engines.get(e.getKey());
            if (engine == null) continue;
            Ingested in = e.getValue();
            Map<String, Object> snap = new LinkedHashMap<>(in.snapshot());
            snap.put("events", engine.recentEvents(config.eventLimit()));
            snap.put("event_limit", config.eventLimit());
            hosts.put(e.getKey(), new Ingested(snap, in.ts(), in.rx(), in.agentBase()));
            refreshed.add(snap);
        }
        if (refreshed.isEmpty()) return;
        List<Map<String, Object>> hostList = hostsInfo();
        for (Map<String, Object> snap : refreshed) {
            snap.put("hosts", hostList);
            sse.broadcast(Json.write(snap));
        }
        version++;
    }

    public Map<String, Object> snapshot() {
        return snapshot(null);
    }

    /** host 为空时退回「最近一次推送的机器」，保证旧前端与单机部署行为不变。 */
    public Map<String, Object> snapshot(String host) {
        Ingested in = ingestOf(host);
        if (in == null) {
            return null;
        }
        // 浅拷贝一层：主机清单要按「此刻」重算，否则看到的是这台机器上次推送时的旧列表
        Map<String, Object> out = new LinkedHashMap<>(in.snapshot());
        out.put("hosts", hostsInfo());
        return out;
    }

    private Ingested ingestOf(String host) {
        String h = host == null || host.isEmpty() ? activeHost : host;
        return h == null ? null : hosts.get(h);
    }

    public Ingested active() {
        return activeHost == null ? null : hosts.get(activeHost);
    }

    public List<String> hostNames() {
        return new ArrayList<>(hosts.keySet());
    }

    /**
     * 主机清单：前端切换器用它渲染下拉。
     *
     * <p>存活判定有两条硬约束：
     * <ul>
     *   <li>用「Web 收到的时刻 {@code rx}」而不是采集机自报的 {@code ts}。内网机器常常
     *       不做时间同步，用 ts 相减会把正在推数据的机器判成离线（或把死机判成在线）；</li>
     *   <li>窗口随该机自报的采样间隔走（{@code 4 × interval}，下限 15s）。间隔调到 10s 时
     *       固定 15s 只剩 5s 余量，慢采样一卡就抖成离线。</li>
     * </ul>
     *
     * <p>{@code alerts_stale=true} 表示这台机器已离线，{@code alerts} 是它最后一次上报时
     * 的告警数，前端要标「离线前」，不能当实时值用。
     */
    public List<Map<String, Object>> hostsInfo() {
        double now = System.currentTimeMillis() / 1000.0;
        pruneHosts(now);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Ingested> e : hosts.entrySet()) {
            Ingested in = e.getValue();
            Map<String, Object> snap = in.snapshot();
            Map<String, Object> host = M.asMap(snap.get("host"));
            Map<String, Object> system = M.asMap(snap.get("system"));
            List<Object> svcs = M.asList(snap.get("services"));
            List<Object> alerts = M.asList(snap.get("alerts"));
            double age = Math.max(0, now - in.rx());
            // 采集器自报的实际采样间隔（payload 顶层 interval），缺省用配置值
            double iv = M.d(snap.get("interval"), config.interval());
            double grace = Math.max(15, Math.min(120, iv * 4));
            boolean online = age <= grace;
            int alertCount = alerts == null ? 0 : alerts.size();
            out.add(M.of(
                    "name", e.getKey(),
                    "os", host == null ? "" : M.s(host.get("os"), ""),
                    "cores", host == null ? 0 : M.i(host.get("cores"), 0),
                    "source", M.s(snap.get("source"), ""),
                    "ts", in.ts(),
                    "last_seen", Math.round(in.rx() * 10) / 10.0,
                    "age", Math.round(age * 10) / 10.0,
                    "grace", Math.round(grace * 10) / 10.0,
                    "online", online,
                    "services", svcs == null ? 0 : svcs.size(),
                    "alerts", alertCount,
                    "alerts_stale", !online && alertCount > 0,
                    "proc_count", system == null ? 0 : M.i(system.get("proc_count"), 0),
                    "active", e.getKey().equals(activeHost)));
        }
        out.sort(Comparator.comparing((Map<String, Object> h) -> M.s(h.get("name"), "")));
        return out;
    }

    /**
     * 太久没上报的主机从内存里忘掉：采集器换过 --host-name、重装、临时试用默认主机名，
     * 都会在 hosts 里留下一条永久「离线」的幽灵条目。只删内存，配置文件不动。
     */
    private void pruneHosts(double now) {
        List<String> gone = new ArrayList<>();
        for (Map.Entry<String, Ingested> e : hosts.entrySet()) {
            if (now - e.getValue().rx() > FORGET_AFTER_SECONDS) {
                gone.add(e.getKey());
            }
        }
        if (gone.isEmpty()) {
            return;
        }
        for (String name : gone) {
            hosts.remove(name);
            engines.remove(name);
            String prefix = name + "|";
            for (String k : new ArrayList<>(serviceHistory.keySet())) {
                if (k.startsWith(prefix)) {
                    serviceHistory.remove(k);
                }
            }
            legacyHinted.remove(name);
            if (name.equals(activeHost)) {
                activeHost = null;
            }
        }
        if (activeHost == null && !hosts.isEmpty()) {
            activeHost = hosts.keySet().iterator().next();
        }
    }

    /** 采集器推送入口。remoteAddress 用于回连采集器的诊断端点。 */
    public synchronized Map<String, Object> ingest(Map<String, Object> raw, String remoteAddress) {
        Map<String, Object> host = M.asMap(raw.get("host"));
        String hostName = host == null ? "unknown" : M.s(host.get("name"), "unknown");
        int agentPort = host == null ? 0 : M.i(host.get("agent_port"), 0);
        String agentBase = agentPort > 0 && !M.blank(remoteAddress)
                ? "http://" + remoteAddress + ":" + agentPort : null;

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> services = (List<Map<String, Object>>) (List<?>) raw.getOrDefault("services", Collections.emptyList());
        enrichServices(services);
        @SuppressWarnings("unchecked")
        Map<String, Object> system = (Map<String, Object>) raw.get("system");

        AlertEngine engine = engineOf(hostName);
        List<Map<String, Object>> activeAlerts = engine.evaluate(system, services);
        List<Map<String, Object>> events = engine.recentEvents(config.eventLimit());

        Map<String, Object> full = new LinkedHashMap<>(raw);
        full.put("services", services);
        full.put("alerts", activeAlerts);
        full.put("events", events);
        full.put("event_limit", config.eventLimit());
        full.put("thresholds", config.thresholds());
        full.put("watch", config.watch());
        full.put("groups", config.groups());
        full.put("port_groups", config.portGroups());
        full.put("mute_until", config.muteUntil());
        full.put("mute_forever", config.muteForever());

        double ts = M.d(raw.get("ts"), System.currentTimeMillis() / 1000.0);
        // 收到时刻单独记：采集机时钟可能和服务端差几十秒，判存活不能用 ts
        double rx = System.currentTimeMillis() / 1000.0;
        recordHistory(hostName, ts, system, services);

        hosts.put(hostName, new Ingested(full, ts, rx, agentBase));
        activeHost = hostName;
        // 主机清单跟着每一帧下发：切机器的下拉不用额外轮询，离线状态也能实时变
        full.put("hosts", hostsInfo());
        version++;
        sse.broadcast(Json.write(full));
        return full;
    }

    /** 补齐 watched / thresholds，前端表格与告警链路都依赖这两个字段。 */
    private void enrichServices(List<Map<String, Object>> services) {
        List<WatchRule> rules = new ArrayList<>();
        for (Map<String, Object> w : config.watch()) {
            rules.add(new WatchRule(w));
        }
        // 归组规则：端口分组在前（显式点名，比正则确定），业务线正则兜底
        List<GroupRule> groups = new ArrayList<>();
        for (Map<String, Object> g : config.portGroups()) {
            GroupRule r = GroupRule.byPorts(g);
            if (r != null) {
                groups.add(r);
            }
        }
        for (Map<String, Object> g : config.groups()) {
            GroupRule r = GroupRule.byRegex(g);
            if (r != null) {
                groups.add(r);
            }
        }
        Map<String, Object> th = config.thresholds();
        double defCpu = M.d(th.get("service_cpu"), 0);
        double defMem = M.d(th.get("service_mem_mb"), 0);
        String defCpuMode = Config.mode(th.get("cpu_mode"));
        String defMemMode = Config.mode(th.get("mem_mode"));

        for (Map<String, Object> s : services) {
            Map<String, Object> rule = match(rules, s);
            s.put("watched", rule != null);
            if (rule != null) {
                hintLegacy(rule, s);
            }
            Map<String, Object> w = rule == null ? Collections.<String, Object>emptyMap() : rule;
            s.put("thresholds", M.of(
                    "cpu", M.d(w.get("cpu"), defCpu),
                    "mem_mb", M.d(w.get("mem_mb"), defMem)));
            // 口径随服务下发：前端显示的数值、表格染色、告警判定必须是同一个数
            s.put("cpu_mode", Config.mode(w.containsKey("cpu_mode") ? w.get("cpu_mode") : defCpuMode));
            s.put("mem_mode", Config.mode(w.containsKey("mem_mode") ? w.get("mem_mode") : defMemMode));
            s.put("expected_instances", M.i(w.get("expected_instances"), 0));
            s.put("expected_ports", M.i(w.get("expected_ports"), 0));
            // 监控端口白名单：不能直接叫 ports —— 那是服务真实的监听端口列表，会被覆盖
            List<Object> watchPorts = M.asList(w.get("ports"));
            s.put("watch_ports", watchPorts == null
                    ? new ArrayList<Object>() : new ArrayList<Object>(watchPorts));
            // 实例级覆盖：只认稳定身份（port:xxxx），阈值链 instance > service > group > global
            Map<String, Object> instOv = M.asMap(w.get("instances"));
            Map<String, Object> svcTh = M.asMap(s.get("thresholds"));
            List<Object> instances = M.asList(s.get("instances"));
            if (instances != null) {
                for (Object o : instances) {
                    Map<String, Object> inst = M.asMap(o);
                    if (inst == null) {
                        continue;
                    }
                    String iid = M.s(inst.get("id"), "");
                    Map<String, Object> ov = instOv == null ? null : M.asMap(instOv.get(iid));
                    // 每一项单独标记「是否显式配过」：没配的那一项阈值会退回服务级/全局，
                    // 但那时不该按实例判 —— 服务级那条已经覆盖了，再报一条只是噪音
                    boolean cpuOwn = ov != null && ov.containsKey("cpu");
                    boolean memOwn = ov != null && ov.containsKey("mem_mb");
                    boolean blOwn = ov != null && ov.containsKey("backlog");
                    inst.put("watched", M.b(s.get("watched"), false));
                    inst.put("own", cpuOwn || memOwn || blOwn);
                    inst.put("cpu_own", cpuOwn);
                    inst.put("mem_own", memOwn);
                    inst.put("backlog_own", blOwn);
                    inst.put("thresholds", M.of(
                            "cpu", cpuOwn ? M.d(ov.get("cpu"), 0) : M.d(svcTh.get("cpu"), 0),
                            "mem_mb", memOwn ? M.d(ov.get("mem_mb"), 0) : M.d(svcTh.get("mem_mb"), 0),
                            "backlog", blOwn ? M.d(ov.get("backlog"), 0) : M.d(th.get("port_backlog"), 0)));
                }
            }
            // 业务线归属在服务端算：前端不用重复实现一遍正则，多端展示也一致
            s.put("group", groupOf(groups, s));
        }
        services.sort(Comparator
                .comparingDouble((Map<String, Object> s) -> M.d(s.get("mem_mb"), 0)).reversed()
                .thenComparing(Comparator.comparingDouble((Map<String, Object> s) -> M.d(s.get("cpu"), 0)).reversed()));
    }

    /**
     * 监控规则：{@code key} 精确匹配优先，其次 {@code match} 正则（作用于 key / 运行物 /
     * 启动命令 / exe / 展示名），最后退回旧的 {@code name} 精确匹配。
     */
    private static final class WatchRule {
        private final Map<String, Object> entry;
        private final String key;
        private final String name;
        private final Pattern match;

        WatchRule(Map<String, Object> entry) {
            this.entry = entry;
            this.key = M.s(entry.get("key"), "");
            this.name = M.s(entry.get("name"), "");
            String re = M.s(entry.get("match"), "");
            Pattern p = null;
            if (!re.isEmpty()) {
                try {
                    p = Pattern.compile(re);
                } catch (RuntimeException ignored) {
                    p = null; // 写错正则的规则不生效，但不影响其他规则
                }
            }
            this.match = p;
        }

        boolean hit(Map<String, Object> s) {
            String svcKey = M.s(s.get("key"), "");
            String label = M.s(s.get("name"), "");
            if (!key.isEmpty()) {
                return key.equals(svcKey) || key.equals(label);
            }
            if (match != null) {
                return match.matcher(svcKey).find()
                        || match.matcher(M.s(s.get("artifact"), "")).find()
                        || match.matcher(M.s(s.get("cmd"), "")).find()
                        || match.matcher(M.s(s.get("exe"), "")).find()
                        || match.matcher(label).find();
            }
            return !name.isEmpty() && name.equals(label);
        }
    }

    /** 旧规则命中的一次性提示：只打日志，不擅自改用户配置。 */
    private void hintLegacy(Map<String, Object> rule, Map<String, Object> s) {
        String name = M.s(rule.get("name"), "");
        String key = M.s(s.get("key"), "");
        if (name.isEmpty() || key.isEmpty() || name.equals(key)) {
            return;
        }
        if (M.s(rule.get("key"), "").isEmpty() && M.s(rule.get("match"), "").isEmpty()
                && legacyHinted.add(name)) {
            System.err.println("[pulse] 监控项 \"" + name + "\" 按展示名匹配，重名时会失效；"
                    + "建议改成 \"key\": \"" + key + "\"");
        }
    }

    private static Map<String, Object> match(List<WatchRule> rules, Map<String, Object> s) {
        for (WatchRule r : rules) {
            if (r.hit(s)) {
                return r.entry;
            }
        }
        return null;
    }

    /**
     * 归组规则：要么是正则（业务线），要么是端口白名单（端口分组），也可能两者都有。
     *
     * <p>{@code match} 允许为 null —— 端口分组没有正则，{@link #hit} 里必须判空。
     */
    private static final class GroupRule {
        private final String name;
        private final Pattern match;
        private final Set<Integer> ports;

        private GroupRule(String name, Pattern match, Set<Integer> ports) {
            this.name = name;
            this.match = match;
            this.ports = ports;
        }

        /** 业务线：正则编译失败 / 为空时返回 null（这条规则本来就不会生效） */
        static GroupRule byRegex(Map<String, Object> entry) {
            String re = M.s(entry.get("match"), "").trim();
            if (re.isEmpty()) {
                return null;
            }
            Pattern p;
            try {
                p = Pattern.compile(re);
            } catch (RuntimeException e) {
                return null;
            }
            return new GroupRule(M.s(entry.get("name"), ""), p, Collections.<Integer>emptySet());
        }

        /** 端口分组：端口清洗后为空则返回 null */
        static GroupRule byPorts(Map<String, Object> entry) {
            Set<Integer> set = new HashSet<>();
            List<Object> raw = M.asList(entry.get("ports"));
            if (raw != null) {
                for (Object o : raw) {
                    int p = (int) M.l(o, 0);
                    if (p > 0 && p < 65536) {
                        set.add(p);
                    }
                }
            }
            if (set.isEmpty()) {
                return null;
            }
            return new GroupRule(M.s(entry.get("name"), ""), null, set);
        }

        boolean hit(Map<String, Object> s) {
            if (match != null
                    && (match.matcher(M.s(s.get("key"), "")).find()
                    || match.matcher(M.s(s.get("artifact"), "")).find()
                    || match.matcher(M.s(s.get("cmd"), "")).find()
                    || match.matcher(M.s(s.get("name"), "")).find())) {
                return true;
            }
            if (ports.isEmpty()) {
                return false;
            }
            // 服务级端口并集：共享端口、多实例都在里面；没有监听端口的服务不会被命中
            List<Object> svcPorts = M.asList(s.get("ports"));
            if (svcPorts != null) {
                for (Object o : svcPorts) {
                    if (ports.contains((int) M.l(o, 0))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static String groupOf(List<GroupRule> groups, Map<String, Object> s) {
        for (GroupRule g : groups) {
            if (g.hit(s)) {
                return g.name;
            }
        }
        return "";
    }

    /** 历史键：(host, key)。两台机器跑同一个 jar，曲线不能再串在一起。 */
    static String histKey(String host, String key) {
        return (host == null ? "" : host) + "|" + key;
    }

    /** 整机曲线的历史键后缀。 */
    static final String SYSTEM_KEY = "__system__";

    private void recordHistory(String host, double ts, Map<String, Object> system,
                               List<Map<String, Object>> services) {
        if (system != null) {
            Map<String, Object> mem = M.asMap(system.get("mem"));
            Map<String, Object> net = M.asMap(system.get("net"));
            double[] point = {
                    ts,
                    M.d(system.get("cpu"), 0),
                    mem == null ? 0 : M.d(mem.get("percent"), 0),
                    (net == null ? 0 : M.d(net.get("recv_rate"), 0)) / 1024.0,
                    // 第 5 列是上行：面板要画两条线。老版本存的历史点只有 4 列，
                    // 前端按长度兜底成 0，不需要迁移。
                    (net == null ? 0 : M.d(net.get("sent_rate"), 0)) / 1024.0};
            // 整机曲线也按主机分开存，否则两台机器的点会插进同一条线
            Deque<double[]> dq = serviceHistory.computeIfAbsent(histKey(host, SYSTEM_KEY),
                    k -> new ArrayDeque<>(180));
            synchronized (dq) {
                dq.addLast(point);
                while (dq.size() > 180) {
                    dq.removeFirst();
                }
            }
        }
        for (Map<String, Object> s : services) {
            // 历史按 (host, 服务 key) 存，否则同名不同业务/不同机器的曲线会串在一起
            String name = M.s(s.get("key"), "");
            if (name.isEmpty()) {
                name = M.s(s.get("name"), "unknown");
            }
            Deque<double[]> dq = serviceHistory.computeIfAbsent(histKey(host, name),
                    k -> new ArrayDeque<>(180));
            double cpu = M.d(s.get("cpu"), 0);
            double mem = M.d(s.get("mem_mb"), 0);
            synchronized (dq) {
                // [ts, cpu合计, 内存合计, cpu峰值, 内存峰值]：总量和单实例峰值都留，切口径不用改历史
                dq.addLast(new double[]{ts, cpu, mem,
                        M.d(s.get("cpu_max"), cpu), M.d(s.get("mem_max"), mem)});
                while (dq.size() > 180) {
                    dq.removeFirst();
                }
            }
        }
        if (serviceHistory.size() > 400) {
            // 长期不出现的服务把历史清掉，防止内存无上限
            for (Map.Entry<String, Deque<double[]>> e : serviceHistory.entrySet()) {
                Deque<double[]> dq = e.getValue();
                synchronized (dq) {
                    if (!dq.isEmpty() && ts - dq.peekLast()[0] > 900) {
                        serviceHistory.remove(e.getKey());
                    }
                }
            }
        }
    }

    public List<List<Double>> history(String name, int limit) {
        return history(null, name, limit);
    }

    /** host 为空时取当前主机；key 传 {@code __system__} 或 system 表示整机曲线。 */
    public List<List<Double>> history(String host, String name, int limit) {
        int n = Math.max(1, Math.min(180, limit));
        String h = host == null || host.isEmpty() ? activeHost : host;
        boolean sys = name == null || name.isEmpty() || SYSTEM_KEY.equals(name) || "system".equals(name);
        Deque<double[]> dq = serviceHistory.get(histKey(h, sys ? SYSTEM_KEY : name));
        List<List<Double>> out = new ArrayList<>();
        if (dq == null) {
            return out;
        }
        synchronized (dq) {
            List<double[]> all = new ArrayList<>(dq);
            int from = Math.max(0, all.size() - n);
            for (double[] p : all.subList(from, all.size())) {
                List<Double> row = new ArrayList<>(p.length);
                for (double v : p) {
                    row.add(v);
                }
                out.add(row);
            }
        }
        return out;
    }

    /** 进程明细：内嵌模式直接取内存，分离模式回连采集器的 /detail。入参是服务 key。 */
    public List<Map<String, Object>> processes(String serviceKey) {
        return detail(null, serviceKey).processes();
    }

    public List<Map<String, Object>> processes(String host, String serviceKey) {
        return detail(host, serviceKey).processes();
    }

    /**
     * 进程明细按目标主机路由。
     *
     * <p>内嵌模式下 Web 自带 detailProvider，但它只代表本机；查看另一台采集器时必须
     * 回连那台机器的 /detail，否则同名服务会张冠李戴，不同名服务则直接变成空列表，
     * 前端误显示成「进程已退出」。
     */
    public Detail detail(String host, String serviceKey) {
        Ingested in = ingestOf(host);
        if (in == null) {
            return new Detail(Collections.<Map<String, Object>>emptyList(), "主机暂无数据");
        }
        String target = hostNameOf(in);
        if (detailProvider != null && (localHost == null || localHost.equals(target))) {
            return new Detail(detailProvider.processes(serviceKey), "");
        }
        if (in.agentBase() == null) {
            return new Detail(Collections.<Map<String, Object>>emptyList(),
                    "该主机未开启诊断端点（--agent-port 0）");
        }
        try {
            String url = in.agentBase() + "/detail?key="
                    + java.net.URLEncoder.encode(serviceKey, "UTF-8");
            Map<String, Object> res = Json.parseObject(Http.get(url,
                    Collections.<String, String>emptyMap(), Duration.ofSeconds(4)));
            List<Object> rows = M.asList(res.get("processes"));
            List<Map<String, Object>> out = new ArrayList<>();
            if (rows != null) {
                for (Object o : rows) {
                    Map<String, Object> m = M.asMap(o);
                    if (m != null) {
                        out.add(m);
                    }
                }
            }
            return new Detail(out, "");
        } catch (IOException | RuntimeException e) {
            return new Detail(Collections.<Map<String, Object>>emptyList(),
                    "无法连接采集器 " + in.agentBase());
        }
    }

    private static String hostNameOf(Ingested in) {
        Map<String, Object> host = M.asMap(in.snapshot().get("host"));
        return host == null ? "" : M.s(host.get("name"), "");
    }
}
