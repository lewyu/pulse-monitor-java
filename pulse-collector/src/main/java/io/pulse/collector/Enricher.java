package io.pulse.collector;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 在独立线程里补全 exe 路径与账户名。
 *
 * <p>这两件事每个进程要开句柄、查 token，属于「慢操作」，放在采样主循环里会把
 * 单轮耗时从 5ms 拖到上百毫秒，所以做成异步：先返回空值，缓存补上后下一帧自然带上。
 */
public final class Enricher extends Thread {

    /** Java 8 无 record，用不可变类等价替代。 */
    public static final class Info {
        static final Info EMPTY = new Info("", "");

        private final String exe;
        private final String username;

        public Info(String exe, String username) {
            this.exe = exe == null ? "" : exe;
            this.username = username == null ? "" : username;
        }

        public String exe() {
            return exe;
        }

        public String username() {
            return username;
        }
    }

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
        if (!Win32.isWindows()) {
            return Info.EMPTY;
        }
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
            return new Info(exe, user);
        } finally {
            Win32.Kernel32.I.CloseHandle(handle);
        }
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
