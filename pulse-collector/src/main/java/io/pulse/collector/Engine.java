package io.pulse.collector;

import io.pulse.core.M;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 采样引擎：把「进程行 + 系统指标」聚合成一份服务视图。
 *
 * <p>它只产出原始事实（谁占了多少 CPU / 内存、监听哪些端口、属于哪个服务），
 * 阈值判定、监控名单、静音这些「业务判断」全部交给 Web 层，
 * 这样采集器可以完全无状态地部署到多台机器。
 *
 * <p>「哪些进程算同一个服务」由 {@link ProcIdentity} 决定，聚合细节在
 * {@link ServiceAggregator} 里——这里只负责采样节奏、系统指标和主机信息。
 */
public final class Engine {

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final ProcessSource source;
    private final SystemProbe probe;
    private final Enricher enricher;
    private final PortScanner ports;
    private final ProcIdentity identities = new ProcIdentity();
    private final ServiceAggregator aggregator = new ServiceAggregator();
    private final int cores;
    private final String hostName;
    private final String osName;
    private final String platform;
    private final double bootSeconds;

    private volatile double interval = 2.0;
    private volatile List<String> exclude = Collections.unmodifiableList(Arrays.asList(
            "Idle", "System Idle Process", "Memory Compression", "Registry"));
    private volatile int agentPort;
    private volatile Map<String, Object> snapshot;
    private volatile long version;
    private volatile String error = "";
    private volatile boolean running;
    private Map<String, List<Map<String, Object>>> procRows = new HashMap<>();

    public Engine() {
        this.cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        this.enricher = new Enricher();
        this.ports = new PortScanner(15_000);
        this.probe = SystemProbe.create(cores);
        this.source = Win32.isWindows()
                ? new WinProcessSource(cores) : new LinuxProcessSource(cores);
        this.hostName = resolveHostName();
        this.osName = System.getProperty("os.name", "unknown") + " " + System.getProperty("os.version", "");
        this.platform = osName + " (" + System.getProperty("os.arch", "") + ")";
        this.bootSeconds = System.currentTimeMillis() / 1000.0 - probe.uptimeSeconds();
    }

    /** (host, key) 的主键，Web 用它判断哪台机器是内嵌采集器。 */
    public String hostName() {
        return hostName;
    }

    /**
     * Linux 页大小自检结果，启动时打一行；Windows 返回空串。
     *
     * <p>内存列的口径全押在页大小上，错了会整体差 16 倍却毫无征兆，所以让采集器自己报一次。
     */
    public String pageSizeReport() {
        return source instanceof LinuxProcessSource ? LinuxProcessSource.pageSizeReport() : "";
    }

    public void setInterval(double seconds) {
        this.interval = Math.max(0.5, Math.min(10, seconds));
    }

    public double interval() {
        return interval;
    }

    public void setExclude(List<String> names) {
        if (names != null && !names.isEmpty()) {
            this.exclude = Collections.unmodifiableList(new ArrayList<>(names));
        }
    }

    public void setAgentPort(int port) {
        this.agentPort = port;
    }

    public String sourceKind() {
        return source.kind();
    }

    public String error() {
        return error;
    }

    public Map<String, Object> snapshot() {
        return snapshot;
    }

    public long version() {
        return version;
    }

    /** serviceKey 是 {@link ProcIdentity.Id#key}，不再是展示名。 */
    public List<Map<String, Object>> processes(String serviceKey) {
        List<Map<String, Object>> rows = procRows.get(serviceKey);
        return rows == null ? Collections.<Map<String, Object>>emptyList() : new ArrayList<>(rows);
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        enricher.start();
        ports.start();
        Thread loop = new Thread(this::loop, "pulse-sampler");
        loop.setDaemon(true);
        loop.start();
    }

    public synchronized void stop() {
        running = false;
        enricher.shutdown();
        ports.shutdown();
    }

    private void loop() {
        while (running) {
            long started = System.nanoTime();
            try {
                error = ""; // 成功一次就清掉上次的异常，否则面板会一直挂着旧错误
                Map<String, Object> snap = collectOnce();
                snap.put("cost_ms", Math.round((System.nanoTime() - started) / 100_000.0) / 10.0);
                snapshot = snap;
                version++;
            } catch (Throwable t) {
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
                System.err.println("[pulse] 采样异常: " + error);
            }
            double cost = (System.nanoTime() - started) / 1e9;
            long sleep = Math.max(200, (long) ((interval - cost) * 1000));
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 采集一次，返回未附加告警信息的原始快照。 */
    public Map<String, Object> collectOnce() {
        double now = System.currentTimeMillis() / 1000.0;
        if (!running) {
            // --once：端口扫描线程还没启动，先同步扫一次，否则 instances 全是空
            ports.scanNow();
        }
        List<ProcRow> rows = source.sample();
        Map<Integer, List<Integer>> portMap = ports.snapshot();
        Map<Integer, PortScanner.Stat> portStats = ports.stats();
        Map<String, Object> system = probe.collect();
        long memTotal = M.l(M.asMap(system.get("mem")).get("total"), 0);

        ServiceAggregator.Result res = aggregator.aggregate(
                rows, portMap, portStats,
                enricher::meta, identities::of, new HashSet<>(exclude), memTotal, now);
        procRows = res.details;
        if (now % 60 < interval) {
            enricher.prune(res.alive);
            identities.prune(res.alive);
        }

        system.put("load", Collections.emptyList());
        system.put("proc_count", res.alive.size());
        system.put("thread_count", res.threadTotal);
        // 端口可读进程占比：非 root 下会明显小于 1，前端据此提示「实例身份不完整」
        system.put("port_coverage", M.round(ports.coverage(), 3));

        Map<String, Object> host = M.of(
                "name", hostName,
                "os", osName,
                "cores", cores,
                "uptime", probe.uptimeSeconds(),
                "boot_time", bootSeconds,
                "platform", platform,
                "runtime", "Java " + System.getProperty("java.version"),
                "agent_port", agentPort);

        return M.of(
                "ts", now,
                "time", HMS.format(Instant.ofEpochSecond((long) now)),
                "interval", interval,
                "host", host,
                "system", system,
                "services", res.services,
                "source", source.kind(),
                "error", error);
    }

    /**
     * 主机名是 (host, key) 的主键，猜错会让两台机器在面板里互相覆盖。
     * 优先级：显式 {@code -Dpulse.host} / {@code --host-name} → COMPUTERNAME → HOSTNAME
     * → /etc/hostname（systemd 不注入 HOSTNAME，这个最可靠）→ 反查本机。
     */
    private static String resolveHostName() {
        String explicit = System.getProperty("pulse.host", "");
        if (!M.blank(explicit)) {
            return explicit.trim();
        }
        String env = System.getenv("COMPUTERNAME");
        if (env != null && !M.blank(env)) {
            return env;
        }
        env = System.getenv("HOSTNAME");
        if (env != null && !M.blank(env)) {
            return env;
        }
        for (String line : LinuxProbe.readLines("/etc/hostname")) {
            if (!M.blank(line)) {
                return line.trim();
            }
        }
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-host";
        }
    }
}
