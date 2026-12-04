package io.pulse.collector;

import io.pulse.core.Http;
import io.pulse.core.Json;
import io.pulse.core.M;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 采集器入口。
 *
 * <p>两种运行方式：
 * <ul>
 *   <li>推模式（推荐）：{@code --push-to http://web:8777}，每采一次就把快照 POST 给 Web，
 *       顺带每 15 秒拉一次 Web 的配置同步采样间隔与排除名单；</li>
 *   <li>独立模式：不加 {@code --push-to}，只在本机 8778 暴露 /snapshot 供排查。</li>
 * </ul>
 */
public final class CollectorMain {

    public static void main(String[] args) throws Exception {
        String pushTo = null;
        String agentHost = "0.0.0.0";
        int agentPort = 8778;
        double interval = 2.0;
        String token = System.getenv().getOrDefault("PULSE_TOKEN", "");
        boolean once = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--push-to":
                    pushTo = strip(args[++i]);
                    break;
                case "--agent-host":
                    agentHost = args[++i];
                    break;
                case "--agent-port":
                    agentPort = Integer.parseInt(args[++i]);
                    break;
                case "--interval":
                    interval = Double.parseDouble(args[++i]);
                    break;
                case "--token":
                    token = args[++i];
                    break;
                case "--host-name":
                    // 多机部署时主机名是 (host, key) 的主键，允许显式覆盖（容器里尤其需要）
                    System.setProperty("pulse.host", args[++i]);
                    break;
                case "--once":
                    once = true;
                    break;
                case "-h":
                case "--help":
                    printHelp();
                    return;
                default:
                    System.err.println("未知参数: " + a);
                    printHelp();
                    System.exit(2);
            }
        }

        Engine engine = new Engine();
        engine.setInterval(interval);

        if (once) {
            System.out.println(Json.write(engine.collectOnce()));
            return;
        }

        AgentServer agent = null;
        if (agentPort > 0) {
            agent = new AgentServer(engine, agentHost, agentPort);
            agent.start();
            engine.setAgentPort(agentPort);
            if (!isLoopback(agentHost)) {
                System.err.println("[pulse-collector] 诊断端点绑定在 " + agentHost + ":" + agentPort
                        + "，该端口没有鉴权（/snapshot、/detail 会暴露进程命令行），请用防火墙限制来源。");
            }
        }
        engine.start();

        System.out.printf("[pulse-collector] 采集源=%s 核心=%d 间隔=%.1fs%s%n",
                engine.sourceKind(), Runtime.getRuntime().availableProcessors(), interval,
                pushTo == null ? " （独立模式）" : " -> " + pushTo);
        String pageSize = engine.pageSizeReport();
        if (!pageSize.isEmpty()) {
            System.out.println("[pulse-collector] " + pageSize);
        }
        if (agentPort > 0) {
            System.out.printf("[pulse-collector] 本机诊断端点 http://%s:%d/snapshot%n", agentHost, agentPort);
        }

        AgentServer finalAgent = agent;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            engine.stop();
            if (finalAgent != null) {
                finalAgent.stop();
            }
        }));

        if (pushTo == null) {
            // 独立模式：没有消费方，主线程守着直到 Ctrl+C
            Thread.currentThread().join();
            return;
        }

        pushLoop(engine, strip(pushTo), token);
    }

    private static void pushLoop(Engine engine, String base, String token) {
        String ingestUrl = base + "/api/ingest";
        String configUrl = base + "/api/config";
        Map<String, String> headers = M.blank(token)
                ? Collections.<String, String>emptyMap()
                : Collections.singletonMap("x-token", token);
        long lastVersion = -1;
        long lastConfigAt = 0;
        long lastFailLog = 0;
        String lastError = "";

        while (true) {
            long now = System.currentTimeMillis();
            if (now - lastConfigAt > 15_000) {
                lastConfigAt = now;
                try {
                    Map<String, Object> cfg = Json.parseObject(Http.get(configUrl, headers, Duration.ofSeconds(5)));
                    engine.setInterval(M.d(cfg.get("interval"), engine.interval()));
                    List<Object> ex = M.asList(cfg.get("exclude"));
                    if (ex != null) {
                        List<String> names = new ArrayList<>();
                        for (Object o : ex) {
                            names.add(M.s(o, ""));
                        }
                        engine.setExclude(names);
                    }
                } catch (IOException e) {
                    // Web 还没起来很正常，下个周期再试
                }
            }

            Map<String, Object> snap = engine.snapshot();
            long version = engine.version();
            if (snap != null && version != lastVersion) {
                lastVersion = version;
                try {
                    Http.postJson(ingestUrl, Json.write(snap), headers, Duration.ofSeconds(8));
                    lastError = "";
                } catch (IOException e) {
                    String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    if (!msg.equals(lastError) || now - lastFailLog > 30_000) {
                        System.err.println("[pulse-collector] 推送失败：" + msg + "（继续重试）");
                        lastError = msg;
                        lastFailLog = now;
                    }
                }
            }
            try {
                Thread.sleep(Math.max(200, (long) (engine.interval() * 1000 / 2)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean isLoopback(String host) {
        return "127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host);
    }

    private static String strip(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static void printHelp() {
        System.out.println("Pulse 采集器\n"
                + "\n"
                + "  --push-to <url>     推送到 Web 层，例如 http://127.0.0.1:8777\n"
                + "  --agent-port <n>    本机诊断端口，默认 8778，0 表示关闭\n"
                + "  --agent-host <ip>   诊断端点绑定地址，默认 0.0.0.0（Web 需回连 /detail；仅本机用 127.0.0.1）\n"
                + "  --host-name <名字>  上报给面板的主机名，默认取 /etc/hostname 或 $HOSTNAME\n"
                + "  --interval <秒>     初始采样间隔，默认 2（推模式下会被 Web 配置覆盖）\n"
                + "  --token <口令>      与 Web 层 PULSE_TOKEN 一致时自动带上 x-token\n"
                + "  --once              只采一次并打印 JSON，便于排查");
    }
}
