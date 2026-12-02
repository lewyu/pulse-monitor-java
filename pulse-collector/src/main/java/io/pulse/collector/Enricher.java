package io.pulse.collector;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import io.pulse.core.M;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 在独立线程里补全 exe 路径、启动命令与账户名。
 *
 * <p>这两件事每个进程要开句柄 / 读文件，属于「慢操作」，放在采样主循环里会把
 * 单轮耗时从 5ms 拖到上百毫秒，所以做成异步：先返回空值，缓存补上后下一帧自然带上。
 *
 * <p>Windows 走 OpenProcess + QueryFullProcessImageNameW；Linux 走 procfs
 * （/proc/&lt;pid&gt;/exe 软链、cmdline、status），不需要额外权限。跨账户的 exe
 * 软链可能读不到，这时用 cmdline 的首参数兜底，至少不会显示成空。
 */
public final class Enricher extends Thread {

    /** 命令行太长会把 JSON 撑大、界面也放不下，截断即可。 */
    private static final int CMD_LIMIT = 400;

    /** Java 8 无 record，用简单不可变类等价替代。 */
    public static final class Info {
        static final Info EMPTY = new Info("", "", "");

        private final String exe;
        private final String username;
        private final String cmd;

        public Info(String exe, String username, String cmd) {
            this.exe = exe == null ? "" : exe;
            this.username = username == null ? "" : username;
            this.cmd = cmd == null ? "" : cmd;
        }

        public String exe() {
            return exe;
        }

        public String username() {
            return username;
        }

        public String cmd() {
            return cmd;
        }
    }

    /** uid -> 账户名，/etc/passwd 只读一次。 */
    private static volatile Map<Integer, String> accounts;

    private final Map<Integer, Info> cache = new ConcurrentHashMap<>();
    private final Set<Integer> pending = ConcurrentHashMap.newKeySet();
    private final LinkedBlockingQueue<Integer> queue = new LinkedBlockingQueue<>();
    private volatile boolean running = true;

    public Enricher() {
        super("pulse-enricher");
        setDaemon(true);
    }

    public void request(int pid) {
        if (cache.containsKey(pid) || !pending.add(pid)) {
            return;
        }
        queue.offer(pid);
    }

    public Info get(int pid) {
        return cache.get(pid);
    }

    /** 聚合器要的展示信息：没缓存时顺手登记补全，下一帧自然带上。 */
    public ServiceAggregator.Meta meta(int pid) {
        Info info = cache.get(pid);
        if (info == null) {
            request(pid);
            return ServiceAggregator.Meta.EMPTY;
        }
        return new ServiceAggregator.Meta(info.exe(), info.username(), info.cmd());
    }

    public void prune(Set<Integer> alive) {
        cache.keySet().removeIf(pid -> !alive.contains(pid));
    }

    public void shutdown() {
        running = false;
        interrupt();
    }

