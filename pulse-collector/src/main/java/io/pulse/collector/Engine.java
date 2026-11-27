package io.pulse.collector;

import io.pulse.core.M;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 采样引擎：把「进程行 + 系统指标」聚合成一份服务视图。
 *
 * <p>它只产出原始事实（谁占了多少 CPU / 内存、监听哪些端口），
 * 阈值判定、监控名单、静音这些「业务判断」全部交给 Web 层，
 * 这样采集器可以完全无状态地部署到多台机器。
 */
public final class Engine {

    private static final Set<String> SYSTEM_USERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "nt authority\\system", "nt authority\\local service", "nt authority\\network service",
            "system", "localsystem", "root", "daemon", "window manager")));

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final ProcessSource source;
    private final SystemProbe probe;
    private final Enricher enricher;
    private final PortScanner ports;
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

    public List<Map<String, Object>> processes(String serviceName) {
        List<Map<String, Object>> rows = procRows.get(serviceName);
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
        List<ProcRow> rows = source.sample();
        Map<Integer, List<Integer>> portMap = ports.snapshot();
        Map<String, Object> system = probe.collect();

        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> details = new HashMap<>();
        Set<Integer> alive = new HashSet<>();
        int threadTotal = 0;
        List<String> excluded = exclude;

        for (ProcRow row : rows) {
            if (row.pid == 0 || row.pid == 4 || excluded.contains(row.name)) {
                continue;
            }
            if (row.memBytes <= 0 && row.threads == 0) {
                continue;
            }
            alive.add(row.pid);
            Enricher.Info info = enricher.get(row.pid);
            if (info == null) {
                enricher.request(row.pid);
                info = Enricher.Info.EMPTY;
            }
            String exe = info.exe();
            String username = info.username();
            boolean sys = isSystem(row, username, exe);
            double memMb = M.round(row.memBytes / 1048576.0, 1);
            threadTotal += row.threads;

            Map<String, Object> detail = M.of(
                    "pid", row.pid, "cpu", row.cpu, "mem_mb", memMb,
                    "threads", row.threads, "session", row.session,
                    "started", row.started, "status", row.status,
                    "exe", exe, "ports", portMap.getOrDefault(row.pid, Collections.<Integer>emptyList()));
            details.computeIfAbsent(row.name, k -> new ArrayList<>()).add(detail);

            Map<String, Object> g = groups.get(row.name);
            if (g == null) {
                g = M.of(
                        "name", row.name, "count", 0, "cpu", 0.0, "mem_mb", 0.0, "threads", 0,
                        "pids", new ArrayList<Integer>(), "ports", new ArrayList<Integer>(),
                        "username", username, "exe", exe, "system", sys,
                        "oldest_start", row.started > 0 ? row.started : now);
                groups.put(row.name, g);
            }
            g.put("count", M.i(g.get("count"), 0) + 1);
            g.put("cpu", M.d(g.get("cpu"), 0) + row.cpu);
            g.put("mem_mb", M.d(g.get("mem_mb"), 0) + memMb);
            g.put("threads", M.i(g.get("threads"), 0) + row.threads);

            @SuppressWarnings("unchecked")
            List<Integer> pids = (List<Integer>) g.get("pids");
            pids.add(row.pid);
            @SuppressWarnings("unchecked")
            List<Integer> gPorts = (List<Integer>) g.get("ports");
            for (Integer p : portMap.getOrDefault(row.pid, Collections.<Integer>emptyList())) {
                if (!gPorts.contains(p)) {
                    gPorts.add(p);
                }
            }
            double oldest = M.d(g.get("oldest_start"), 0);
            if (row.started > 0 && (oldest <= 0 || row.started < oldest)) {
                g.put("oldest_start", row.started);
            }
            g.put("system", M.b(g.get("system"), false) && sys);
            String curUser = M.s(g.get("username"), "");
            if (curUser.isEmpty() && !username.isEmpty()) {
                g.put("username", username);
            } else if (!curUser.isEmpty() && !username.isEmpty() && !curUser.equals(username)) {
                g.put("username", "多个账户");
            }
            if (M.s(g.get("exe"), "").isEmpty() && !exe.isEmpty()) {
                g.put("exe", exe);
            }
        }

        long memTotal = M.l(M.asMap(system.get("mem")).get("total"), 0);
        List<Map<String, Object>> services = new ArrayList<>(groups.values());
        for (Map<String, Object> s : services) {
            s.put("cpu", M.round(M.d(s.get("cpu"), 0), 2));
            s.put("mem_mb", M.round(M.d(s.get("mem_mb"), 0), 1));
            s.put("mem_percent", memTotal > 0
                    ? M.round(M.d(s.get("mem_mb"), 0) * 1048576.0 / memTotal * 100, 2) : 0);
            @SuppressWarnings("unchecked")
            List<Integer> pids = (List<Integer>) s.get("pids");
            pids.sort(Integer::compareTo);
            @SuppressWarnings("unchecked")
            List<Integer> ports2 = (List<Integer>) s.get("ports");
            ports2.sort(Integer::compareTo);
        }
        services.sort(Comparator
                .comparingDouble((Map<String, Object> s) -> M.d(s.get("mem_mb"), 0)).reversed()
                .thenComparing(Comparator.comparingDouble((Map<String, Object> s) -> M.d(s.get("cpu"), 0)).reversed()));

        for (List<Map<String, Object>> list : details.values()) {
            list.sort(Comparator.comparingDouble((Map<String, Object> p) -> M.d(p.get("mem_mb"), 0)).reversed());
        }
        procRows = details;
        if (now % 60 < interval) {
            enricher.prune(alive);
        }

        system.put("load", Collections.emptyList());
        system.put("proc_count", alive.size());
        system.put("thread_count", threadTotal);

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
                "services", services,
                "source", source.kind(),
                "error", error);
    }

    private static boolean isSystem(ProcRow row, String username, String exe) {
        if (row.session != null && row.session == 0) {
            return true;
        }
        String user = username == null ? "" : username.toLowerCase();
        if (SYSTEM_USERS.contains(user)) {
            return true;
        }
        if (exe == null || exe.isEmpty()) {
            return false;
        }
        String lower = exe.toLowerCase();
        return lower.startsWith("c:\\windows") || lower.startsWith("/usr/sbin") || lower.startsWith("/sbin");
    }

    private static String resolveHostName() {
        String env = System.getenv("COMPUTERNAME");
        if (env != null && !M.blank(env)) {
            return env;
        }
        env = System.getenv("HOSTNAME");
        if (env != null && !M.blank(env)) {
            return env;
        }
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-host";
        }
    }
}
