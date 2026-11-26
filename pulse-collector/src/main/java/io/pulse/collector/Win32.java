package io.pulse.collector;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * Windows 原生接口（JNA 直连，不依赖 psutil / wmic / PowerShell）。
 *
 * <p>关键取舍：进程枚举走 {@code NtQuerySystemInformation(SystemProcessInformation)}，
 * 一次系统调用拿到全部进程（本机约 3~5ms）；逐个 {@code OpenProcess} 查询在本机实测
 * 约 7ms/进程，380 个进程要 2.7s，比采样间隔还长。
 */
public final class Win32 {

    private Win32() {
    }

    public static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    public static final int TOKEN_QUERY = 0x0008;
    public static final int TOKEN_USER = 1;
    public static final int ERROR_INSUFFICIENT_BUFFER = 122;
    public static final int AF_INET = 2;
    public static final int AF_INET6 = 23;
    public static final int TCP_TABLE_OWNER_PID_LISTENER = 3;
    public static final int MIB_TCP_STATE_LISTEN = 2;

    // SYSTEM_PROCESS_INFORMATION 在 Win64 下的字段偏移（已用 Python/ctypes 对齐验证）
    public static final int SP_NEXT_ENTRY = 0;
    public static final int SP_THREADS = 4;
    public static final int SP_CREATE_TIME = 32;
    public static final int SP_USER_TIME = 40;
    public static final int SP_KERNEL_TIME = 48;
    public static final int SP_IMAGE_NAME_LEN = 56;
    public static final int SP_IMAGE_NAME_BUF = 64;
    public static final int SP_PID = 80;
    public static final int SP_SESSION_ID = 100;
    public static final int SP_WORKING_SET = 144;

    // MIB_IF_ROW2（GetIfTable2）关键偏移：表头 8 字节，每行 1352 字节
    public static final int IF_TABLE_HEADER = 8;
    public static final int IF_ROW_SIZE = 1352;
    public static final int IF_FLAGS = 1152;
    public static final int IF_IN_OCTETS = 1208;
    public static final int IF_OUT_OCTETS = 1280;
    /**
     * InterfaceAndOperStatusFlags 的 FilterInterface 位。
     * WFP / QoS 过滤层会以「同名网卡的副本」形式出现且计数器完全相同，
     * 不去重的话累计流量会翻好几倍（本机实测 4 倍）。
     */
    public static final int IF_FLAG_FILTER = 0x02;

    public interface Kernel32 extends Library {
        Kernel32 I = Native.load("kernel32", Kernel32.class);

        boolean GetSystemTimes(LongByReference idle, LongByReference kernel, LongByReference user);

        boolean GlobalMemoryStatusEx(MemoryStatusEx buffer);

        Pointer OpenProcess(int desiredAccess, boolean inheritHandle, int pid);

        boolean CloseHandle(Pointer handle);

        boolean QueryFullProcessImageNameW(Pointer process, int flags, Pointer buffer, IntByReference size);

        long GetTickCount64();
    }

    /** token / SID 相关接口在 advapi32，不在 kernel32（放错会 UnsatisfiedLinkError）。 */
    public interface Advapi32 extends Library {
        Advapi32 I = Native.load("advapi32", Advapi32.class);

        boolean OpenProcessToken(Pointer process, int desiredAccess, PointerByReference token);

        boolean GetTokenInformation(Pointer token, int infoClass, Pointer buffer, int length, IntByReference returned);

        boolean LookupAccountSidW(String system, Pointer sid, Pointer name, IntByReference nameLen,
                                  Pointer domain, IntByReference domainLen, IntByReference use);
    }

    public interface IpHlpApi extends Library {
        IpHlpApi I = Native.load("iphlpapi", IpHlpApi.class);

        int GetExtendedTcpTable(Pointer table, IntByReference size, boolean sorted, int af, int tableClass, int reserved);

        int GetIfTable2(PointerByReference table);

        void FreeMibTable(Pointer table);
    }

    public interface NtDll extends Library {
        NtDll I = Native.load("ntdll", NtDll.class);

        int NtQuerySystemInformation(int infoClass, Pointer buffer, int length, IntByReference returned);
    }

    @Structure.FieldOrder({"dwLength", "dwMemoryLoad", "ullTotalPhys", "ullAvailPhys",
            "ullTotalPageFile", "ullAvailPageFile", "ullTotalVirtual", "ullAvailVirtual",
            "ullAvailExtendedVirtual"})
    public static class MemoryStatusEx extends Structure {
        public int dwLength;
        public int dwMemoryLoad;
        public long ullTotalPhys;
        public long ullAvailPhys;
        public long ullTotalPageFile;
        public long ullAvailPageFile;
        public long ullTotalVirtual;
        public long ullAvailVirtual;
        public long ullAvailExtendedVirtual;

        public MemoryStatusEx() {
            dwLength = size();
            write();
        }
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** UTF-16LE 解码，用于 ImageName.Buffer 这类宽字符缓冲区。 */
    static String wideString(Memory memory, long offset, int byteLength) {
        if (byteLength <= 0) {
            return "";
        }
        byte[] raw = memory.getByteArray(offset, byteLength);
        int len = 0;
        while (len + 1 < raw.length && !(raw[len] == 0 && raw[len + 1] == 0)) {
            len += 2;
        }
        return new String(raw, 0, len, java.nio.charset.StandardCharsets.UTF_16LE);
    }
}
