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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 端口 -> 进程映射。
 *
 * <p>变化很慢，15 秒刷一次并放在独立线程，不占用采样主循环的时间。
 * Windows 走 GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)；
 * Linux 走 /proc/net/tcp{,6} 的 inode（只取 LISTEN）再用 /proc/&lt;pid&gt;/fd
 * 里的 socket:[inode] 反查 pid（拿不到时返回空，不影响其他指标）。
 *
 * <p>注意：非 root 账户只能读到自己进程的 fd 目录，跨账户的服务端口会缺失，
 * 这种情况会在 stderr 提示一次，正常部署请用 root 运行采集器。
 */
public final class PortScanner extends Thread {

    private static final int TCP_TABLE_OWNER_PID_LISTENER = 3;
    private static final int AF_INET = 2;
    private static final int AF_INET6 = 23;
    private static final int ERROR_INSUFFICIENT_BUFFER = 122;

    /** /proc/net/tcp 里 st=0A 即 TCP_LISTEN。 */
    private static final String TCP_LISTEN = "0A";

    private final boolean windows = Win32.isWindows();
    private volatile Map<Integer, List<Integer>> ports = new HashMap<>();
    private volatile boolean running = true;
    private volatile boolean warned;
    private final long intervalMs;

    public PortScanner(long intervalMs) {
        super("pulse-ports");
        setDaemon(true);
        this.intervalMs = Math.max(1000, intervalMs);
    }

    public Map<Integer, List<Integer>> snapshot() {
        return ports;
    }

    public void shutdown() {
        running = false;
        interrupt();
    }

    @Override
    public void run() {
        while (running) {
            try {
                ports = windows ? scanWindows() : scanLinux();
            } catch (Throwable t) {
                // 扫描失败保留上一次结果
            }
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Map<Integer, List<Integer>> scanWindows() {
        Map<Integer, List<Integer>> map = new HashMap<>();
        readTable(AF_INET, map);
        readTable(AF_INET6, map);
        List<Integer> values;
        for (Map.Entry<Integer, List<Integer>> e : map.entrySet()) {
            values = e.getValue();
            values.sort(Integer::compareTo);
            e.setValue(values);
        }
        return map;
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
     * 两步走：先建 inode -> 端口（只收 LISTEN），再遍历进程 fd 里的 socket:[inode]。
     * inode 是内核给每个 socket 的唯一编号，跨 tcp / tcp6 也不会撞。
     */
    private Map<Integer, List<Integer>> scanLinux() {
        Map<Long, Integer> inodePort = new HashMap<>();
        readListeners("/proc/net/tcp", inodePort);
        readListeners("/proc/net/tcp6", inodePort);

        Map<Integer, List<Integer>> map = new HashMap<>();
        if (inodePort.isEmpty()) {
            return map;
        }
        int denied = 0;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path dir : dirs) {
                int pid = pidOf(dir);
                if (pid <= 0) {
                    continue;
                }
                List<Integer> found = portsOf(dir.resolve("fd"), inodePort);
                if (found == null) {
                    denied++;
                    continue;
                }
                if (!found.isEmpty()) {
                    found.sort(Integer::compareTo);
                    map.put(pid, found);
                }
            }
        } catch (IOException e) {
            // 整个 /proc 都读不了，保留上一次结果
            return ports;
        }
        if (denied > 0) {
            warnOnce("有 " + denied + " 个进程的 /proc/<pid>/fd 不可读，端口识别不完整；"
                    + "请用 root 运行采集器（或与目标服务同账户），否则看不到其他账户进程的监听端口。");
        }
        return map;
    }

    /** 读 /proc/net/tcp{,6}：sl local_address rem_address st ... inode(第 10 列)。 */
    private static void readListeners(String file, Map<Long, Integer> out) {
        List<String> lines = LinuxProbe.readLines(file);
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
                if (port > 0 && inode > 0) {
                    out.put(inode, port);
                }
            } catch (NumberFormatException ignored) {
                // 该行格式异常，跳过
            }
        }
    }

    /** 返回 null 表示这个进程的 fd 目录没权限读（区别于「读到但没有端口」）。 */
    private static List<Integer> portsOf(Path fdDir, Map<Long, Integer> inodePort) {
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
                Integer port = inodePort.get(inode);
                if (port != null && !out.contains(port)) {
                    out.add(port);
                }
            }
        } catch (AccessDeniedException e) {
            return null;
        } catch (IOException e) {
            return out; // 进程在扫描过程中退出，属正常现象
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
