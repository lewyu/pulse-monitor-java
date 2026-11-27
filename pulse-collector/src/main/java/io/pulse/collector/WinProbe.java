package io.pulse.collector;

import io.pulse.core.M;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Windows 系统指标。
 *
 * <p>CPU 用 GetSystemTimes 增量（kernel 时间包含 idle，所以要减掉）；
 * 内存用 GlobalMemoryStatusEx；网卡累计字节用 GetIfTable2（64 位计数器）。
 */
public final class WinProbe implements SystemProbe {

    private static final int SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION = 8;
    private static final int PROCESSOR_ENTRY_SIZE = 48;

    private final int cores;
    private long prevIdle = -1;
    private long prevKernel;
    private long prevUser;
    private long[] prevCoreIdle;
    private long[] prevCoreKernel;
    private long[] prevCoreUser;
    private long prevNetTs;
    private long prevNetIn;
    private long prevNetOut;
    private String netError = "";

    public WinProbe(int cores) {
        this.cores = Math.max(1, cores);
    }

    @Override
    public Map<String, Object> collect() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cpu", cpu());
        out.put("per_core", perCore());
        out.put("mem", memory());
        out.put("swap", swap());
        out.put("disk", disk());
        out.put("net", net());
        return out;
    }

    @Override
    public long uptimeSeconds() {
        try {
            return Win32.Kernel32.I.GetTickCount64() / 1000;
        } catch (Throwable t) {
            return 0;
        }
    }

    public String netError() {
        return netError;
    }

    // ------------------------------------------------------------------ CPU

    private double cpu() {
        LongByReference idle = new LongByReference();
        LongByReference kernel = new LongByReference();
        LongByReference user = new LongByReference();
        if (!Win32.Kernel32.I.GetSystemTimes(idle, kernel, user)) {
            return 0;
        }
        long i = idle.getValue();
        long k = kernel.getValue(); // 含 idle
        long u = user.getValue();
        if (prevIdle < 0) {
            prevIdle = i;
            prevKernel = k;
            prevUser = u;
            return 0;
        }
        long di = i - prevIdle;
        long dk = k - prevKernel;
        long du = u - prevUser;
        prevIdle = i;
        prevKernel = k;
        prevUser = u;
        long total = dk + du;
        if (total <= 0) {
            return 0;
        }
        double busy = (dk - di) + du;
        return round(Math.max(0, Math.min(100, busy / total * 100)), 2);
    }

    private List<Object> perCore() {
        int bytes = cores * PROCESSOR_ENTRY_SIZE;
        Memory buf = new Memory(bytes);
        IntByReference ret = new IntByReference();
        int status = Win32.NtDll.I.NtQuerySystemInformation(
                SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION, buf, bytes, ret);
        if (status != 0) {
            return Collections.emptyList();
        }
        int n = ret.getValue() / PROCESSOR_ENTRY_SIZE;
        if (n <= 0) {
            n = cores;
        }
        long[] idle = new long[n];
        long[] kernel = new long[n];
        long[] user = new long[n];
        for (int idx = 0; idx < n; idx++) {
            long off = (long) idx * PROCESSOR_ENTRY_SIZE;
            idle[idx] = buf.getLong(off);
            kernel[idx] = buf.getLong(off + 8);
            user[idx] = buf.getLong(off + 16);
        }
        if (prevCoreIdle == null || prevCoreIdle.length != n) {
            prevCoreIdle = idle;
            prevCoreKernel = kernel;
            prevCoreUser = user;
            List<Object> zeros = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                zeros.add(0.0);
            }
            return zeros;
        }
        List<Object> out = new ArrayList<>(n);
        for (int idx = 0; idx < n; idx++) {
            long di = idle[idx] - prevCoreIdle[idx];
            long dk = kernel[idx] - prevCoreKernel[idx];
            long du = user[idx] - prevCoreUser[idx];
            long total = dk + du;
            double pct = total <= 0 ? 0 : Math.max(0, Math.min(100, ((dk - di) + du) * 100.0 / total));
            out.add(round(pct, 1));
        }
        prevCoreIdle = idle;
        prevCoreKernel = kernel;
        prevCoreUser = user;
        return out;
    }

    // ------------------------------------------------------------------ 内存

    private Map<String, Object> memory() {
        Win32.MemoryStatusEx status = new Win32.MemoryStatusEx();
        if (!Win32.Kernel32.I.GlobalMemoryStatusEx(status)) {
            return M.of("total", 0, "used", 0, "available", 0, "percent", 0);
        }
        long total = status.ullTotalPhys;
        long avail = status.ullAvailPhys;
        long used = Math.max(0, total - avail);
        double pct = total > 0 ? used * 100.0 / total : 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("used", used);
        out.put("available", avail);
        out.put("percent", round(pct, 1));
        return out;
    }

    private Map<String, Object> swap() {
        Win32.MemoryStatusEx status = new Win32.MemoryStatusEx();
        if (!Win32.Kernel32.I.GlobalMemoryStatusEx(status)) {
            return M.of("total", 0, "used", 0, "percent", 0);
        }
        long total = Math.max(0, status.ullTotalPageFile - status.ullTotalPhys);
        long avail = Math.max(0, status.ullAvailPageFile - status.ullAvailPhys);
        long used = Math.max(0, total - avail);
        double pct = total > 0 ? used * 100.0 / total : 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("used", used);
        out.put("percent", round(pct, 1));
        return out;
    }

    // ------------------------------------------------------------------ 磁盘

    private Map<String, Object> disk() {
        String root = diskRoot();
        File f = new File(root);
        long total = f.getTotalSpace();
        long free = f.getUsableSpace();
        long used = Math.max(0, total - free);
        double pct = total > 0 ? used * 100.0 / total : 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mount", root);
        out.put("total", total);
        out.put("used", used);
        out.put("free", free);
        out.put("percent", round(pct, 1));
        return out;
    }

    private String diskRoot() {
        String drive = System.getenv("SystemDrive");
        if (!M.blank(drive)) {
            return drive + "\\";
        }
        File[] roots = File.listRoots();
        return roots != null && roots.length > 0 ? roots[0].getAbsolutePath() : "/";
    }

    // ------------------------------------------------------------------ 网络

    private Map<String, Object> net() {
        PointerByReference ref = new PointerByReference();
        long totalIn = 0;
        long totalOut = 0;
        try {
            int rc = Win32.IpHlpApi.I.GetIfTable2(ref);
            if (rc == 0 && ref.getValue() != null) {
                Pointer table = ref.getValue();
                int count = table.getInt(0);
                for (int i = 0; i < count; i++) {
                    long row = Win32.IF_TABLE_HEADER + (long) i * Win32.IF_ROW_SIZE;
                    int flags = table.getByte(row + Win32.IF_FLAGS) & 0xFF;
                    if ((flags & Win32.IF_FLAG_FILTER) != 0) {
                        continue; // 过滤层副本，计数器与真实网卡完全相同
                    }
                    totalIn += table.getLong(row + Win32.IF_IN_OCTETS);
                    totalOut += table.getLong(row + Win32.IF_OUT_OCTETS);
                }
            } else {
                netError = "GetIfTable2 rc=" + rc;
            }
        } catch (Throwable t) {
            netError = t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (ref.getValue() != null) {
                try {
                    Win32.IpHlpApi.I.FreeMibTable(ref.getValue());
                } catch (Throwable ignored) {
                    // 释放失败不影响采样
                }
            }
        }

        long now = System.currentTimeMillis();
        double inRate = 0;
        double outRate = 0;
        if (prevNetTs > 0) {
            double dt = Math.max(0.2, (now - prevNetTs) / 1000.0);
            inRate = Math.max(0, (totalIn - prevNetIn) / dt);
            outRate = Math.max(0, (totalOut - prevNetOut) / dt);
        }
        prevNetTs = now;
        prevNetIn = totalIn;
        prevNetOut = totalOut;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent_rate", Math.round(outRate));
        out.put("recv_rate", Math.round(inRate));
        out.put("sent_total", totalOut);
        out.put("recv_total", totalIn);
        return out;
    }

    static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
}
