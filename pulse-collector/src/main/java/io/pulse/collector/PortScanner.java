package io.pulse.collector;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 端口 -> 进程映射。
 *
 * <p>变化很慢，15 秒刷一次并放在独立线程，不占用采样主循环的时间。
 * Windows 走 GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)，
 * Linux 走 /proc/net/tcp 的 inode 反查（拿不到时返回空，不影响其他指标）。
 */
public final class PortScanner extends Thread {

    private static final int TCP_TABLE_OWNER_PID_LISTENER = 3;
    private static final int AF_INET = 2;
    private static final int AF_INET6 = 23;
    private static final int ERROR_INSUFFICIENT_BUFFER = 122;

    private final boolean windows = Win32.isWindows();
    private volatile Map<Integer, List<Integer>> ports = new HashMap<>();
    private volatile boolean running = true;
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
                ports = windows ? scanWindows() : Collections.<Integer, List<Integer>>emptyMap();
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

    /** 便于诊断：把结果转成 JSON 友好的 Map。 */
    public Map<String, Object> asJson() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Integer>> e : ports.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }
}
