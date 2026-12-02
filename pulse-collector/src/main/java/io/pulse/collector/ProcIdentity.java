package io.pulse.collector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务身份解析：决定「哪些进程属于同一个服务」。
 *
 * <p>进程的 comm（/proc/[pid]/stat 括号里那 15 个字符）只说明「用什么程序跑的」，
 * 20 个业务都用 {@code java -jar} 起时 comm 全是 {@code java}，按它分组会把 20 个
 * 不相干的业务并成一行。所以这里按可靠性从高到低取身份：
 *
 * <ol>
 *   <li>cgroup 里的 systemd unit（模板 unit 归一，{@code app@1} 与 {@code app@2} 合并）</li>
 *   <li>cgroup 里的容器 / K8s Pod</li>
 *   <li>解释器 + 运行物：{@code runtime:java:/opt/pay/app.jar}（jar 用全路径，避免同名撞车）</li>
 *   <li>可执行文件全路径</li>
 *   <li>comm 兜底（和旧行为一致）</li>
 * </ol>
 *
 * <p>只有「含糊」的进程才去读 cgroup / cmdline：comm 是通用运行时，或者同名进程不止一个。
 * 其余进程直接用 comm 当 key，稳态下几乎不产生额外 IO。
 */
public final class ProcIdentity {

    /** 通用运行时：comm 只说明宿主，不说明业务。 */
    private static final Set<String> RUNTIMES = new HashSet<>(Arrays.asList(
            "java", "javaw", "jsvc", "python", "python2", "python3", "node", "nodejs",
            "dotnet", "mono", "perl", "ruby", "php", "php-fpm", "sh", "bash", "dash", "zsh"));

    /** 这些 cgroup 片段是登录会话 / 用户级管理器，不构成服务身份。 */
    private static final Set<String> IGNORED_UNITS = new HashSet<>(Arrays.asList(
            "init.scope", "user.slice", "system.slice"));

    /**
     * K8s 的 Pod uid 至少 8 位，且 "pod" 前面必须是分隔符——否则
     * {@code kubepods-burstable.slice} 里的 "pods" 会被误判成 Pod 前缀。
     */
    private static final Pattern POD = Pattern.compile("(?:^|[-_/])pod([0-9a-zA-Z_-]{8,}?)(?:_\\d+)?\\.slice");

    private static final int CMD_LIMIT = 64 * 1024;

    /** 测试可以指到假的 procfs 根目录；线上不设就是 /proc。 */
    private static final Path PROC = Paths.get(System.getProperty("pulse.proc", "/proc"));

    private static final class Cached {
        private final long start;
        private final Id id;

        Cached(long start, Id id) {
            this.start = start;
            this.id = id;
        }
    }

    /** 一次解析结果（Java 8 无 record，用简单不可变类等价替代）。 */
    public static final class Id {
        public static final Id UNKNOWN = new Id("comm:unknown", "comm", "unknown", "", "");

        /** 分组键：主机内唯一、不含 pid，服务重启/换 jar 版本都不会变。 */
        public final String key;
        /** 身份来源：systemd / container / k8s / runtime / exe / comm，便于排查。 */
        public final String kind;
        /** 展示名候选（重名时上层会补目录消歧）。 */
        public final String label;
        /** systemd unit（已归一模板），容器/K8s 时为空。 */
        public final String unit;
        /** 运行物：jar / 脚本 / 可执行文件路径，可能为空。 */
        public final String artifact;

        public Id(String key, String kind, String label, String unit, String artifact) {
            this.key = key == null ? "" : key;
            this.kind = kind == null ? "" : kind;
            this.label = label == null ? "" : label;
            this.unit = unit == null ? "" : unit;
            this.artifact = artifact == null ? "" : artifact;
        }
    }

    private final boolean linux;
    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();

    public ProcIdentity() {
        this(!Win32.isWindows());
    }

    /** 测试用：可以强制走 Linux 的 procfs 解析逻辑（配合 {@code -Dpulse.proc=...}）。 */
    ProcIdentity(boolean linux) {
        this.linux = linux;
    }

    /**
     * @param ambiguous 该进程是否需要「深挖」身份（comm 是通用运行时，或同名进程不止一个）
     */
    public Id of(int pid, long startTicks, String comm, boolean ambiguous) {
        String name = comm == null || comm.isEmpty() ? "unknown" : comm;
        if (!linux || (!ambiguous && !runtime(name))) {
            return new Id("comm:" + name, "comm", name, "", "");
        }
        Cached hit = cache.get(pid);
        if (hit != null && hit.start == startTicks) {
            return hit.id;
        }
        Id id = resolve(pid, name);
        cache.put(pid, new Cached(startTicks, id));
        return id;
    }

