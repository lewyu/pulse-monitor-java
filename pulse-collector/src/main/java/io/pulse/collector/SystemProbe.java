package io.pulse.collector;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 系统级指标：返回 cpu / per_core / mem / swap / disk / net 六项。 */
public interface SystemProbe {

    Map<String, Object> collect();

    long uptimeSeconds();

    static SystemProbe create(int cores) {
        return Win32.isWindows() ? new WinProbe(cores) : new LinuxProbe(cores);
    }

    static List<Object> emptyLoad() {
        return Collections.emptyList();
    }
}
