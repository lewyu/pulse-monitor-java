package io.pulse.collector;

import java.util.List;

/** 进程枚举的抽象：Windows 走 NtQuerySystemInformation，Linux 走 /proc。 */
public interface ProcessSource {

    String kind();

    List<ProcRow> sample();

    default void close() {
    }
}