    public void prune(Set<Integer> alive) {
        cache.keySet().removeIf(pid -> !alive.contains(pid));
    }

    // ------------------------------------------------------------------ 解析

    private Id resolve(int pid, String comm) {
        Path dir = PROC.resolve(String.valueOf(pid));
        String runtime = runtimeKind(comm);
        String artifact = "";
        if (runtime != null) {
            artifact = artifactOf(runtime, readArgs(dir.resolve("cmdline")));
            if (!artifact.isEmpty() && !artifact.startsWith("/")) {
                artifact = absolute(dir, artifact);
            }
        }
        Id byCgroup = parseCgroup(readText(dir.resolve("cgroup")));
        if (byCgroup != null) {
            // unit 决定归组，但把运行物带上，详情里能看到是哪个 jar
            return artifact.isEmpty() ? byCgroup
                    : new Id(byCgroup.key, byCgroup.kind, byCgroup.label, byCgroup.unit, artifact);
        }
        if (!artifact.isEmpty()) {
            return new Id("runtime:" + runtime + ":" + artifact, "runtime",
                    base(artifact), "", artifact);
        }
        String exe = readLink(dir.resolve("exe"));
        if (!exe.isEmpty()) {
            return new Id("exe:" + exe, "exe", base(exe), "", exe);
        }
        return new Id("comm:" + comm, "comm", comm, "", "");
    }

    /** 相对路径按进程的 cwd 还原成绝对路径，否则 key 会随启动目录漂移。 */
    private static String absolute(Path dir, String path) {
        String cwd = readLink(dir.resolve("cwd"));
        if (cwd.isEmpty()) {
            return path;
        }
        return cwd.endsWith("/") ? cwd + path : cwd + "/" + path;
    }

    /**
     * cgroup 文本 → 身份。v2 形如 {@code 0::/system.slice/pulse-web.service}，
     * v1 形如 {@code 11:memory:/system.slice/pulse-web.service}；优先用 v2 行。
     */
    static Id parseCgroup(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        String path = null;
        for (String line : text.split("\n")) {
            String[] f = line.trim().split(":", -1);
            if (f.length < 3 || f[2].isEmpty()) {
                continue;
            }
            if ("0".equals(f[0]) && f[1].isEmpty()) {
                path = f[2];
                break; // v2
            }
            if (path == null) {
                path = f[2];
            }
        }
        if (path == null) {
            return null;
        }
        String[] parts = path.split("/");
        // K8s：/kubepods.slice/kubepods-burstable.slice/kubepods-burstable-pod<uid>.slice/cri-containerd-<id>.scope
        Matcher pod = POD.matcher(path);
        if (path.contains("kubepods") && pod.find()) {
            String uid = pod.group(1);
            String shortId = uid.length() > 12 ? uid.substring(0, 12) : uid;
            return new Id("k8s:" + uid, "k8s", "pod " + shortId, "", "");
        }
        for (int i = parts.length - 1; i >= 0; i--) {
            String seg = parts[i];
            if (seg.isEmpty() || IGNORED_UNITS.contains(seg)) {
                continue;
            }
            if (seg.startsWith("docker-") && seg.endsWith(".scope")) {
                String id = seg.substring("docker-".length(), seg.length() - ".scope".length());
                String shortId = id.length() > 12 ? id.substring(0, 12) : id;
                return new Id("container:" + id, "container", "docker " + shortId, "", "");
            }
            if (seg.startsWith("session-") || seg.startsWith("user@")) {
                return null; // 登录会话，不是服务
            }
            if (seg.endsWith(".service") || seg.endsWith(".scope")) {
                String unit = normalizeUnit(seg);
                return new Id("systemd:" + unit, "systemd", stripUnit(unit), unit, "");
            }
        }
        return null;
    }

    /** {@code app@3.service} 与 {@code app@7.service} 是同一个模板，归一成 {@code app@.service}。 */
    static String normalizeUnit(String unit) {
        int at = unit.lastIndexOf('@');
        if (at < 0) {
            return unit;
        }
        int dot = unit.lastIndexOf('.');
        if (dot <= at) {
            return unit;
        }
        String instance = unit.substring(at + 1, dot);
        if (instance.isEmpty() || instance.indexOf('.') >= 0) {
            return unit; // 已经是 app@.service 或 "foo@bar.baz.service" 这种非模板
        }
        return unit.substring(0, at + 1) + unit.substring(dot);
    }

