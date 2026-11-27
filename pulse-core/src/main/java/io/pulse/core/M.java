package io.pulse.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Map 构建与取值的小工具，避免到处写强制类型转换。 */
public final class M {

    private M() {
    }

    /** {@code of("cpu", 12.5, "name", "java.exe")} —— 保持插入顺序。 */
    public static Map<String, Object> of(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>(kv.length * 2);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    public static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    public static List<Object> list() {
        return new ArrayList<>();
    }

    /** Java 8 版 String.isBlank()。 */
    public static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** Java 8 版 String.repeat()。 */
    public static String repeat(String s, int n) {
        if (n <= 0 || s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    /** Java 8 版 InputStream.readAllBytes()，不负责关闭流。 */
    public static byte[] bytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Java 8 版 Files.readString()。 */
    public static String readString(Path path, Charset charset) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return new String(bytes(in), charset);
        }
    }

    /** Java 8 版 Files.writeString()。 */
    public static void writeString(Path path, String text, Charset charset) throws IOException {
        Files.write(path, text.getBytes(charset));
    }

    public static double d(Object o, double def) {
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        if (o instanceof String) {
            try {
                return Double.parseDouble(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public static long l(Object o, long def) {
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        if (o instanceof String) {
            try {
                return Long.parseLong(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public static int i(Object o, int def) {
        return (int) l(o, def);
    }

    public static String s(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    public static boolean b(Object o, boolean def) {
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        if (o instanceof Number) {
            return ((Number) o).doubleValue() != 0;
        }
        if (o instanceof String) {
            String str = ((String) o).trim();
            return "true".equalsIgnoreCase(str) || "1".equals(str);
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mapAt(Map<String, Object> parent, String key) {
        Object v = parent.get(key);
        if (v instanceof Map) {
            return (Map<String, Object>) v;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    public static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
}
