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
        private final double ts;
        private final String agentBase;

        public Ingested(Map<String, Object> snapshot, double ts, String agentBase) {
            this.snapshot = snapshot;
            this.ts = ts;
            this.agentBase = agentBase;
        }

        public Map<String, Object> snapshot() {
            return snapshot;
        }

        public double ts() {
            return ts;
        }

        public String agentBase() {
            return agentBase;
        }
    }

    private final Config config;
    private final SseHub sse;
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

    /** 内嵌模式下直接从采样引擎取进程明细；分离模式下退化为 HTTP 代理。 */
    public interface DetailProvider {
        List<Map<String, Object>> processes(String name);
    }

    public Hub(Config config, SseHub sse, DetailProvider detailProvider) {
        this.config = config;
        this.sse = sse;
        this.detailProvider = detailProvider;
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
     * <p>{@code online} 用「最近一次推送是否在 15 秒内」判断，采集间隔默认 2 秒，
     * 偶发抖动不会误标离线。
     */
    public List<Map<String, Object>> hostsInfo() {
        double now = System.currentTimeMillis() / 1000.0;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Ingested> e : hosts.entrySet()) {
            Ingested in = e.getValue();
            Map<String, Object> snap = in.snapshot();
            Map<String, Object> host = M.asMap(snap.get("host"));
            Map<String, Object> system = M.asMap(snap.get("system"));
            List<Object> svcs = M.asList(snap.get("services"));
            List<Object> alerts = M.asList(snap.get("alerts"));
            double age = Math.max(0, now - in.ts());
            out.add(M.of(
                    "name", e.getKey(),
                    "os", host == null ? "" : M.s(host.get("os"), ""),
                    "cores", host == null ? 0 : M.i(host.get("cores"), 0),
                    "source", M.s(snap.get("source"), ""),
                    "ts", in.ts(),
                    "age", Math.round(age * 10) / 10.0,
                    "online", age <= 15,
                    "services", svcs == null ? 0 : svcs.size(),
                    "alerts", alerts == null ? 0 : alerts.size(),
                    "proc_count", system == null ? 0 : M.i(system.get("proc_count"), 0),
                    "active", e.getKey().equals(activeHost)));
        }
        out.sort(Comparator.comparing((Map<String, Object> h) -> M.s(h.get("name"), "")));
        return out;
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
        List<Map<String, Object>> events = engine.recentEvents(40);

        Map<String, Object> full = new LinkedHashMap<>(raw);
        full.put("services", services);
        full.put("alerts", activeAlerts);
        full.put("events", events);
        full.put("thresholds", config.thresholds());
        full.put("watch", config.watch());
        full.put("groups", config.groups());
        full.put("mute_until", config.muteUntil());
        full.put("mute_forever", config.muteForever());

        double ts = M.d(raw.get("ts"), System.currentTimeMillis() / 1000.0);
        recordHistory(hostName, ts, system, services);

        hosts.put(hostName, new Ingested(full, ts, agentBase));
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
        List<GroupRule> groups = new ArrayList<>();
        for (Map<String, Object> g : config.groups()) {
            GroupRule r = new GroupRule(g);
            if (r.match != null) {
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

    /** 业务线：按配置顺序取第一个命中的正则，都不命中就是空（前端归到「未分组」）。 */
    private static final class GroupRule {
        private final String name;
        private final Pattern match;

        GroupRule(Map<String, Object> entry) {
            this.name = M.s(entry.get("name"), "");
            String re = M.s(entry.get("match"), "").trim();
            Pattern p = null;
            if (!re.isEmpty()) {
                try {
                    p = Pattern.compile(re);
                } catch (RuntimeException e) {
                    p = null;
                }
            }
            this.match = p;
        }
    }

    private static String groupOf(List<GroupRule> groups, Map<String, Object> s) {
        for (GroupRule g : groups) {
            if (g.match.matcher(M.s(s.get("key"), "")).find()
                    || g.match.matcher(M.s(s.get("artifact"), "")).find()
                    || g.match.matcher(M.s(s.get("cmd"), "")).find()
                    || g.match.matcher(M.s(s.get("name"), "")).find()) {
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
                    (net == null ? 0 : M.d(net.get("recv_rate"), 0)) / 1024.0};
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
        return processes(null, serviceKey);
    }

    public List<Map<String, Object>> processes(String host, String serviceKey) {
        if (detailProvider != null) {
            return detailProvider.processes(serviceKey);
        }
        Ingested in = ingestOf(host);
        if (in == null || in.agentBase() == null) {
            return Collections.emptyList();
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
            return out;
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }
}