    /** 展示名：去掉 unit 后缀和模板占位，{@code app@.service} → {@code app}。 */
    static String stripUnit(String unit) {
        String s = unit;
        if (s.endsWith(".service")) {
            s = s.substring(0, s.length() - ".service".length());
        } else if (s.endsWith(".scope")) {
            s = s.substring(0, s.length() - ".scope".length());
        }
        if (s.endsWith("@")) {
            s = s.substring(0, s.length() - 1);
        }
        int at = s.lastIndexOf('@');
        return at > 0 ? s.substring(0, at) : s;
    }

    /** 通用运行时 → 归一后的名字（{@code python3.11} → {@code python}），非运行时返回 null。 */
    static String runtimeKind(String comm) {
        String c = comm == null ? "" : comm.toLowerCase();
        if (c.startsWith("python")) {
            return "python";
        }
        if (c.startsWith("java")) {
            return "java";
        }
        if (c.startsWith("node")) {
            return "node";
        }
        if (c.startsWith("dotnet") || c.startsWith("mono")) {
            return "dotnet";
        }
        if (c.startsWith("php")) {
            return "php";
        }
        return RUNTIMES.contains(c) ? c : null;
    }

    private static boolean runtime(String comm) {
        return runtimeKind(comm) != null;
    }

    /**
     * 从命令行里挑出「运行物」：java 优先 {@code -jar} 的 jar 全路径，其次主类；
     * python 优先 {@code -m} 模块，其次脚本；其余取第一个非选项参数。
     */
    static String artifactOf(String runtime, List<String> args) {
        if (args.isEmpty()) {
            return "";
        }
        if ("java".equals(runtime)) {
            for (int i = 1; i < args.size(); i++) {
                String a = args.get(i);
                if ("-jar".equals(a) && i + 1 < args.size()) {
                    return args.get(i + 1);
                }
                if (a.startsWith("-jar=")) {
                    return a.substring("-jar=".length());
                }
            }
            String main = firstPositional(args);
            return main == null ? "" : main;
        }
        if ("python".equals(runtime)) {
            for (int i = 1; i + 1 < args.size(); i++) {
                if ("-m".equals(args.get(i))) {
                    return "module:" + args.get(i + 1);
                }
            }
        }
        String first = firstPositional(args);
        return first == null ? "" : first;
    }

    /** 跳过 JVM 选项及其取值（{@code -cp} / {@code --module-path} 这类两段式要一起跳）。 */
    private static String firstPositional(List<String> args) {
        for (int i = 1; i < args.size(); i++) {
            String a = args.get(i);
            if (!a.startsWith("-")) {
                return a;
            }
            if ("-cp".equals(a) || "-classpath".equals(a) || "--class-path".equals(a)
                    || "-p".equals(a) || "--module-path".equals(a)) {
                i++;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 读文件

    static List<String> splitArgs(byte[] raw) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == 0) {
                if (i > start) {
                    out.add(new String(raw, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        if (start < raw.length) {
            out.add(new String(raw, start, raw.length - start, StandardCharsets.UTF_8));
        }
        return out;
    }

    /**
     * 读 procfs 文件。
     *
     * <p>关键：/proc 下的文件几乎都报告 {@code size = 0}（seq_file 不维护文件长度），
     * 所以绝不能像读普通文件那样先 {@code Files.size()} 判断有没有内容 —— 那样在真实
     * Linux 上永远读到空串，cgroup 与 cmdline 全部失效，20 个 jar 又会被合并成一行。
     * 这里统一「流式读 + 截断」，上限由调用方给。
     */
    private static byte[] readCapped(Path file, int limit) {
        try (InputStream in = Files.newInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[4096];
            int n;
            while (out.size() < limit
                    && (n = in.read(buf, 0, Math.min(buf.length, limit - out.size()))) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            return new byte[0];
        }
    }

    private static List<String> readArgs(Path file) {
        byte[] raw = readCapped(file, CMD_LIMIT);
        return raw.length == 0 ? new ArrayList<String>(0) : splitArgs(raw);
    }

    static String readText(Path file) {
        byte[] raw = readCapped(file, 64 * 1024);
        return raw.length == 0 ? "" : new String(raw, StandardCharsets.UTF_8);
    }

    static String readLink(Path link) {
        try {
            return Files.readSymbolicLink(link).toString();
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    static String base(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }
}
