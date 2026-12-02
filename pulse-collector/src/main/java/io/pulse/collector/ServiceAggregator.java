package io.pulse.collector;

import io.pulse.core.M;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把「进程行」聚合成「服务行」。
 *
 * <p>分组键是 {@link ProcIdentity.Id#key}，不是进程名：20 个 {@code java -jar} 起的不同
 * 业务是 20 个服务，同一个 jar 起的 20 个实例仍是 1 个服务（count=20）。
 * 展示名（{@code name}）只是给人看的，重名时补父目录消歧，不参与分组。
 *
 * <p>指标口径：{@code cpu} / {@code mem_mb} 是求和（服务总占用），{@code *_max} 是单实例峰值，
 * {@code *_avg} 是均值。阈值判定用哪一个由 Web 层的 {@code cpu_mode} / {@code mem_mode} 决定，
 * 采集层只负责把三个值都给出去。
 */
public final class ServiceAggregator {

    /** 账户 / exe / 启动命令这类展示信息，由 Enricher 异步补全。 */
    public static final class Meta {
        static final Meta EMPTY = new Meta("", "", "");

        public final String exe;
        public final String username;
        public final String cmd;

        public Meta(String exe, String username, String cmd) {
            this.exe = exe == null ? "" : exe;
            this.username = username == null ? "" : username;
            this.cmd = cmd == null ? "" : cmd;
        }
    }

    public interface MetaSource {
        Meta meta(int pid);
    }

    public interface IdentitySource {
        ProcIdentity.Id of(int pid, long startTicks, String comm, boolean ambiguous);
    }

    public static final class Result {
        public final List<Map<String, Object>> services;
        public final Map<String, List<Map<String, Object>>> details;
        public final Set<Integer> alive;
        public final int threadTotal;

        Result(List<Map<String, Object>> services, Map<String, List<Map<String, Object>>> details,
               Set<Integer> alive, int threadTotal) {
            this.services = services;
            this.details = details;
            this.alive = alive;
            this.threadTotal = threadTotal;
        }
    }

    private static final Set<String> SYSTEM_USERS = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "nt authority\\system", "nt authority\\local service", "nt authority\\network service",
            "system", "localsystem", "root", "daemon", "window manager")));

    /** Linux 没有「会话 0」这种标记，只能按可执行文件位置 + 少量守护进程名判断。 */
    private static final Set<String> LINUX_SYSTEM_NAMES = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "systemd", "systemd-journald", "systemd-udevd", "systemd-logind", "systemd-resolved",
            "systemd-timesyncd", "systemd-userdbd", "kthreadd", "dbus-daemon", "polkitd",
            "cron", "crond", "rsyslogd", "auditd", "irqbalance", "agetty")));

    private final boolean windows;

    public ServiceAggregator() {
        this(Win32.isWindows());
    }

    /** 测试用：可以强制按 Linux 语义判断系统进程。 */
    ServiceAggregator(boolean windows) {
        this.windows = windows;
    }

    public Result aggregate(List<ProcRow> rows, Map<Integer, List<Integer>> ports,
                            MetaSource metaSource, IdentitySource identities,
                            Set<String> excluded, long memTotal, double now) {
        // 同名进程数：只有不止一个同名进程（或 comm 是通用运行时）才值得深挖身份
        Map<String, Integer> sameName = new HashMap<>();
        for (ProcRow row : rows) {
            if (!skip(row, excluded)) {
                sameName.put(row.name, sameName.containsKey(row.name) ? sameName.get(row.name) + 1 : 1);
            }
        }

        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> details = new HashMap<>();
        Map<String, ProcIdentity.Id> ids = new HashMap<>();
        Set<Integer> alive = new HashSet<>();
        int threadTotal = 0;

        for (ProcRow row : rows) {
            if (skip(row, excluded)) {
                continue;
            }
            alive.add(row.pid);
            threadTotal += row.threads;

            Integer count = sameName.get(row.name);
            boolean ambiguous = count != null && count > 1;
            ProcIdentity.Id id = identities.of(row.pid, row.startTicks, row.name, ambiguous);
            Meta meta = metaSource.meta(row.pid);
            List<Integer> myPorts = ports.getOrDefault(row.pid, Collections.<Integer>emptyList());
            boolean listening = !myPorts.isEmpty();
            boolean sys = isSystem(row, meta.username, meta.exe, listening);

            double memMb = M.round(row.memBytes / 1048576.0, 1);
            Map<String, Object> detail = M.of(
                    "pid", row.pid, "cpu", row.cpu, "mem_mb", memMb,
                    "threads", row.threads, "session", row.session,
                    "started", row.started, "status", row.status,
                    "exe", meta.exe, "cmd", meta.cmd,
                    "ports", myPorts, "key", id.key);
            details.computeIfAbsent(id.key, k -> new ArrayList<>()).add(detail);

            Map<String, Object> g = groups.get(id.key);
            if (g == null) {
                g = M.of(
                        "key", id.key, "name", id.label, "kind", id.kind,
                        "unit", id.unit, "artifact", id.artifact,
                        "count", 0, "cpu", 0.0, "mem_mb", 0.0, "threads", 0,
                        "cpu_max", 0.0, "mem_max", 0.0,
                        "pids", new ArrayList<Integer>(), "ports", new ArrayList<Integer>(),
                        "username", meta.username, "exe", meta.exe, "cmd", meta.cmd,
                        "system", sys, "oldest_start", row.started > 0 ? row.started : now);
                groups.put(id.key, g);
                ids.put(id.key, id);
            }
            g.put("count", M.i(g.get("count"), 0) + 1);
            g.put("cpu", M.d(g.get("cpu"), 0) + row.cpu);
            g.put("mem_mb", M.d(g.get("mem_mb"), 0) + memMb);
            // 单实例峰值：多实例服务的阈值判定默认吃这个值，否则 20 个 10% 会凑成 200% 误报
            g.put("cpu_max", Math.max(M.d(g.get("cpu_max"), 0), row.cpu));
            g.put("mem_max", Math.max(M.d(g.get("mem_max"), 0), memMb));
            g.put("threads", M.i(g.get("threads"), 0) + row.threads);

            @SuppressWarnings("unchecked")
            List<Integer> pids = (List<Integer>) g.get("pids");
            pids.add(row.pid);
            @SuppressWarnings("unchecked")
            List<Integer> gPorts = (List<Integer>) g.get("ports");
            for (Integer p : myPorts) {
                if (!gPorts.contains(p)) {
                    gPorts.add(p);
                }
            }
            double oldest = M.d(g.get("oldest_start"), 0);
            if (row.started > 0 && (oldest <= 0 || row.started < oldest)) {
                g.put("oldest_start", row.started);
            }
            g.put("system", M.b(g.get("system"), false) && sys);
            fillFirst(g, "username", meta.username);
            fillFirst(g, "exe", meta.exe);
            fillFirst(g, "cmd", meta.cmd);
        }

        List<Map<String, Object>> services = new ArrayList<>(groups.values());
        disambiguate(services, ids);
        for (Map<String, Object> s : services) {
            int count = Math.max(1, M.i(s.get("count"), 1));
            double cpuSum = M.d(s.get("cpu"), 0);
            double memSum = M.d(s.get("mem_mb"), 0);
            // sum 是「这个服务一共吃了多少」，max 是「单个实例最狠的那个」，avg 用于看基线
            s.put("cpu", M.round(cpuSum, 2));
            s.put("cpu_max", M.round(M.d(s.get("cpu_max"), 0), 2));
            s.put("cpu_avg", M.round(cpuSum / count, 2));
            s.put("mem_mb", M.round(memSum, 1));
            s.put("mem_max", M.round(M.d(s.get("mem_max"), 0), 1));
            s.put("mem_avg", M.round(memSum / count, 1));
            s.put("mem_percent", memTotal > 0
                    ? M.round(memSum * 1048576.0 / memTotal * 100, 2) : 0);
            s.put("mem_percent_max", memTotal > 0
                    ? M.round(M.d(s.get("mem_max"), 0) * 1048576.0 / memTotal * 100, 2) : 0);
            @SuppressWarnings("unchecked")
            List<Integer> pids = (List<Integer>) s.get("pids");
            pids.sort(Integer::compareTo);
            @SuppressWarnings("unchecked")
            List<Integer> svcPorts = (List<Integer>) s.get("ports");
            svcPorts.sort(Integer::compareTo);
        }
        services.sort(Comparator
                .comparingDouble((Map<String, Object> s) -> M.d(s.get("mem_mb"), 0)).reversed()
                .thenComparing(Comparator.comparingDouble((Map<String, Object> s) -> M.d(s.get("cpu"), 0)).reversed()));

        for (List<Map<String, Object>> list : details.values()) {
            list.sort(Comparator.comparingDouble((Map<String, Object> p) -> M.d(p.get("mem_mb"), 0)).reversed());
        }
        return new Result(services, details, alive, threadTotal);
    }

    private static boolean skip(ProcRow row, Set<String> excluded) {
        if (row.pid == 0 || row.pid == 4 || excluded.contains(row.name)) {
            return true;
        }
        return row.memBytes <= 0 && row.threads == 0;
    }

    private static void fillFirst(Map<String, Object> g, String field, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        String cur = M.s(g.get(field), "");
        if (cur.isEmpty()) {
            g.put(field, value);
        } else if (!cur.equals(value) && ("username".equals(field))) {
            g.put(field, "多个账户");
        }
    }

    /**
     * 展示名消歧：20 个业务都叫 {@code app.jar} 时，用父目录区分成
     * {@code pay/app.jar} / {@code risk/app.jar}；父目录也相同时才退化成加序号。
     */
    private static void disambiguate(List<Map<String, Object>> services, Map<String, ProcIdentity.Id> ids) {
        Map<String, Integer> labelCount = new HashMap<>();
        for (Map<String, Object> s : services) {
            String label = M.s(s.get("name"), "");
            labelCount.put(label, labelCount.containsKey(label) ? labelCount.get(label) + 1 : 1);
        }
        Set<String> used = new HashSet<>();
        for (Map<String, Object> s : services) {
            String label = M.s(s.get("name"), "");
            if (labelCount.getOrDefault(label, 0) > 1) {
                ProcIdentity.Id id = ids.get(M.s(s.get("key"), ""));
                String artifact = id == null ? "" : id.artifact;
                int slash = artifact.lastIndexOf('/');
                int prev = slash <= 0 ? -1 : artifact.lastIndexOf('/', slash - 1);
                if (prev >= 0 && prev + 1 < slash) {
                    label = artifact.substring(prev + 1, slash) + "/" + label;
                }
            }
            String unique = label;
            int n = 2;
            while (!used.add(unique)) {
                unique = label + "#" + n++;
            }
            s.put("name", unique);
            s.put("label", unique);
        }
    }

    /**
     * 「系统服务」判定：界面默认会把这类进程藏起来，所以宁可漏判也别误判——
     * 把业务进程藏掉，比多显示两个守护进程糟糕得多。
     */
    private boolean isSystem(ProcRow row, String username, String exe, boolean listening) {
        if (!windows) {
            return isLinuxSystem(row.name, exe, listening);
        }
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
        return exe.toLowerCase().startsWith("c:\\windows");
    }

    /**
     * Linux：没有会话号可用，按可执行文件所在目录判断。监听端口的一律算业务进程，
     * 避免 nginx / sshd 这类「装在 /usr/sbin 又确实是服务」的进程被藏起来。
     */
    private static boolean isLinuxSystem(String name, String exe, boolean listening) {
        if (listening) {
            return false;
        }
        String path = exe == null ? "" : exe.toLowerCase();
        if (!path.isEmpty()) {
            return path.startsWith("/usr/sbin/") || path.startsWith("/sbin/")
                    || path.startsWith("/usr/lib/systemd/") || path.startsWith("/lib/systemd/");
        }
        return LINUX_SYSTEM_NAMES.contains(name);
    }
}
