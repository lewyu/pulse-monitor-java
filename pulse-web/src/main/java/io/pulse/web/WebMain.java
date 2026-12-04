package io.pulse.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.pulse.collector.Engine;
import io.pulse.core.AlertEngine;
import io.pulse.core.Config;
import io.pulse.core.Http;
import io.pulse.core.Json;
import io.pulse.core.M;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Web 层入口：配置 + 告警 + SSE + 静态面板。
 *
 * <p>数据来源两种：
 * <ul>
 *   <li>分离部署（默认）：采集器 POST /api/ingest 推过来；</li>
 *   <li>内嵌采集（--embedded）：本进程内起一个 Engine，单机双击即可用。</li>
 * </ul>
 */
public final class WebMain {

    private static String token = "";
    private static Hub hub;
    private static SseHub sse;

    public static void main(String[] args) throws Exception {
        String host = "0.0.0.0";
        int port = 8777;
        boolean open = false;
        boolean embedded = false;
        String configPath = System.getenv().getOrDefault("PULSE_CONFIG", "config.json");
        token = System.getenv().getOrDefault("PULSE_TOKEN", "");

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--host":
                    host = args[++i];
                    break;
                case "--port":
                    port = Integer.parseInt(args[++i]);
                    break;
                case "--open":
                    open = true;
                    break;
                case "--embedded":
                    embedded = true;
                    break;
                case "--config":
                    configPath = args[++i];
                    break;
                case "--token":
                    token = args[++i];
                    break;
                case "--host-name":
                    // 仅内嵌模式有意义：单机部署时主机名也会进 (host, key)
                    System.setProperty("pulse.host", args[++i]);
                    break;
                case "-h":
                case "--help":
                    printHelp();
                    return;
                default:
                    System.err.println("未知参数: " + arg);
                    printHelp();
                    System.exit(2);
            }
        }

        if (M.blank(token) && ("0.0.0.0".equals(host) || "::".equals(host))) {
            System.err.println("[pulse-web] 未设置 PULSE_TOKEN / --token：面板与 /api/*（含改配置、静音）"
                    + "对所有能访问该端口的人开放；公网或办公网部署请加口令，或用防火墙限制来源。");
        }

        Config config = new Config(Paths.get(configPath));
        CONFIG = config;
        sse = new SseHub();
        Engine engine = embedded ? new Engine() : null;
        if (engine != null) {
            engine.setInterval(config.interval());
            engine.setExclude(config.exclude());
        }
        final Engine engineRef = engine;
        hub = new Hub(config, sse, engine == null ? null : engine::processes,
                engine == null ? null : engine.hostName());

        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 128);
        server.setExecutor(Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "pulse-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", WebMain::dispatch);
        server.start();

        if (engineRef != null) {
            startEmbedded(engineRef, config);
        }

        String shownHost = host.equals("0.0.0.0") || host.equals("::") ? "127.0.0.1" : host;
        String url = "http://" + shownHost + ":" + port;
        System.out.printf("[pulse-web] 面板已启动 -> %s%n", url);
        System.out.printf("[pulse-web] 数据模式：%s%n", embedded ? "内嵌采集（单进程）" : "等待采集器推送 /api/ingest");
        System.out.printf("[pulse-web] 配置文件：%s%s%n", Paths.get(configPath).toAbsolutePath(),
                M.blank(token) ? "" : "（已启用口令）");

        if (open) {
            try {
                java.awt.Desktop.getDesktop().browse(URI.create(url));
            } catch (Exception e) {
                System.out.println("[pulse-web] 自动打开浏览器失败，请手动访问上面的地址");
            }
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (engineRef != null) {
                engineRef.stop();
            }
            sse.shutdown();
            server.stop(0);
        }));
    }

    /** 内嵌模式：把采样结果喂给 Hub，同时跟随配置文件里的采样间隔。 */
    private static void startEmbedded(Engine engine, Config config) {
        engine.start();
        Thread feeder = new Thread(() -> {
            long lastVersion = -1;
            double lastInterval = config.interval();
            while (true) {
                try {
                    if (config.interval() != lastInterval) {
                        lastInterval = config.interval();
                        engine.setInterval(lastInterval);
                    }
                    Map<String, Object> snap = engine.snapshot();
                    long version = engine.version();
                    if (snap != null && version != lastVersion) {
                        lastVersion = version;
                        hub.ingest(snap, "127.0.0.1");
                    }
                    Thread.sleep(120);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable t) {
                    System.err.println("[pulse-web] 内嵌采集异常: " + t);
                }
            }
        }, "pulse-feeder");
        feeder.setDaemon(true);
        feeder.start();
    }

    // ------------------------------------------------------------------ 路由

    private static void dispatch(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            if (path.startsWith("/api")) {
                if (!M.blank(token) && !token.equals(tokenOf(exchange))) {
                    Http.error(exchange, 401, "unauthorized");
                    return;
                }
                routeApi(exchange, path);
                return;
            }
            serveStatic(exchange, path);
        } catch (Exception e) {
            System.err.println("[pulse-web] " + path + " 处理失败: " + e);
            Http.error(exchange, 500, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static String tokenOf(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("x-token");
        if (!M.blank(header)) {
            return header;
        }
        return Http.query(exchange.getRequestURI()).getOrDefault("token", "");
    }

    private static void routeApi(HttpExchange exchange, String path) throws IOException {
        String method = exchange.getRequestMethod();
        Map<String, String> q = Http.query(exchange.getRequestURI());
        // 多主机：所有读接口都接受 host 参数，空则用最近一次推送的机器（单机部署行为不变）
        String hostParam = q.getOrDefault("host", "");
        switch (path) {
            case "/api/health":
                Http.sendJson(exchange, 200, health());
                break;
            case "/api/hosts":
                Http.sendJson(exchange, 200, M.of(
                        "hosts", hub.hostsInfo(),
                        "active", hub.activeHostName() == null ? "" : hub.activeHostName()));
                break;
            case "/api/snapshot":
                Map<String, Object> snap = hub.snapshot(hostParam);
                if (snap == null) {
                    Http.error(exchange, 503, M.blank(hostParam)
                            ? "正在等待采集数据，请稍候" : "主机 " + hostParam + " 暂无数据");
                    return;
                }
                Http.sendJson(exchange, 200, snap);
                break;
            case "/api/stream":
                sse.handle(exchange);
                break;
            case "/api/history":
                // 老前端传 name，新前端传 key；__system__ 是整机曲线
                String id = q.containsKey("key") ? q.get("key") : q.getOrDefault("name", "__system__");
                int limit = (int) M.l(q.getOrDefault("limit", "180"), 180);
                Http.sendJson(exchange, 200, M.of("key", id, "host", hostParam,
                        "points", hub.history(hostParam, id, limit)));
                break;
            case "/api/service":
                serviceDetail(exchange, hostParam);
                break;
            case "/api/config":
                if ("POST".equals(method)) {
                    Map<String, Object> patch = Http.jsonBody(exchange);
                    Map<String, Object> updated = CONFIG.update(patch);
                    hub.refreshEventWindow();
                    Http.sendJson(exchange, 200, updated);
                } else {
                    Http.sendJson(exchange, 200, CONFIG.data());
                }
                break;
            case "/api/watch":
                Map<String, Object> body = Http.jsonBody(exchange);
                Http.sendJson(exchange, 200, addWatch(body));
                break;
            case "/api/mute":
                Http.sendJson(exchange, 200, mute(exchange));
                break;
            case "/api/ingest":
                if (!"POST".equals(method)) {
                    Http.error(exchange, 405, "只支持 POST");
                    return;
                }
                Map<String, Object> raw = Http.jsonBody(exchange);
                if (raw.get("services") == null) {
                    Http.error(exchange, 400, "缺少 services 字段");
                    return;
                }
                String remote = exchange.getRemoteAddress() == null ? null
                        : exchange.getRemoteAddress().getAddress().getHostAddress();
                Map<String, Object> full = hub.ingest(raw, remote);
                Http.sendJson(exchange, 200, M.of("ok", true, "ts", full.get("ts"), "version", hub.version()));
                break;
            default:
                if (path.startsWith("/api/watch/") && "DELETE".equals(method)) {
                    String watchName = java.net.URLDecoder.decode(
                            path.substring("/api/watch/".length()), "UTF-8");
                    Http.sendJson(exchange, 200, removeWatch(watchName));
                    return;
                }
                Http.error(exchange, 404, "接口不存在: " + path);
        }
    }

    private static Config CONFIG;

    private static Map<String, Object> health() {
        Map<String, Object> snap = hub.snapshot();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("version", hub.version());
        out.put("has_data", snap != null);
        out.put("source", snap == null ? "" : M.s(snap.get("source"), ""));
        out.put("hosts", hub.hostNames());
        out.put("host_list", hub.hostsInfo());
        out.put("active_host", hub.activeHostName() == null ? "" : hub.activeHostName());
        out.put("sse_clients", sse.size());
        out.put("error", snap == null ? "" : M.s(snap.get("error"), ""));
        return out;
    }

    private static void serviceDetail(HttpExchange exchange, String host) throws IOException {
        Map<String, String> q = Http.query(exchange.getRequestURI());
        String key = q.containsKey("key") ? q.get("key") : q.getOrDefault("name", "");
        Map<String, Object> snap = hub.snapshot(host);
        if (snap == null) {
            Http.error(exchange, 503, "数据尚未就绪");
            return;
        }
        if (M.blank(key)) {
            Http.error(exchange, 400, "key 不能为空");
            return;
        }
        // host 为空时 snapshot() 会退回 activeHost；activeHost 可能在这之后又被下一帧改掉。
        // 用快照里实际命中的主机名固定住后续明细查询，否则会出现「A 的服务 + B 的进程」。
        Map<String, Object> hostInfo = M.asMap(snap.get("host"));
        String resolvedHost = M.s(hostInfo == null ? null : hostInfo.get("name"), host);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> services = (List<Map<String, Object>>) snap.get("services");
        Map<String, Object> svc = services.stream()
                .filter(s -> key.equals(M.s(s.get("key"), "")) || key.equals(M.s(s.get("name"), "")))
                .findFirst().orElse(null);
        if (svc == null) {
            Http.error(exchange, 404, "未找到该服务");
            return;
        }
        Hub.Detail detail = hub.detail(resolvedHost, M.s(svc.get("key"), key));
        Http.sendJson(exchange, 200, M.of("service", svc,
                "processes", detail.processes(), "process_error", detail.error()));
    }

    /** 监控名单支持三种寻址：key（最稳定）、match 正则（批量纳入）、name（旧格式）。 */
    private static Map<String, Object> addWatch(Map<String, Object> body) {
        String key = M.s(body.get("key"), "").trim();
        String name = M.s(body.get("name"), "").trim();
        String match = M.s(body.get("match"), "").trim();
        if (key.isEmpty() && name.isEmpty() && match.isEmpty()) {
            return M.of("ok", false, "detail", "key / name / match 至少填一个");
        }
        List<Object> watch = new ArrayList<>();
        for (Map<String, Object> w : CONFIG.watch()) {
            boolean same = !key.isEmpty()
                    ? key.equals(M.s(w.get("key"), "")) || key.equals(M.s(w.get("name"), ""))
                    : name.equals(M.s(w.get("name"), "")) || name.equals(M.s(w.get("key"), ""));
            if (!same) {
                watch.add(w);
            }
        }
        Map<String, Object> entry = M.of();
        if (!key.isEmpty()) {
            entry.put("key", key);
        }
        if (!name.isEmpty()) {
            entry.put("name", name);
        }
        if (!match.isEmpty()) {
            entry.put("match", match);
        }
        for (String f : new String[]{"cpu", "mem_mb"}) {
            Object v = body.get(f);
            if (v != null && !"".equals(v)) {
                entry.put(f, M.d(v, 0));
            }
        }
        for (String f : new String[]{"cpu_mode", "mem_mode"}) {
            String v = M.s(body.get(f), "").trim();
            if (!v.isEmpty()) {
                entry.put(f, Config.mode(v));
            }
        }
        int expect = (int) Math.max(0, Math.min(10000, M.l(body.get("expected_instances"), 0)));
        if (expect > 0) {
            entry.put("expected_instances", expect);
        }
        watch.add(entry);
        Map<String, Object> updated = CONFIG.update(M.of("watch", watch));
        return M.of("ok", true, "watch", updated.get("watch"));
    }

    private static Map<String, Object> removeWatch(String id) {
        List<Object> watch = new ArrayList<>();
        for (Map<String, Object> w : CONFIG.watch()) {
            if (!id.equals(M.s(w.get("key"), "")) && !id.equals(M.s(w.get("name"), ""))) {
                watch.add(w);
            }
        }
        Map<String, Object> updated = CONFIG.update(M.of("watch", watch));
        return M.of("ok", true, "watch", updated.get("watch"));
    }

    private static Map<String, Object> mute(HttpExchange exchange) throws IOException {
        Map<String, Object> payload = Http.jsonBody(exchange);
        boolean forever = M.b(payload.get("forever"), false);
        double minutes = M.d(payload.get("minutes"), 0);
        if (Double.isNaN(minutes)) {
            minutes = 0;
        }
        AlertEngine.MuteResult res = hub.setMute(minutes, forever);
        double now = System.currentTimeMillis() / 1000.0;
        return M.of(
                "ok", true,
                "mute_until", res.until(),
                "muted", res.until() > now,
                "forever", res.until() > now && res.until() - now >= Config.MUTE_FOREVER_MIN,
                "remain_seconds", Math.max(0, (long) (res.until() - now)),
                "suppressed", res.restored());
    }

    // ------------------------------------------------------------------ 静态资源

    private static void serveStatic(HttpExchange exchange, String path) {
        String rel = path.equals("/") ? "index.html"
                : path.equals("/favicon.ico") ? "favicon.svg"
                : path.startsWith("/static/") ? path.substring("/static/".length())
                : null;
        if (rel == null || rel.contains("..")) {
            Http.error(exchange, 404, "not found");
            return;
        }
        String contentType = contentType(rel);
        try (InputStream in = WebMain.class.getResourceAsStream("/static/" + rel)) {
            if (in == null) {
                Http.error(exchange, 404, "not found");
                return;
            }
            byte[] body = M.bytes(in);
            String cache = rel.endsWith(".html") ? "no-cache" : "public, max-age=60";
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", cache);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        } catch (IOException e) {
            Http.error(exchange, 500, "读取静态资源失败");
        }
    }

    private static String contentType(String file) {
        String lower = file.toLowerCase();
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        return "application/octet-stream";
    }

    private static void printHelp() {
        System.out.println("Pulse Web\n"
                + "\n"
                + "  --host <ip>       监听地址，默认 0.0.0.0（所有网卡；仅本机访问用 127.0.0.1）\n"
                + "  --port <n>        端口，默认 8777\n"
                + "  --embedded        单进程模式：内置采集器，不用另外启动 pulse-collector\n"
                + "  --config <path>   配置文件路径，默认 config.json\n"
                + "  --token <口令>    启用后 /api/* 需要 x-token 或 ?token=\n"
                + "  --host-name <名字> 内嵌模式下上报的主机名，默认取 /etc/hostname 或 $HOSTNAME\n"
                + "  --open            启动后打开浏览器");
    }
}
