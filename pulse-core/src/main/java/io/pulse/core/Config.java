package io.pulse.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置存储：默认值 + 深合并 + 落盘。
 *
 * <p>线程安全策略：{@code data} 是一次性替换的不可变快照（写时复制），
 * 读路径完全无锁，采样线程高频读取不会有争用。
 */
public final class Config {

    /** 「永久静音」用 2100-01-01 这个有限哨兵，JSON 里不能出现 Infinity（前端 JSON.parse 会失败）。 */
    public static final double MUTE_FOREVER_UNTIL = 4102444800.0;
    /** 超过 50 年即视为永久，用于把时间戳还原成「是否永久」的语义。 */
    public static final double MUTE_FOREVER_MIN = 50.0 * 365 * 24 * 3600;

    /** 阈值口径字段：{@code max}（单实例峰值，默认）或 {@code sum}（所有实例合计）。 */
    private static final List<String> MODE_KEYS = Arrays.asList("cpu_mode", "mem_mode");

    private final Path path;
    private volatile Map<String, Object> data;
    private final Object writeLock = new Object();

    public Config(Path path) {
        this.path = path;
        this.data = load();
        // 首次启动就把默认配置落盘，方便直接打开文件改阈值
        if (path != null && !Files.isRegularFile(path)) {
            save(data);
        }
    }

    public Path path() {
        return path;
    }

    public Map<String, Object> data() {
        return data;
    }

    public Map<String, Object> thresholds() {
        Map<String, Object> th = M.asMap(data.get("thresholds"));
        return th == null ? new LinkedHashMap<>() : th;
    }

    public double interval() {
        return Math.max(0.5, M.d(data.get("interval"), 2.0));
    }

    public int cooldown() {
        return Math.max(5, M.i(data.get("cooldown"), 60));
    }

    /** 每台主机保留的最近告警事件数；只在内存中，重启后清空。 */
    public int eventLimit() {
        return Math.min(1000, Math.max(40, M.i(data.get("event_limit"), 200)));
    }

    public List<Map<String, Object>> watch() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Object> raw = M.asList(data.get("watch"));
        if (raw != null) {
            for (Object o : raw) {
                Map<String, Object> m = M.asMap(o);
                if (m != null && (!M.blank(M.s(m.get("name"), ""))
                        || !M.blank(M.s(m.get("key"), ""))
                        || !M.blank(M.s(m.get("match"), "")))) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /**
     * 业务线分组：只影响视图（列表可按分组折叠），不参与告警与历史口径。
     * 按顺序取第一个命中的 {@code match}（正则，作用于 key / 运行物 / 命令 / 展示名）。
     */
    public List<Map<String, Object>> groups() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Object> raw = M.asList(data.get("groups"));
        if (raw != null) {
            for (Object o : raw) {
                Map<String, Object> m = M.asMap(o);
                if (m == null || M.blank(M.s(m.get("name"), ""))) {
                    continue;
                }
                out.add(m);
            }
        }
        return out;
    }

    /**
     * 端口分组：按「服务在监听哪些端口」把服务归组，也是纯视图概念（不影响告警）。
     *
     * <p>优先级高于 {@link #groups()}：端口是显式点名的，比正则模糊匹配更确定，
     * 所以先按端口归组，没命中再走业务线正则。
     */
    public List<Map<String, Object>> portGroups() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Object> raw = M.asList(data.get("port_groups"));
        if (raw != null) {
            for (Object o : raw) {
                Map<String, Object> m = M.asMap(o);
                if (m == null || M.blank(M.s(m.get("name"), ""))) {
                    continue;
                }
                List<Object> ports = M.asList(m.get("ports"));
                if (ports == null || ports.isEmpty()) {
                    continue;
                }
                out.add(m);
            }
        }
        return out;
    }

