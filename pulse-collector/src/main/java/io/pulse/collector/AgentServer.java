package io.pulse.collector;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.pulse.core.Http;
import io.pulse.core.Json;
import io.pulse.core.M;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 采集器自带的轻量 HTTP 端点。
 *
 * <p>它的作用不是给浏览器用（那是 Web 层的事），而是：
 * 1) 让 Web 层能代理「进程明细」这种大体量数据，避免每个采样周期都塞进推送；
 * 2) 运维直接 curl 一下就能确认采集器活着、采到了什么。
 */
public final class AgentServer {

    private final Engine engine;
    private final HttpServer server;

    public AgentServer(Engine engine, String host, int port) throws IOException {
        this.engine = engine;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 64);
        this.server.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "pulse-agent");
            t.setDaemon(true);
            return t;
        }));
        this.server.createContext("/health", this::health);
        this.server.createContext("/snapshot", this::snapshot);
        this.server.createContext("/detail", this::detail);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    private void health(HttpExchange ex) {
        Http.sendJson(ex, 200, M.of(
                "ok", true,
                "source", engine.sourceKind(),
                "version", engine.version(),
                "has_data", engine.snapshot() != null,
                "interval", engine.interval(),
                "error", engine.error()));
    }

    private void snapshot(HttpExchange ex) {
        Map<String, Object> snap = engine.snapshot();
        if (snap == null) {
            Http.error(ex, 503, "正在采集第一份数据，请稍候");
            return;
        }
        Http.sendJson(ex, 200, snap);
    }

    private void detail(HttpExchange ex) {
        Map<String, String> q = Http.query(ex.getRequestURI());
        String key = q.containsKey("key") ? q.get("key") : q.getOrDefault("name", "");
        Map<String, Object> snap = engine.snapshot();
        if (snap == null) {
            Http.error(ex, 503, "数据尚未就绪");
            return;
        }
        if (key.isEmpty()) {
            Http.error(ex, 400, "key 不能为空");
            return;
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> services = (List<Map<String, Object>>) snap.get("services");
        Map<String, Object> svc = services.stream()
                .filter(s -> key.equals(M.s(s.get("key"), "")) || key.equals(M.s(s.get("name"), "")))
                .findFirst().orElse(null);
        if (svc == null) {
            Http.error(ex, 404, "未找到该服务");
            return;
        }
        Http.sendJson(ex, 200, M.of("service", svc,
                "processes", engine.processes(M.s(svc.get("key"), key))));
    }

    /** 诊断用：直接打印一份快照。 */
    public static String prettySnapshot(Engine engine) {
        Map<String, Object> snap = engine.snapshot();
        return snap == null ? "{}" : Json.write(snap);
    }
}
