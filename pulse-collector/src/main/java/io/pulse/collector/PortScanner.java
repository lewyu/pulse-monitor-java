package io.pulse.collector;

import com.sun.jna.Memory;
import com.sun.jna.ptr.IntByReference;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 端口 -> 进程映射，以及每个监听端口的积压（backlog）。
 *
 * <p>变化很慢，15 秒刷一次并放在独立线程，不占用采样主循环的时间。
 * Windows 走 GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)；
 * Linux 走 /proc/net/tcp{,6} 的 inode（只取 LISTEN）再用 /proc/&lt;pid&gt;/fd
 * 里的 socket:[inode] 反查 pid（拿不到时返回空，不影响其他指标）。
 *
 * <p>除了「pid 监听哪些端口」，这里还保留了 LISTEN 行的 {@code tx_queue:rx_queue}
 * 后半段：LISTEN 状态下它就是「已完成三次握手、还没被 accept」的连接数，
 * 也就是 backlog 的实时占用。进程 CPU 只有 5% 但连接全排在队列里时，只有这个数字能看出来。
 *
 * <p>注意：非 root 账户只能读到自己进程的 fd 目录，跨账户的服务端口会缺失，
 * 这种情况会通过 {@link #coverage()} 暴露出来并在 stderr 提示一次，正常部署请用 root 运行采集器。
 */
public final class PortScanner extends Thread {

    /** 一个监听端口的汇总；{@code pids} 多于一个说明是 SO_REUSEPORT / fork 共享端口。 */
    public static final class Stat {
        private final int port;
        private final int backlog;
        private final List<Integer> pids;

        Stat(int port, int backlog, List<Integer> pids) {
            this.port = port;
            this.backlog = backlog;
            this.pids = pids;
        }

        public int port() {
            return port;
        }

        /** 未 accept 连接数；Windows 或不支持时恒为 0。 */
        public int backlog() {
            return backlog;
        }

        public List<Integer> pids() {
            return pids;
        }

        public boolean shared() {
            return pids.size() > 1;
        }
    }

    private static final int TCP_TABLE_OWNER_PID_LISTENER = 3;
    private static final int AF_INET = 2;
    private static final int AF_INET6 = 23;
    private static final int ERROR_INSUFFICIENT_BUFFER = 122;

    /** /proc/net/tcp 里 st=0A 即 TCP_LISTEN。 */
    private static final String TCP_LISTEN = "0A";

    /** 一次扫描的完整结果：三个字段必须来自同一帧，分开读会出现「端口没了但 stat 还在」。 */
    private static final class Scan {
        final Map<Integer, List<Integer>> ports;
        final Map<Integer, Stat> stats;
        final double coverage;

        Scan(Map<Integer, List<Integer>> ports, Map<Integer, Stat> stats, double coverage) {
            this.ports = ports;
            this.stats = stats;
            this.coverage = coverage;
        }
    }

    /** 一个 LISTEN socket：端口 + 未 accept 连接数。 */
    private static final class Listen {
        final int port;
        final int backlog;

        Listen(int port, int backlog) {
            this.port = port;
            this.backlog = backlog;
        }
    }

    private final boolean windows = Win32.isWindows();
    private final String procRoot;
    private volatile Map<Integer, List<Integer>> ports = new HashMap<>();
    private volatile Map<Integer, Stat> stats = Collections.emptyMap();
    private volatile double coverage = 1.0;
    private volatile boolean running = true;
    private volatile boolean warned;
    private final long intervalMs;

    public PortScanner(long intervalMs) {
        this(intervalMs, System.getProperty("pulse.proc", "/proc"));
    }

    /** 测试用：可把 /proc 指到一棵假的目录树（-Dpulse.proc=...）。 */
    PortScanner(long intervalMs, String procRoot) {
        super("pulse-ports");
        setDaemon(true);
        this.intervalMs = Math.max(1000, intervalMs);
        this.procRoot = procRoot == null || procRoot.isEmpty() ? "/proc" : procRoot;
    }

    /** pid -> 监听端口（保持原契约，前端实例明细仍用它）。 */
    public Map<Integer, List<Integer>> snapshot() {
        return ports;
    }

    /** 端口 -> 归属 pid / backlog。 */
    public Map<Integer, Stat> stats() {
        return stats;
    }

    /** 端口可读进程占比：1.0 表示全部进程的 fd 都读得到。非 root 下会明显小于 1。 */
    public double coverage() {
        return coverage;
    }

    public void shutdown() {
        running = false;
        interrupt();
    }

    @Override
    public void run() {
        while (running) {
            scanNow();
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 同步扫一次。
     *
     * <p>后台线程还没起来时（{@code --once}、单元测试）端口是空的，
     * 那样 instances / port_stats 会全是 0 —— 上机诊断看到的就是假象。
     */
    public void scanNow() {
        try {
            Scan scan = windows ? scanWindows() : scanLinux();
            if (scan != null) {
                ports = scan.ports;
                stats = scan.stats;
                coverage = scan.coverage;
            }
        } catch (Throwable t) {
            // 扫描失败保留上一次结果
        }
    }

    private Scan scanWindows() {
        Map<Integer, List<Integer>> map = new HashMap<>();
        readTable(AF_INET, map);
        readTable(AF_INET6, map);
        for (Map.Entry<Integer, List<Integer>> e : map.entrySet()) {
            e.getValue().sort(Integer::compareTo);
        }
        // Windows 的 LISTEN 表拿不到排队长度，backlog 统一为 0
        return new Scan(map, buildStats(map, Collections.<Integer, Integer>emptyMap()), 1.0);
    }

    private void readTable(int family, Map<Integer, List<Integer>> map) {
        IntByReference size = new IntByReference(0);
        Win32.IpHlpApi.I.GetExtendedTcpTable(null, size, false, family, TCP_TABLE_OWNER_PID_LISTENER, 0);
        int bufSize = Math.max(4096, size.getValue());
        Memory table = new Memory(bufSize);
        size.setValue(bufSize);
        int rc = Win32.IpHlpApi.I.GetExtendedTcpTable(table, size, false, family, TCP_TABLE_OWNER_PID_LISTENER, 0);
        if (rc == ERROR_INSUFFICIENT_BUFFER) {
            table = new Memory(size.getValue());
            rc = Win32.IpHlpApi.I.GetExtendedTcpTable(table, size, false, family, TCP_TABLE_OWNER_PID_LISTENER, 0);
        }
        if (rc != 0) {
            return;
        }
        int count = table.getInt(0);
        // MIB_TCPROW_OWNER_PID: state(4) localAddr(4) localPort(4) remoteAddr(4) remotePort(4) pid(4)
        int rowSize = 24;
        for (int i = 0; i < count; i++) {
            long row = 4L + (long) i * rowSize;
            int state = table.getInt(row);
            if (state != Win32.MIB_TCP_STATE_LISTEN) {
                continue;
            }
            int rawPort = table.getInt(row + 8);
            int port = ((rawPort & 0xFF) << 8) | ((rawPort >> 8) & 0xFF);
            int pid = table.getInt(row + 20);
            if (pid <= 0 || port <= 0) {
                continue;
            }
            List<Integer> list = map.computeIfAbsent(pid, k -> new ArrayList<>(2));
            if (!list.contains(port)) {
                list.add(port);
            }
        }
    }

    // ------------------------------------------------------------------ Linux

    /**
     * 两步走：先建 inode -> (端口, backlog)（只收 LISTEN），再遍历进程 fd 里的 socket:[inode]。
     * inode 是内核给每个 socket 的唯一编号，跨 tcp / tcp6 也不会撞。
     */
    private Scan scanLinux() {
        Map<Long, Listen> inodePort = new HashMap<>();
        Map<Integer, Integer> backlogOf = new HashMap<>();
        readListeners(Paths.get(procRoot, "net", "tcp"), inodePort, backlogOf);
        readListeners(Paths.get(procRoot, "net", "tcp6"), inodePort, backlogOf);
        if (inodePort.isEmpty()) {
            // 读不到 tcp 表（容器精简 /proc、路径写错）：保留上一次，别把整机端口清空
            return null;
        }

        Map<Integer, List<Integer>> map = new HashMap<>();
        int total = 0;
        int readable = 0;
        int denied = 0;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(Paths.get(procRoot))) {
            for (Path dir : dirs) {
                int pid = pidOf(dir);
                if (pid <= 0) {
                    continue;
                }
                total++;
                List<Integer> found = portsOf(dir.resolve("fd"), inodePort);
                if (found == null) {
                    denied++;
                    continue;
                }
                readable++;
                if (!found.isEmpty()) {
                    found.sort(Integer::compareTo);
                    map.put(pid, found);
                }
            }
        } catch (IOException e) {
            // 整个 /proc 都读不了，保留上一次结果
            return null;
        }
        if (denied > 0) {
            warnOnce("端口识别不完整：可读 " + readable + "/" + total + " 个进程（" + denied
                    + " 个无权限）。请用 root 运行采集器（或授予 CAP_SYS_PTRACE），"
                    + "否则其他账户进程的监听端口会缺失、无法按端口区分实例。");
        }
        double cov = total == 0 ? 1.0 : readable / (double) total;
        return new Scan(map, buildStats(map, backlogOf), cov);
    }

    /** 读 /proc/net/tcp{,6}：sl local_address rem_address st tx:rx ... inode(第 10 列)。 */
    private static void readListeners(Path file, Map<Long, Listen> out, Map<Integer, Integer> backlogOf) {
        List<String> lines = LinuxProbe.readLines(file.toString());
        for (int i = 1; i < lines.size(); i++) { // 第 0 行是表头
            String[] f = lines.get(i).trim().split("\\s+");
            if (f.length < 10 || !TCP_LISTEN.equalsIgnoreCase(f[3])) {
                continue;
            }
            int colon = f[1].lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            try {
                int port = Integer.parseInt(f[1].substring(colon + 1), 16);
                long inode = Long.parseLong(f[9]);
                if (port <= 0 || inode <= 0) {
                    continue;
                }
                int backlog = parseBacklog(f[4]);
                out.put(inode, new Listen(port, backlog));
                // 同一端口可能有多个 socket（SO_REUSEPORT / fork 继承 listen fd）：取最大积压
                Integer prev = backlogOf.get(port);
                if (prev == null || backlog > prev) {
                    backlogOf.put(port, backlog);
                }
            } catch (NumberFormatException ignored) {
                // 该行格式异常，跳过
            }
        }
    }

    /**
     * 解析 {@code tx_queue:rx_queue} 的后半段（十六进制）。
     *
     * <p>LISTEN 状态下 rx_queue 是「已完成三次握手、尚未被 accept」的连接数，
     * 也就是 backlog 队列的实时占用（对应 {@code ss -lnt} 的 Recv-Q）。
     */
    static int parseBacklog(String field) {
        if (field == null) {
            return 0;
        }
        int colon = field.lastIndexOf(':');
        if (colon < 0 || colon + 1 >= field.length()) {
            return 0;
        }
        try {
            long v = Long.parseLong(field.substring(colon + 1), 16);
            return (int) Math.min(Integer.MAX_VALUE, v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 返回 null 表示这个进程的 fd 目录没权限读（区别于「读到但没有端口」）。 */
    private static List<Integer> portsOf(Path fdDir, Map<Long, Listen> inodePort) {
        List<Integer> out = new ArrayList<>(2);
        try (DirectoryStream<Path> fds = Files.newDirectoryStream(fdDir)) {
            for (Path fd : fds) {
                String target;
                try {
                    target = Files.readSymbolicLink(fd).toString();
                } catch (IOException | RuntimeException e) {
                    continue; // fd 刚好被关闭
                }
                if (!target.startsWith("socket:[")) {
                    continue;
                }
                int end = target.indexOf(']');
                if (end < 0) {
                    continue;
                }
                long inode;
                try {
                    inode = Long.parseLong(target.substring(8, end));
                } catch (NumberFormatException e) {
                    continue;
                }
                Listen listen = inodePort.get(inode);
                if (listen != null && !out.contains(listen.port)) {
                    out.add(listen.port);
                }
            }
        } catch (AccessDeniedException e) {
            return null;
        } catch (IOException e) {
            return out; // 进程在扫描过程中退出，属正常现象
        }
        return out;
    }

    /** 端口 -> Stat：把 pid -> ports 反过来聚合，顺带算出共享关系。 */
    static Map<Integer, Stat> buildStats(Map<Integer, List<Integer>> pidPorts,
                                         Map<Integer, Integer> backlogOf) {
        Map<Integer, List<Integer>> portPids = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Integer>> e : pidPorts.entrySet()) {
            for (Integer p : e.getValue()) {
                List<Integer> pids = portPids.computeIfAbsent(p, k -> new ArrayList<>(2));
                if (!pids.contains(e.getKey())) {
                    pids.add(e.getKey());
                }
            }
        }
        Map<Integer, Stat> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Integer>> e : portPids.entrySet()) {
            List<Integer> pids = e.getValue();
            pids.sort(Integer::compareTo);
            int backlog = backlogOf.containsKey(e.getKey()) ? backlogOf.get(e.getKey()) : 0;
            out.put(e.getKey(), new Stat(e.getKey(), backlog, pids));
        }
        return out;
    }

    private static int pidOf(Path dir) {
        String name = dir.getFileName().toString();
        if (name.isEmpty() || !Character.isDigit(name.charAt(0))) {
            return -1;
        }
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void warnOnce(String message) {
        if (warned) {
            return;
        }
        warned = true;
        System.err.println("[pulse] " + message);
    }

    /** 便于诊断：把结果转成 JSON 友好的 Map。 */
    public Map<String, Object> asJson() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Integer>> e : ports.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }
}
