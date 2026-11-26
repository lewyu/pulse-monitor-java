package io.pulse.collector;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Windows 快路径：一次 NtQuerySystemInformation 拿全部进程。
 *
 * <p>CPU 用两次采样之间 UserTime+KernelTime 的增量除以墙钟时间算，
 * 创建时间参与比对以规避 PID 复用。
 */
public final class WinProcessSource implements ProcessSource {

    private static final int SYSTEM_PROCESS_INFORMATION = 5;
    private static final long STATUS_INFO_LENGTH_MISMATCH = 0xC0000004L;
    private static final long EPOCH_DIFF_SECONDS = 11644473600L; // 1601 -> 1970

    private static final int INITIAL_SIZE = 4 * 1024 * 1024;
    private static final int MAX_SIZE = 64 * 1024 * 1024;

    private final int cores;
    private Memory buffer = new Memory(INITIAL_SIZE);
    private int size = INITIAL_SIZE;
    /** pid -> {cpu100ns, createdSeconds} */
    private Map<Integer, long[]> prev = new HashMap<>();
    private double lastTs;

    public WinProcessSource(int cores) {
        this.cores = Math.max(1, cores);
        sample(); // 建立 CPU 增量基线
    }

    @Override
    public String kind() {
        return "ntquery";
    }

    @Override
    public List<ProcRow> sample() {
        query();
        long base = Pointer.nativeValue(buffer);
        double now = System.currentTimeMillis() / 1000.0;
        double dt = lastTs > 0 ? Math.max(0.05, now - lastTs) : 0;
        lastTs = now;

        List<ProcRow> rows = new ArrayList<>(512);
        Map<Integer, long[]> cur = new HashMap<>(1024);
        int offset = 0;

        while (true) {
            // 注意：Memory 的读写都接受「相对偏移」，不要用绝对地址
            int next = buffer.getInt(offset + Win32.SP_NEXT_ENTRY);
            int threads = buffer.getInt(offset + Win32.SP_THREADS);
            long createTime = buffer.getLong(offset + Win32.SP_CREATE_TIME);
            long userTime = buffer.getLong(offset + Win32.SP_USER_TIME);
            long kernelTime = buffer.getLong(offset + Win32.SP_KERNEL_TIME);
            int nameLen = buffer.getShort(offset + Win32.SP_IMAGE_NAME_LEN) & 0xFFFF;
            long namePtr = buffer.getLong(offset + Win32.SP_IMAGE_NAME_BUF);
            long pidRaw = buffer.getLong(offset + Win32.SP_PID);
            int sessionId = buffer.getInt(offset + Win32.SP_SESSION_ID);
            long workingSet = buffer.getLong(offset + Win32.SP_WORKING_SET);

            int pid = (int) pidRaw;
            double created = createTime != 0 ? (createTime / 1e7 - EPOCH_DIFF_SECONDS) : 0;
            long cpuTotal = userTime + kernelTime;

            String name = "";
            if (nameLen > 0 && namePtr != 0) {
                long nameOffset = namePtr - base;
                if (nameOffset > 0 && nameOffset + nameLen <= buffer.size()) {
                    name = Win32.wideString(buffer, nameOffset, nameLen);
                }
            }

            double cpu = 0;
            long[] old = prev.get(pid);
            if (old != null && dt > 0 && Math.abs(old[1] - created) < 1.0) {
                double delta = (cpuTotal - old[0]) / 1e7;
                cpu = Math.max(0, Math.min(delta / dt * 100.0, cores * 100.0));
            }
            cur.put(pid, new long[]{cpuTotal, (long) created});

            ProcRow row = new ProcRow(pid);
            row.name = name.isEmpty() ? "unknown" : name;
            row.cpu = round2(cpu);
            row.memBytes = workingSet;
            row.threads = threads;
            row.session = sessionId;
            row.started = created;
            rows.add(row);

            if (next == 0) {
                break;
            }
            offset += next;
            if (offset <= 0 || offset >= size) {
                break; // 缓冲区异常时不至于死循环
            }
        }
        prev = cur;
        return rows;
    }

    private void query() {
        IntByReference returned = new IntByReference();
        while (true) {
            int status = Win32.NtDll.I.NtQuerySystemInformation(
                    SYSTEM_PROCESS_INFORMATION, buffer, size, returned);
            long unsigned = status & 0xFFFFFFFFL;
            if (status == 0) {
                return;
            }
            if (unsigned == STATUS_INFO_LENGTH_MISMATCH && size < MAX_SIZE) {
                size *= 2;
                buffer = new Memory(size);
                continue;
            }
            throw new IllegalStateException(String.format(
                    "NtQuerySystemInformation 失败: 0x%08X", unsigned));
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
