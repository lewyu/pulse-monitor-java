package io.pulse.collector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Linux 系统指标：全部读 /proc，无外部依赖（容器里也能跑）。 */
public final class LinuxProbe implements SystemProbe {

    private final int cores;
    private long[] prevCpu;
    private long[][] prevPerCore;
    private long prevNetTs;
    private long prevNetIn;
    private long prevNetOut;

    public LinuxProbe(int cores) {
        this.cores = Math.max(1, cores);
    }

    @Override
    public Map<String, Object> collect() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> stat = readLines("/proc/stat");
        long[] totalCpu = parseCpu(stat.isEmpty() ? "" : stat.get(0));
        List<Object> perCore = new ArrayList<>();
        long[][] curPerCore = new long[cores][];
        int idx = 0;
        for (int i = 1; i < stat.size() && idx < cores; i++) {
            String line = stat.get(i);
            if (!line.startsWith("cpu")) {
                break;
            }
            long[] v = parseCpu(line);
            curPerCore[idx] = v;
            double pct = pct(prevPerCore != null && prevPerCore[idx] != null ? prevPerCore[idx] : null, v);
            perCore.add(round(pct, 1));
            idx++;
        }
        double cpu = pct(prevCpu, totalCpu);
        prevCpu = totalCpu;
        prevPerCore = curPerCore;

        out.put("cpu", round(cpu, 2));
        out.put("per_core", perCore);
        out.put("mem", mem());
        out.put("swap", swap());
        out.put("disk", disk());
        out.put("net", net());
        return out;
    }

    @Override
    public long uptimeSeconds() {
        List<String> up = readLines("/proc/uptime");
        if (up.isEmpty()) {
            return 0;
        }
        try {
            return (long) Double.parseDouble(up.get(0).trim().split("\\s+")[0]);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** jiffies: user nice system idle iowait irq softirq steal */
    private static long[] parseCpu(String line) {
        long[] v = new long[8];
        String[] parts = line.trim().split("\\s+");
        for (int i = 0; i < 8 && i + 1 < parts.length; i++) {
            try {
                v[i] = Long.parseLong(parts[i + 1]);
            } catch (NumberFormatException e) {
                v[i] = 0;
            }
        }
        return v;
    }

    private static double pct(long[] prev, long[] cur) {
        if (prev == null) {
            return 0;
        }
        long total = 0;
        long idle = 0;
        for (int i = 0; i < 8; i++) {
            total += cur[i] - prev[i];
            if (i == 3 || i == 4) {
                idle += cur[i] - prev[i];
            }
        }
        if (total <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(100, (total - idle) * 100.0 / total));
    }

    private Map<String, Object> mem() {
        Map<String, Long> info = meminfo();
        long total = info.getOrDefault("MemTotal", 0L) * 1024;
        long avail = info.getOrDefault("MemAvailable", info.getOrDefault("MemFree", 0L)) * 1024;
        long used = Math.max(0, total - avail);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("used", used);
        out.put("available", avail);
        out.put("percent", total > 0 ? round(used * 100.0 / total, 1) : 0);
        return out;
    }

    private Map<String, Object> swap() {
        Map<String, Long> info = meminfo();
        long total = info.getOrDefault("SwapTotal", 0L) * 1024;
        long free = info.getOrDefault("SwapFree", 0L) * 1024;
        long used = Math.max(0, total - free);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("used", used);
        out.put("percent", total > 0 ? round(used * 100.0 / total, 1) : 0);
        return out;
    }

    private Map<String, Object> disk() {
        File root = new File("/");
        long total = root.getTotalSpace();
        long free = root.getUsableSpace();
        long used = Math.max(0, total - free);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mount", "/");
        out.put("total", total);
        out.put("used", used);
        out.put("free", free);
        out.put("percent", total > 0 ? round(used * 100.0 / total, 1) : 0);
        return out;
    }

    private Map<String, Object> net() {
        long in = 0;
        long out = 0;
        for (String line : readLines("/proc/net/dev")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String[] f = line.substring(colon + 1).trim().split("\\s+");
            if (f.length < 9) {
                continue;
            }
            try {
                in += Long.parseLong(f[0]);
                out += Long.parseLong(f[8]);
            } catch (NumberFormatException ignored) {
                // 个别驱动会给出非数字列，跳过
            }
        }
        long now = System.currentTimeMillis();
        double inRate = 0;
        double outRate = 0;
        if (prevNetTs > 0) {
            double dt = Math.max(0.2, (now - prevNetTs) / 1000.0);
            inRate = Math.max(0, (in - prevNetIn) / dt);
            outRate = Math.max(0, (out - prevNetOut) / dt);
        }
        prevNetTs = now;
        prevNetIn = in;
        prevNetOut = out;
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("sent_rate", Math.round(outRate));
        res.put("recv_rate", Math.round(inRate));
        res.put("sent_total", out);
        res.put("recv_total", in);
        return res;
    }

    private static Map<String, Long> meminfo() {
        Map<String, Long> out = new HashMap<>();
        for (String line : readLines("/proc/meminfo")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String[] f = line.substring(colon + 1).trim().split("\\s+");
            try {
                out.put(key, Long.parseLong(f[0]));
            } catch (RuntimeException ignored) {
                // 忽略异常行
            }
        }
        return out;
    }

    static List<String> readLines(String path) {
        Path p = Paths.get(path);
        if (!Files.isReadable(p)) {
            return Collections.emptyList();
        }
        try {
            return Files.readAllLines(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
}
