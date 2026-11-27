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
import java.util.concurrent.ConcurrentHashMap;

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
    private final AlertEngine alerts;
    private final SseHub sse;
    private final Map<String, Ingested> hosts = new ConcurrentHashMap<>();
    private final Map<String, Deque<double[]>> serviceHistory = new ConcurrentHashMap<>();
    private final Deque<double[]> systemHistory = new ArrayDeque<>();
    private final DetailProvider detailProvider;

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
        this.alerts = new AlertEngine(config);
    }

    public AlertEngine alerts() {
        return alerts;
    }

    public long version() {
        return version;
    }

    public Map<String, Object> snapshot() {
        Ingested in = activeHost == null ? null : hosts.get(activeHost);
        return in == null ? null : in.snapshot();
    }

    public Ingested active() {
        return activeHost == null ? null : hosts.get(activeHost);
    }

    public List<String> hostNames() {
        return new ArrayList<>(hosts.keySet());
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

        List<Map<String, Object>> activeAlerts = alerts.evaluate(system, services);
        List<Map<String, Object>> events = alerts.recentEvents(40);

        Map<String, Object> full = new LinkedHashMap<>(raw);
        full.put("services", services);
        full.put("alerts", activeAlerts);
        full.put("events", events);
        full.put("thresholds", config.thresholds());
        full.put("watch", config.watch());
        full.put("mute_until", config.muteUntil());
        full.put("mute_forever", config.muteForever());

        double ts = M.d(raw.get("ts"), System.currentTimeMillis() / 1000.0);
        recordHistory(ts, system, services);

        hosts.put(hostName, new Ingested(full, ts, agentBase));
        activeHost = hostName;
        version++;
        sse.broadcast(Json.write(full));
        return full;
    }

    /** 补齐 watched / thresholds，前端表格与告警链路都依赖这两个字段。 */
    private void enrichServices(List<Map<String, Object>> services) {
        Map<String, Map<String, Object>> watchMap = new LinkedHashMap<>();
        for (Map<String, Object> w : config.watch()) {
            watchMap.put(M.s(w.get("name"), ""), w);
        }
        Map<String, Object> th = config.thresholds();
        double defCpu = M.d(th.get("service_cpu"), 0);
        double defMem = M.d(th.get("service_mem_mb"), 0);

        for (Map<String, Object> s : services) {
            String name = M.s(s.get("name"), "unknown");
            boolean watched = watchMap.containsKey(name);
            s.put("watched", watched);
            Map<String, Object> w = watchMap.getOrDefault(name, Collections.<String, Object>emptyMap());
            s.put("thresholds", M.of(
                    "cpu", M.d(w.get("cpu"), defCpu),
                    "mem_mb", M.d(w.get("mem_mb"), defMem)));
        }
        services.sort(Comparator
                .comparingDouble((Map<String, Object> s) -> M.d(s.get("mem_mb"), 0)).reversed()
                .thenComparing(Comparator.comparingDouble((Map<String, Object> s) -> M.d(s.get("cpu"), 0)).reversed()));
    }

    private void recordHistory(double ts, Map<String, Object> system, List<Map<String, Object>> services) {
        if (system != null) {
            Map<String, Object> mem = M.asMap(system.get("mem"));
            Map<String, Object> net = M.asMap(system.get("net"));
            double[] point = {
                    ts,
                    M.d(system.get("cpu"), 0),
                    mem == null ? 0 : M.d(mem.get("percent"), 0),
                    (net == null ? 0 : M.d(net.get("recv_rate"), 0)) / 1024.0};
            synchronized (systemHistory) {
                systemHistory.addLast(point);
                while (systemHistory.size() > 180) {
                    systemHistory.removeFirst();
                }
            }
        }
        for (Map<String, Object> s : services) {
            String name = M.s(s.get("name"), "unknown");
            Deque<double[]> dq = serviceHistory.computeIfAbsent(name, k -> new ArrayDeque<>(180));
            synchronized (dq) {
                dq.addLast(new double[]{ts, M.d(s.get("cpu"), 0), M.d(s.get("mem_mb"), 0)});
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
        int n = Math.max(1, Math.min(180, limit));
        if (name == null || name.isEmpty() || "__system__".equals(name) || "system".equals(name)) {
            List<List<Double>> out = new ArrayList<>();
            synchronized (systemHistory) {
                List<double[]> all = new ArrayList<>(systemHistory);
                for (double[] p : all.subList(Math.max(0, all.size() - n), all.size())) {
                    List<Double> row = new ArrayList<>(4);
                    for (double v : p) {
                        row.add(v);
                    }
                    out.add(row);
                }
            }
            return out;
        }
        Deque<double[]> dq = serviceHistory.get(name);
        List<List<Double>> out = new ArrayList<>();
        if (dq == null) {
            return out;
        }
        synchronized (dq) {
            List<double[]> all = new ArrayList<>(dq);
            for (double[] p : all.subList(Math.max(0, all.size() - n), all.size())) {
                List<Double> row = new ArrayList<>(3);
                for (double v : p) {
                    row.add(v);
                }
                out.add(row);
            }
        }
        return out;
    }

    /** 进程明细：内嵌模式直接取内存，分离模式回连采集器的 /detail。 */
    public List<Map<String, Object>> processes(String name) {
        if (detailProvider != null) {
            return detailProvider.processes(name);
        }
        Ingested in = active();
        if (in == null || in.agentBase() == null) {
            return Collections.emptyList();
        }
        try {
            String url = in.agentBase() + "/detail?name=" + java.net.URLEncoder.encode(name, "UTF-8");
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