    public List<String> exclude() {
        List<String> out = new ArrayList<>();
        List<Object> raw = M.asList(data.get("exclude"));
        if (raw != null) {
            for (Object o : raw) {
                String s = M.s(o, "").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    public double muteUntil() {
        return Math.max(0, M.d(data.get("mute_until"), 0));
    }

    public boolean muted() {
        return System.currentTimeMillis() / 1000.0 < muteUntil();
    }

    public boolean muteForever() {
        return muteUntil() - System.currentTimeMillis() / 1000.0 >= MUTE_FOREVER_MIN;
    }

    /** 深合并并落盘，返回新的配置快照。 */
    public Map<String, Object> update(Map<String, Object> patch) {
        synchronized (writeLock) {
            Map<String, Object> merged = deepMerge(data, patch);
            sanitize(merged);
            data = merged;
            save(merged);
            return data;
        }
    }

    public void save() {
        synchronized (writeLock) {
            save(data);
        }
    }

    private void save(Map<String, Object> snapshot) {
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            // pretty() 返回的就是 JSON 文本，不要再过一遍 Json.write（会变成带引号的字符串）
            M.writeString(tmp, pretty(snapshot), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[pulse] 配置写入失败: " + e.getMessage());
        }
    }

    private Map<String, Object> load() {
        Map<String, Object> base = defaults();
        if (path != null && Files.isRegularFile(path)) {
            try {
                String text = M.readString(path, StandardCharsets.UTF_8);
                Map<String, Object> loaded = Json.parseObject(text);
                Map<String, Object> merged = deepMerge(base, loaded);
                sanitize(merged);
                return merged;
            } catch (Exception e) {
                System.err.println("[pulse] 配置读取失败，使用默认值: " + e.getMessage());
            }
        }
        Map<String, Object> fresh = defaults();
        sanitize(fresh);
        return fresh;
    }

    public static Map<String, Object> defaults() {
        Map<String, Object> th = M.of(
                "system_cpu", 85.0,
                "system_mem", 85.0,
                "disk", 90.0,
                "service_cpu", 60.0,
                "service_mem_mb", 1024.0,
                "cpu_mode", "max",
                "mem_mode", "max",
                "alert_all_services", false,
                "sustain_seconds", 4.0,
                // 实例数与期望不一致时的防抖：发布重启会短暂少实例，别刚少一个就报
                "instance_sustain_seconds", 15.0,
                // 端口积压（LISTEN 队列里未被 accept 的连接数）：0 = 关闭
                "port_backlog", 0.0,
                "port_sustain_seconds", 15.0,
                // 端口从「在监听」变「消失」要持续多久才报，必须 ≥ 2 个扫描周期（15s）
                "port_gap_seconds", 30.0);
        return M.of(
                "interval", 2.0,
                "cooldown", 60L,
                "event_limit", 200,
                "thresholds", th,
                "watch", new ArrayList<>(),
                "groups", new ArrayList<>(),
                "port_groups", new ArrayList<>(),
                "exclude", new ArrayList<>(Arrays.asList("Idle", "System Idle Process", "Memory Compression", "Registry")),
                "notify_browser", true,
                "hide_system", true,
                "mute_until", 0.0);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> deepMerge(Map<String, Object> base, Map<String, Object> patch) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        if (patch == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            Object nv = e.getValue();
            Object ov = out.get(e.getKey());
            if (nv instanceof Map && ov instanceof Map) {
                out.put(e.getKey(), deepMerge((Map<String, Object>) ov, (Map<String, Object>) nv));
            } else {
                out.put(e.getKey(), nv);
            }
        }
        return out;
    }

    /** 把外部输入收敛成 max / sum：写错、留空、大小写混写都按默认的 max 处理。 */
    public static String mode(Object raw) {
        return "sum".equals(M.s(raw, "").trim().toLowerCase()) ? "sum" : "max";
    }

    /** 把外部输入收敛到合理范围，避免页面填个 0.001 把机器采爆。 */
    @SuppressWarnings("unchecked")
    private static void sanitize(Map<String, Object> d) {
        d.put("interval", Math.min(10.0, Math.max(0.5, M.d(d.get("interval"), 2.0))));
        d.put("cooldown", Math.max(5, M.i(d.get("cooldown"), 60)));
        d.put("event_limit", Math.min(1000, Math.max(40, M.i(d.get("event_limit"), 200))));
        d.put("mute_until", Math.max(0.0, M.d(d.get("mute_until"), 0)));

        Map<String, Object> th = d.get("thresholds") instanceof Map
                ? (Map<String, Object>) d.get("thresholds") : new LinkedHashMap<>();
        Map<String, Object> defTh = M.asMap(defaults().get("thresholds"));
        for (Map.Entry<String, Object> e : defTh.entrySet()) {
            String k = e.getKey();
            Object def = e.getValue();
            if (MODE_KEYS.contains(k)) {
                continue; // 字符串枚举，走下面单独归一，不能被 M.d 变成 0
            }
            if (def instanceof Boolean) {
                th.put(k, M.b(th.get(k), (Boolean) def));
            } else {
                th.put(k, M.d(th.get(k), M.d(def, 0)));
            }
        }
        th.put("cpu_mode", mode(th.get("cpu_mode")));
        th.put("mem_mode", mode(th.get("mem_mode")));
        th.put("sustain_seconds", Math.min(600.0, Math.max(0.0, M.d(th.get("sustain_seconds"), 4.0))));
        th.put("instance_sustain_seconds",
                Math.min(3600.0, Math.max(0.0, M.d(th.get("instance_sustain_seconds"), 15.0))));
        th.put("port_backlog", Math.min(1_000_000.0, Math.max(0.0, M.d(th.get("port_backlog"), 0))));
        th.put("port_sustain_seconds",
                Math.min(3600.0, Math.max(0.0, M.d(th.get("port_sustain_seconds"), 15.0))));
        th.put("port_gap_seconds",
                Math.min(3600.0, Math.max(0.0, M.d(th.get("port_gap_seconds"), 30.0))));
        d.put("thresholds", th);

        List<Object> watchOut = new ArrayList<>();
        List<Object> raw = M.asList(d.get("watch"));
        if (raw != null) {
            for (Object o : raw) {
                Map<String, Object> item = M.asMap(o);
                if (item == null) {
                    continue;
                }
                String name = M.s(item.get("name"), "").trim();
                String key = M.s(item.get("key"), "").trim();
                String match = M.s(item.get("match"), "").trim();
                if (name.isEmpty() && key.isEmpty() && match.isEmpty()) {
                    continue;
                }
                Map<String, Object> entry = M.of();
                if (!key.isEmpty()) {
                    entry.put("key", key);
                }
                if (!name.isEmpty()) {
                    entry.put("name", name);
                }
                if (!match.isEmpty()) {
                    entry.put("match", match);
                }
                for (String f : new String[]{"cpu", "mem_mb"}) {
                    Object v = item.get(f);
                    if (v != null && !"".equals(v)) {
                        entry.put(f, M.d(v, 0));
                    }
                }
                for (String f : MODE_KEYS) {
                    String v = M.s(item.get(f), "").trim();
                    if (!v.isEmpty()) {
                        entry.put(f, mode(v));
                    }
                }
                // 期望实例数：0 / 留空 = 不检查。写成字符串或 expect 简写都接受
                Object expectRaw = item.containsKey("expected_instances")
                        ? item.get("expected_instances") : item.get("expect");
                int expect = (int) Math.max(0, Math.min(10000, M.l(expectRaw, 0)));
                if (expect > 0) {
                    entry.put("expected_instances", expect);
                }
                // 期望端口数：有端口的服务才用得上；和实例数分开，共享端口时两者会不等
                int expectPorts = (int) Math.max(0, Math.min(10000, M.l(item.get("expected_ports"), 0)));
                if (expectPorts > 0) {
                    entry.put("expected_ports", expectPorts);
                }
                // 监控端口白名单：只对这些端口做「消失 / 积压 / 端口数」判定。
                // 留空 = 该服务全部监听端口（默认，兼容没有这个字段的旧配置）
                List<Object> rawPorts = M.asList(item.get("ports"));
                if (rawPorts != null) {
                    List<Object> cleanPorts = new ArrayList<>();
                    for (Object po : rawPorts) {
                        int p = (int) M.l(po, 0);
                        if (p <= 0 || p >= 65536 || cleanPorts.contains(p)) {
                            continue;
                        }
                        if (cleanPorts.size() >= 64) {
                            break;
                        }
                        cleanPorts.add(p);
                    }
                    if (!cleanPorts.isEmpty()) {
                        entry.put("ports", cleanPorts);
                    }
                }
                // 单实例阈值覆盖：key 是 instId（port:8881），只接受稳定身份
                Map<String, Object> instOv = M.asMap(item.get("instances"));
                if (instOv != null && !instOv.isEmpty()) {
                    Map<String, Object> clean = M.of();
                    for (Map.Entry<String, Object> oe : instOv.entrySet()) {
                        String iid = M.s(oe.getKey(), "").trim();
                        // 手写配置常把 key 写成裸端口号：补成标准 instId，否则永远对不上实例、
                        // 而且不会报错 —— 典型的「配了没效果」
                        if (iid.matches("\\d{1,5}")) {
                            iid = "port:" + iid;
                        }
                        Map<String, Object> one = M.asMap(oe.getValue());
                        if (iid.isEmpty() || one == null) {
                            continue;
                        }
                        Map<String, Object> ov = M.of();
                        for (String f : new String[]{"cpu", "mem_mb", "backlog"}) {
                            Object v = one.get(f);
                            if (v != null && !"".equals(v)) {
                                ov.put(f, M.d(v, 0));
                            }
                        }
                        if (!ov.isEmpty()) {
                            clean.put(iid, ov);
                        }
                    }
                    if (!clean.isEmpty()) {
                        entry.put("instances", clean);
                    }
                }
                watchOut.add(entry);
            }
        }
        d.put("watch", watchOut);

        List<Object> groups = new ArrayList<>();
        List<Object> rawGroups = M.asList(d.get("groups"));
        if (rawGroups != null) {
            for (Object o : rawGroups) {
                Map<String, Object> item = M.asMap(o);
                if (item == null) {
                    continue;
                }
                String name = M.s(item.get("name"), "").trim();
                String match = M.s(item.get("match"), "").trim();
                if (name.isEmpty()) {
                    continue;
                }
                Map<String, Object> entry = M.of("name", name);
                if (!match.isEmpty()) {
                    entry.put("match", match);
                }
                groups.add(entry);
            }
        }
        d.put("groups", groups);

        // 端口分组：name + ports，ports 为空的分组匹配不到任何服务，直接丢掉
        List<Object> portGroups = new ArrayList<>();
        List<String> pgNames = new ArrayList<>();
        List<Object> rawPg = M.asList(d.get("port_groups"));
        if (rawPg != null) {
            for (Object o : rawPg) {
                Map<String, Object> item = M.asMap(o);
                if (item == null) {
                    continue;
                }
                String name = M.s(item.get("name"), "").trim();
                if (name.isEmpty() || pgNames.contains(name)) {
                    continue; // 名称必填；重名后面那条不会生效，留着只会让人困惑
                }
                List<Object> ports = new ArrayList<>();
                List<Object> rawPorts = M.asList(item.get("ports"));
                if (rawPorts != null) {
                    for (Object po : rawPorts) {
                        int p = (int) M.l(po, 0);
                        if (p <= 0 || p >= 65536 || ports.contains(p)) {
                            continue;
                        }
                        if (ports.size() >= 64) {
                            break;
                        }
                        ports.add(p);
                    }
                }
                if (ports.isEmpty()) {
                    continue;
                }
                pgNames.add(name);
                portGroups.add(M.of("name", name, "ports", ports));
            }
        }
        d.put("port_groups", portGroups);

        List<Object> ex = new ArrayList<>();
        List<Object> rawEx = M.asList(d.get("exclude"));
        if (rawEx != null) {
            for (Object o : rawEx) {
                String s = M.s(o, "").trim();
                if (!s.isEmpty()) {
                    ex.add(s);
                }
            }
        }
        d.put("exclude", ex);
        // ports_ignore 已移除：旧配置 / 旧面板提交里残留的键读到就丢掉，
        // 否则会出现「文件里有、界面上没有」的幽灵配置（sanitize 只归一化已知键，不删未知键）
        d.remove("ports_ignore");
        d.put("notify_browser", M.b(d.get("notify_browser"), true));
        d.put("hide_system", M.b(d.get("hide_system"), true));
    }

    /** 落盘时带缩进，方便用户直接改配置文件。 */
    public static String pretty(Object v) {
        return pretty(v, 0);
    }

    private static String pretty(Object v, int depth) {
        String pad = M.repeat("  ", depth);
        String padIn = M.repeat("  ", depth + 1);
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) {
                return "{}";
            }
            StringBuilder sb = new StringBuilder("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(",\n");
                }
                first = false;
                sb.append(padIn).append(Json.write(String.valueOf(e.getKey()))).append(": ")
                        .append(pretty(e.getValue(), depth + 1));
            }
            return sb.append('\n').append(pad).append('}').toString();
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (l.isEmpty()) {
                return "[]";
            }
            StringBuilder sb = new StringBuilder("[\n");
            boolean first = true;
            for (Object o : l) {
                if (!first) {
                    sb.append(",\n");
                }
                first = false;
                sb.append(padIn).append(pretty(o, depth + 1));
            }
            return sb.append('\n').append(pad).append(']').toString();
        }
        return Json.write(v);
    }
}