    @Override
    public void run() {
        while (running) {
            Integer first = null;
            try {
                first = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (first == null) {
                continue;
            }
            List<Integer> batch = new ArrayList<>(32);
            batch.add(first);
            queue.drainTo(batch, 31);
            for (Integer pid : batch) {
                pending.remove(pid);
                if (pid == null || cache.containsKey(pid)) {
                    continue;
                }
                cache.put(pid, resolve(pid));
            }
            try {
                Thread.sleep(40); // 给采样线程让出 CPU
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Info resolve(int pid) {
        return Win32.isWindows() ? resolveWindows(pid) : resolveLinux(pid);
    }

    private Info resolveWindows(int pid) {
        Pointer handle = Win32.Kernel32.I.OpenProcess(Win32.PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (handle == null) {
            return Info.EMPTY;
        }
        try {
            // 两件事分开 try：拿不到账户不该把 exe 也一起丢掉
            String exe = "";
            String user = "";
            try {
                exe = imagePath(handle);
            } catch (Throwable ignored) {
                exe = "";
            }
            try {
                user = username(handle);
            } catch (Throwable ignored) {
                user = "";
            }
            return new Info(exe, user, "");
        } finally {
            Win32.Kernel32.I.CloseHandle(handle);
        }
    }

    /** procfs 三件套：exe 软链、cmdline、status 里的 Uid。 */
    private Info resolveLinux(int pid) {
        Path proc = Paths.get("/proc", String.valueOf(pid));
        String exe = exePath(proc.resolve("exe"));
        String cmd = cmdline(proc.resolve("cmdline"));
        if (exe.isEmpty()) {
            // 跨账户读不到 exe 软链时，用命令行首参数兜底（cmdline 对所有账户可读）
            int space = cmd.indexOf(' ');
            String head = space < 0 ? cmd : cmd.substring(0, space);
            if (head.startsWith("/")) {
                exe = head;
            }
        }
        return new Info(exe, linuxUser(pid), cmd);
    }

    private static String exePath(Path link) {
        try {
            String target = Files.readSymbolicLink(link).toString();
            int deleted = target.indexOf(" (deleted)");
            if (deleted > 0) {
                target = target.substring(0, deleted);
            }
            return target;
        } catch (IOException | RuntimeException e) {
            return ""; // 进程已退出，或跨账户无权限
        }
    }

    /** /proc/&lt;pid&gt;/cmdline 是 NUL 分隔的参数列表。 */
    private static String cmdline(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] raw = M.bytes(in);
            if (raw.length == 0) {
                return "";
            }
            String text = new String(raw, StandardCharsets.UTF_8)
                    .replace('\0', ' ')
                    .trim()
                    .replaceAll("\\s+", " ");
            return text.length() > CMD_LIMIT ? text.substring(0, CMD_LIMIT) + "…" : text;
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String linuxUser(int pid) {
        for (String line : LinuxProbe.readLines("/proc/" + pid + "/status")) {
            if (!line.startsWith("Uid:")) {
                continue;
            }
            String[] f = line.substring(4).trim().split("\\s+");
            if (f.length == 0) {
                return "";
            }
            try {
                return account(Integer.parseInt(f[0]), pid);
            } catch (NumberFormatException e) {
                return "";
            }
        }
        return "";
    }

    private static String account(int uid, int pid) {
        String name = accounts().get(uid);
        if (name != null) {
            return name;
        }
        // /etc/passwd 里查不到（LDAP / NIS 账户）时退回 procfs 的文件属主
        try {
            return Files.getOwner(Paths.get("/proc", String.valueOf(pid))).getName();
        } catch (IOException | RuntimeException e) {
            return String.valueOf(uid);
        }
    }

    private static Map<Integer, String> accounts() {
        Map<Integer, String> map = accounts;
        if (map != null) {
            return map;
        }
        map = new HashMap<>();
        try {
            for (String line : Files.readAllLines(Paths.get("/etc/passwd"), StandardCharsets.UTF_8)) {
                String[] f = line.split(":");
                if (f.length < 3) {
                    continue;
                }
                try {
                    map.put(Integer.parseInt(f[2]), f[0]);
                } catch (NumberFormatException ignored) {
                    // 忽略异常行
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 读不到就留空表，账户名退回 uid 数字
        }
        accounts = map;
        return map;
    }

    private String imagePath(Pointer process) {
        int capacity = 32 * 1024;
        Memory buffer = new Memory((long) capacity * 2);
        IntByReference size = new IntByReference(capacity);
        if (!Win32.Kernel32.I.QueryFullProcessImageNameW(process, 0, buffer, size)) {
            return "";
        }
        return buffer.getWideString(0);
    }

    private String username(Pointer process) {
        PointerByReference tokenRef = new PointerByReference();
        if (!Win32.Advapi32.I.OpenProcessToken(process, Win32.TOKEN_QUERY, tokenRef)) {
            return "";
        }
        Pointer token = tokenRef.getValue();
        try {
            IntByReference needed = new IntByReference(0);
            Win32.Advapi32.I.GetTokenInformation(token, Win32.TOKEN_USER, null, 0, needed);
            int len = Math.max(64, needed.getValue());
            Memory info = new Memory(len);
            if (!Win32.Advapi32.I.GetTokenInformation(token, Win32.TOKEN_USER, info, len, needed)) {
                return "";
            }
            Pointer sid = info.getPointer(0);
            if (sid == null) {
                return "";
            }
            int capName = 256;
            int capDomain = 256;
            Memory name = new Memory((long) capName * 2);
            Memory domain = new Memory((long) capDomain * 2);
            IntByReference nameLen = new IntByReference(capName);
            IntByReference domainLen = new IntByReference(capDomain);
            IntByReference use = new IntByReference();
            if (!Win32.Advapi32.I.LookupAccountSidW(null, sid, name, nameLen, domain, domainLen, use)) {
                return "";
            }
            String user = name.getWideString(0);
            String dom = domain.getWideString(0);
            return dom.isEmpty() ? user : dom + "\\" + user;
        } finally {
            Win32.Kernel32.I.CloseHandle(token);
        }
    }
}
