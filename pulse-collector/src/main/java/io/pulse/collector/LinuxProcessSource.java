package io.pulse.collector;

import io.pulse.core.M;

import java.io.IOException;
import java.lang.reflect.Field;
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
     * 内存阈值永远不触发。优先问 JVM，拿不到才用 /proc/self 反推。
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

    /**
     * 页大小（字节）。
     *
     * <p>旧实现用「stat 页数」和「VmRSS(kB)」两次读反推，要求两者严格整除。可两次读不是原子的，
     * RSS 只要变动一页，商就不是 2 的幂，被校验否掉后静默落到 4096 兜底——在 64K 页内核上
     * 内存整体少算 16 倍，且没有任何日志。现在先问 JVM（{@code Unsafe.pageSize()}），
     * 反推只作兜底，并允许 ±10% 误差后取最近的 2 的幂。
     */
    private static long pageSize() {
        Long exact = unsafePageSize();
        return exact != null ? exact : inferredPageSize();
    }

    /** JVM 自己知道页大小，不用猜。Java 8 起 {@code Unsafe.pageSize()} 一直可用。 */
    private static Long unsafePageSize() {
        try {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            Field field = unsafe.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            int size = (Integer) unsafe.getMethod("pageSize").invoke(field.get(null));
            if (isPageSize(size)) {
                return (long) size;
            }
        } catch (Throwable ignored) {
            // 没有 Unsafe 或方法被裁掉：退回反推
        }
        return null;
    }

    /** 反推兜底：两次读数不可能严格对齐，按 ±10% 容忍后取最近的 2 的幂。 */
    private static long inferredPageSize() {
        return pickPageSize(rssPagesOfSelf(), vmRssKbOfSelf());
    }

    /** 纯函数，便于离线验证：给定 rss 页数与 VmRSS(kB)，判断内核页大小。 */
    static long pickPageSize(long pages, long kb) {
        if (pages <= 0 || kb <= 0) {
            return 4096;
        }
        double guess = kb * 1024.0 / pages;
        for (long size : new long[]{4096, 16384, 65536}) {
            if (guess >= size * 0.9 && guess <= size * 1.1) {
                return size;
            }
        }
        return 4096;
    }

    private static boolean isPageSize(long size) {
        return size >= 4096 && size <= 65536 && (size & (size - 1)) == 0;
    }

    /** /proc/self/stat 里的 rss 页数（第 24 个字段，去掉 comm 后是 rest[21]）。 */
    private static long rssPagesOfSelf() {
        try {
            String stat = M.readString(Paths.get("/proc/self/stat"), StandardCharsets.UTF_8);
            int close = stat.lastIndexOf(')');
            if (close < 0) {
                return 0;
            }
            String[] rest = stat.substring(close + 2).trim().split("\\s+");
            return Long.parseLong(rest[21]);
        } catch (RuntimeException | IOException e) {
            return 0;
        }
    }

    private static long vmRssKbOfSelf() {
        for (String line : LinuxProbe.readLines("/proc/self/status")) {
            if (line.startsWith("VmRSS:")) {
                try {
                    return Long.parseLong(line.substring(6).trim().split("\\s+")[0]);
                } catch (RuntimeException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    /**
     * 启动自检：用「stat 页数 × 页大小」算自己的 RSS，和 /proc/self/status 的 VmRSS 对一下。
     *
     * <p>两条路径算的是同一个数，差得离谱就说明页大小口径错了，内存列会整体偏大/偏小。
     * 与其等用户去和 ps 比，不如启动时自己喊一声。
     */
    static String pageSizeReport() {
        String head = "page_size=" + PAGE_SIZE;
        long pages = rssPagesOfSelf();
        long kb = vmRssKbOfSelf();
        if (pages <= 0 || kb <= 0) {
            return head;
        }
        double mineKb = pages * (double) PAGE_SIZE / 1024.0;
        double ratio = mineKb / kb;
        if (ratio >= 0.67 && ratio <= 1.5) {
            return head;
        }
        return String.format("%s 自检异常：stat×页大小=%.1fMB，VmRSS=%.1fMB（%.1f 倍），"
                        + "内存列会偏%s，请把这条日志一起上报",
                head, mineKb / 1024.0, kb / 1024.0, ratio, ratio < 1 ? "小" : "大");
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
