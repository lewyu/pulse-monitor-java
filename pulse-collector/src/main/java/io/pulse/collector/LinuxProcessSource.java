package io.pulse.collector;

import io.pulse.core.M;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Linux 进程枚举：扫 /proc，读 stat 拿 CPU 时间 / 线程数 / RSS。 */
public final class LinuxProcessSource implements ProcessSource {

    /** x86_64 / aarch64 的 USER_HZ 都是 100，可以把 jiffies 换算成秒。 */
    private static final double CLK_TCK = 100.0;
    /**
     * 页大小不能写死。aarch64 的 RHEL / CentOS / 麒麟默认 64K 页，按 4K 算会让 RSS 少算 16 倍，
     * 内存阈值永远不触发。这里用 /proc/self 的 rss 页数与 VmRSS 反推真实页大小。
     */
    private static final long PAGE_SIZE = pageSize();

    /** Java 8 无 record，用简单不可变类等价替代。 */
    private static final class Parsed {
        private final ProcRow row;
        private final long cpuTicks;
        private final long startTicks;

        Parsed(ProcRow row, long cpuTicks, long startTicks) {
            this.row = row;
            this.cpuTicks = cpuTicks;
            this.startTicks = startTicks;
        }

        ProcRow row() {
            return row;
        }

        long cpuTicks() {
            return cpuTicks;
        }

        long startTicks() {
            return startTicks;
        }
    }

    private final int cores;
    private final double bootSeconds = bootTime();
    private final Map<Integer, long[]> prev = new HashMap<>();
    private double lastTs;

    public LinuxProcessSource(int cores) {
        this.cores = Math.max(1, cores);
        sample();
    }

    @Override
    public String kind() {
        return "procfs";
    }

    @Override
    public List<ProcRow> sample() {
        double now = System.currentTimeMillis() / 1000.0;
        double dt = lastTs > 0 ? Math.max(0.05, now - lastTs) : 0;
        lastTs = now;

        List<ProcRow> rows = new ArrayList<>(512);
        Map<Integer, long[]> cur = new HashMap<>(1024);
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path dir : dirs) {
                String fileName = dir.getFileName().toString();
                if (fileName.isEmpty() || !Character.isDigit(fileName.charAt(0))) {
                    continue;
                }
                int pid;
                try {
                    pid = Integer.parseInt(fileName);
                } catch (NumberFormatException e) {
                    continue;
                }
                Parsed parsed = read(pid);
                if (parsed == null) {
                    continue;
                }
                ProcRow row = parsed.row();
                long[] old = prev.get(pid);
                if (old != null && dt > 0 && Math.abs(old[1] - parsed.startTicks()) < CLK_TCK * 2) {
                    double delta = (parsed.cpuTicks() - old[0]) / CLK_TCK;
                    row.cpu = Math.round(Math.max(0, Math.min(delta / dt * 100.0, cores * 100.0)) * 100) / 100.0;
                }
                cur.put(pid, new long[]{parsed.cpuTicks(), parsed.startTicks()});
                rows.add(row);
            }
        } catch (IOException e) {
            // /proc 不可读时返回空列表，由上层记录错误
        }
        prev.clear();
        prev.putAll(cur);
        return rows;
    }

    private Parsed read(int pid) {
        String text;
        try {
            text = M.readString(Paths.get("/proc", String.valueOf(pid), "stat"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
        int open = text.indexOf('(');
        int close = text.lastIndexOf(')');
        if (open < 0 || close < 0) {
            return null;
        }
        String name = text.substring(open + 1, close);
        String[] rest = text.substring(close + 2).trim().split("\\s+");
        try {
            // rest: state ppid pgrp session ... utime(11) stime(12) ... threads(17)
            //       ... starttime(19) vsize(20) rss(21)
            long utime = Long.parseLong(rest[11]);
            long stime = Long.parseLong(rest[12]);
            int threads = Integer.parseInt(rest[17]);
            long startTicks = Long.parseLong(rest[19]);
            long rssPages = Long.parseLong(rest[21]);

            ProcRow row = new ProcRow(pid);
            row.name = name;
            row.memBytes = Math.max(0, rssPages) * PAGE_SIZE;
            row.threads = threads;
            row.started = bootSeconds + startTicks / CLK_TCK;
            row.startTicks = startTicks;
            return new Parsed(row, utime + stime, startTicks);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** /proc/<pid>/stat 的 rss 是「页数」，用自身的 rss 页数与 VmRSS(kB) 反推页大小。 */
    private static long pageSize() {
        try {
            String stat = M.readString(Paths.get("/proc/self/stat"), StandardCharsets.UTF_8);
            int open = stat.indexOf('(');
            int close = stat.lastIndexOf(')');
            if (open < 0 || close < 0) {
                return 4096;
            }
            String[] rest = stat.substring(close + 2).trim().split("\\s+");
            long pages = Long.parseLong(rest[21]);
            long kb = 0;
            for (String line : LinuxProbe.readLines("/proc/self/status")) {
                if (line.startsWith("VmRSS:")) {
                    kb = Long.parseLong(line.substring(6).trim().split("\\s+")[0]);
                    break;
                }
            }
            if (pages > 0 && kb > 0) {
                long size = kb * 1024 / pages;
                // 只接受 4K~64K 的 2 的幂，避免脏数据把口径带偏
                if (size >= 4096 && size <= 65536 && (size & (size - 1)) == 0) {
                    return size;
                }
            }
        } catch (RuntimeException | IOException e) {
            // 读不到就按最常见的 4K 处理
        }
        return 4096;
    }

    private static double bootTime() {
        List<String> up = LinuxProbe.readLines("/proc/uptime");
        double uptime = 0;
        if (!up.isEmpty()) {
            try {
                uptime = Double.parseDouble(up.get(0).trim().split("\\s+")[0]);
            } catch (RuntimeException ignored) {
                uptime = 0;
            }
        }
        return System.currentTimeMillis() / 1000.0 - uptime;
    }
}
