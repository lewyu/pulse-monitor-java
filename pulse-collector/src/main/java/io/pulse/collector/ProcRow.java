package io.pulse.collector;

/** 单个进程的一次采样结果（cpu 为「相对单核」百分比，100 = 占满 1 核）。 */
public final class ProcRow {
    public int pid;
    public String name = "unknown";
    public double cpu;
    public long memBytes;
    public int threads;
    public Integer session;
    public double started;
    /** 进程启动的 jiffies（Linux 用来识别 PID 复用），Windows 为 0。 */
    public long startTicks;
    public String status = "";

    public ProcRow(int pid) {
        this.pid = pid;
    }
}
