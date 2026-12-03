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

    /** 每个服务最多下发多少条实例明细：超出的按 CPU 降序截断，避免 SSE 帧膨胀。 */
    static final int INSTANCE_CAP = 20;

    /**
     * 进程 -> 已经定下的实例身份端口（粘性）。
     *
     * <p>为什么需要：一个进程可能同时监听 8005(shutdown) 和 8080(业务)，每帧都按「取最小」
     * 重新算的话，管理口开一下关一下，身份就在两个端口之间来回跳，历史曲线断成锯齿。
     * 一旦定下就沿用，直到那个端口真的不再监听。
     *
     * <p>key 带启动时刻（{@code pid@startTicks}），防止 pid 被系统复用后认错进程。
     * 只在采集线程里访问，和其他状态一样不做同步。
     */
    private final Map<String, Integer> pidChoice = new HashMap<>();

    /** 本帧出现过的 pidKey：帧末用它清理 pidChoice，长跑不会越攒越多。 */
    private final Set<String> seenPidKey = new HashSet<>();

    /**
     * 一个实例（= 一个主端口，可能由多个 pid 共享，如 SO_REUSEPORT / fork）。
     *
     * <p>cpu / mem / threads 按 sum 累加：端口是「服务能力」的单位，3 个 worker 一起承担
     * 一个端口的负载，按峰值看会低估这个端口的实际开销。
     */
    private static final class Inst {
        final String id;
        final int port;
        final List<Integer> pids = new ArrayList<>(2);
        final List<Integer> ports = new ArrayList<>(2);
        double cpu;
        double mem;
        int threads;
        int backlog;
        boolean shared;

        Inst(String id, int port) {
            this.id = id;
            this.port = port;
        }

        void add(ProcRow row, List<Integer> myPorts, double memMb, PortScanner.Stat stat) {
            cpu += row.cpu;
            mem += memMb;
            threads += row.threads;
            if (!pids.contains(row.pid)) {
                pids.add(row.pid);
            }
            for (Integer p : myPorts) {
                if (!ports.contains(p)) {
                    ports.add(p);
                }
            }
            if (stat != null) {
                shared = shared || stat.shared();
                if (stat.backlog() > backlog) {
                    backlog = stat.backlog();
                }
            }
        }

        Map<String, Object> toMap() {
            pids.sort(Integer::compareTo);
            ports.sort(Integer::compareTo);
            return M.of("id", id, "port", port, "ports", ports, "shared", shared,
                    "pids", pids, "cpu", M.round(cpu, 2), "mem_mb", M.round(mem, 1),
                    "threads", threads, "backlog", backlog);
        }
    }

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

    /** 兼容旧调用方（测试用例 / 只关心 pid 维度的场景）：不带端口积压。 */
    public Result aggregate(List<ProcRow> rows, Map<Integer, List<Integer>> ports,
                            MetaSource metaSource, IdentitySource identities,
                            Set<String> excluded, long memTotal, double now) {
        return aggregate(rows, ports, Collections.<Integer, PortScanner.Stat>emptyMap(),
                metaSource, identities, excluded, memTotal, now);
    }

    public Result aggregate(List<ProcRow> rows, Map<Integer, List<Integer>> ports,
                            Map<Integer, PortScanner.Stat> portStats,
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
        // 服务 key -> (instId -> 累加器)：端口身份在这里成型，最后统一转成 instances 数组
        Map<String, Map<String, Inst>> instBySvc = new HashMap<>();
        // 服务 key -> {峰值 cpu, 峰值 mem}：用于把 cpu_max / mem_max 归到具体实例
        Map<String, double[]> peakSeen = new HashMap<>();
        Map<String, ProcIdentity.Id> ids = new HashMap<>();
        Set<Integer> alive = new HashSet<>();
        int threadTotal = 0;
        List<String> identityNotes = new ArrayList<>(2);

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
            // 端口身份：有监听端口 → port:<主端口>；无端口 → 空串，不生成实例
            Integer primary = pickPrimary(pidKey(row), myPorts, identityNotes);
            String instId = primary == null ? "" : "port:" + primary;
            PortScanner.Stat portStat = primary == null ? null : portStats.get(primary);
            int backlog = portStat == null ? 0 : portStat.backlog();

            double memMb = M.round(row.memBytes / 1048576.0, 1);
            Map<String, Object> detail = M.of(
                    "pid", row.pid, "cpu", row.cpu, "mem_mb", memMb,
                    "threads", row.threads, "session", row.session,
                    "started", row.started, "status", row.status,
                    "exe", meta.exe, "cmd", meta.cmd,
                    "ports", myPorts, "key", id.key,
                    "inst_id", instId, "backlog", backlog);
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
                        "system", sys, "oldest_start", row.started > 0 ? row.started : now,
                        "cpu_max_id", "", "mem_max_id", "");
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
            // 只有监听端口的进程才进实例表。无端口进程（登录会话、cron、纯 worker）
            // 没有稳定身份，硬塞进去只会得到每帧都在变的假实例。
            if (primary != null) {
                Map<String, Inst> im = instBySvc.get(id.key);
                if (im == null) {
                    im = new LinkedHashMap<>();
                    instBySvc.put(id.key, im);
                }
                Inst inst = im.get(instId);
                if (inst == null) {
                    inst = new Inst(instId, primary);
                    im.put(instId, inst);
                }
                inst.add(row, myPorts, memMb, portStat);
                double[] peak = peakSeen.get(id.key);
                if (peak == null) {
                    peak = new double[]{-1, -1};
                    peakSeen.put(id.key, peak);
                }
                if (row.cpu > peak[0]) {
                    peak[0] = row.cpu;
                    g.put("cpu_max_id", instId);
                }
                if (memMb > peak[1]) {
                    peak[1] = memMb;
                    g.put("mem_max_id", instId);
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

        // 身份只在「粘住的端口真的不再监听」时才会变，留一条线索便于事后排查。
        // 一帧最多打 5 条：滚动发布时几十个进程同时换 pid，全打出来会把日志刷没
        if (!identityNotes.isEmpty()) {
            int shown = Math.min(5, identityNotes.size());
            for (int i = 0; i < shown; i++) {
                System.err.println("[pulse] " + identityNotes.get(i));
            }
            if (identityNotes.size() > shown) {
                System.err.println("[pulse] 另有 " + (identityNotes.size() - shown)
                        + " 个进程的实例身份发生变化（已省略）");
            }
        }
        // 退出的进程不再需要粘性记录
        pidChoice.keySet().retainAll(seenPidKey);
        seenPidKey.clear();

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

            // 端口明细：backlog 与归属 pid。告警判定与前端悬浮都读这份，
            // 不另外从 pid 维度反推（共享端口时反推会算重）
            List<Map<String, Object>> portStatsOut = new ArrayList<>(svcPorts.size());
            for (Integer p : svcPorts) {
                PortScanner.Stat st = portStats.get(p);
                if (st == null) {
                    continue;
                }
                portStatsOut.add(M.of("port", p, "backlog", st.backlog(),
                        "pids", new ArrayList<>(st.pids()), "shared", st.shared()));
            }
            s.put("port_stats", portStatsOut);

            // 实例列表：按 CPU 降序，超过上限截断；inst_count 仍是真实总数，
            // 否则「期望实例数」会把被截断的部分当成缺失。
            List<Map<String, Object>> instances = new ArrayList<>();
            Map<String, Inst> im = instBySvc.get(M.s(s.get("key"), ""));
            if (im != null) {
                for (Inst in : im.values()) {
                    instances.add(in.toMap());
                }
                instances.sort(Comparator
                        .comparingDouble((Map<String, Object> x) -> M.d(x.get("cpu"), 0)).reversed());
            }
            int instTotal = instances.size();
            if (instTotal > INSTANCE_CAP) {
                instances = new ArrayList<>(instances.subList(0, INSTANCE_CAP));
            }
            s.put("instances", instances);
            s.put("inst_count", instTotal);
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

    /**
     * 进程的粘性身份 key：pid + 启动时刻。
     *
     * <p>只用 pid 不行——系统会复用 pid，复用后新进程会直接继承上一个进程的身份端口。
     * Windows 没有 startTicks（恒为 0），退回纯 pid。
     */
    private static String pidKey(ProcRow row) {
        return row.startTicks > 0 ? row.pid + "@" + row.startTicks : String.valueOf(row.pid);
    }

    /**
     * 选主端口，并把它粘住。
     *
     * <p>顺序：先取「所有监听端口里最小的那个」，再看这个进程上一帧用过的端口是否还在候选里
     * ——在就继续用它，不在才接受新值。这样 8005 这种管理口开开关关，
     * 不会把已经稳定的 8080 身份抢走；而 8005 真的消失时，身份会切到 8080 并留下一条记录。
     */
    private Integer pickPrimary(String pidKey, List<Integer> ports, List<String> notes) {
        seenPidKey.add(pidKey);
        Integer best = primaryPort(ports);
        if (best == null) {
            pidChoice.remove(pidKey);
            return null;
        }
        Integer prev = pidChoice.get(pidKey);
        if (prev != null && !prev.equals(best) && ports.contains(prev)) {
            return prev;
        }
        pidChoice.put(pidKey, best);
        if (prev != null && !prev.equals(best)) {
            notes.add("实例身份修正：pid " + pidKey + " 的 port:" + prev
                    + " 已不再监听，改用 port:" + best);
        }
        return best;
    }

    /**
     * 主端口：所有监听端口里最小的那个（首帧）。之后由 {@link #pickPrimary} 粘住，不再重算。
     *
     * <p>取最小而不是最大/第一个：OS 临时端口会变，服务端口不会；取最小=最可能是业务口。
     */
    public static Integer primaryPort(List<Integer> ports) {
        if (ports == null) {
            return null;
        }
        Integer best = null;
        for (Integer p : ports) {
            if (p == null || p <= 0) {
                continue;
            }
            if (best == null || p < best) {
                best = p;
            }
        }
        return best;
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
