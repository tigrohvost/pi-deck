package dev.pideck.app.core;

import java.nio.file.Path;
import java.util.BitSet;

/** CPU frequency limits are a throttle proxy. Android's thermal status is independent of sysfs. */
public final class ThermalHeadroom {
    private static final int MODERATE = 2; // PowerManager.THERMAL_STATUS_MODERATE (API 29)
    private static final float PAUSE_BELOW = 0.85f;
    private static final float RESUME_AT = 0.95f;

    private ThermalHeadroom() {}

    public static Float read() {
        return read(CpuProfile.CPU_ROOT, CpuProfile.processStatus());
    }

    /** Use the most constrained readable policy among CPUs available for the current workload. */
    static Float read(Path root, String status) {
        BitSet online = CpuProfile.parseCpuList(CpuProfile.read(root.resolve("online")));
        BitSet active = CpuProfile.allowedCpus(status);
        if (active == null) active = online;
        else if (online != null) active.and(online);
        if (active == null) return null;

        Float minimum = null;
        for (int cpu = active.nextSetBit(0); cpu >= 0; cpu = active.nextSetBit(cpu + 1)) {
            Path policy = root.resolve("cpu" + cpu).resolve("cpufreq");
            Float ratio = parse(CpuProfile.read(policy.resolve("scaling_max_freq")),
                    CpuProfile.read(policy.resolve("cpuinfo_max_freq")));
            if (ratio == null) continue;
            if (minimum == null || ratio < minimum) minimum = ratio;

            // A cpufreq policy can serve several cores. Read its limits once per sample.
            String siblings = CpuProfile.read(policy.resolve("affected_cpus"));
            if (siblings != null) {
                BitSet shared = CpuProfile.parseCpuList(siblings.trim().replaceAll("\\s+", ","));
                if (shared != null && shared.get(cpu)) active.andNot(shared);
            }
        }
        return minimum;
    }

    public static boolean shouldPace(Float headroom, boolean pacingEnabled) {
        return shouldPace(headroom, pacingEnabled, 0);
    }

    public static boolean shouldPace(Float headroom, boolean enabled, int thermalStatus) {
        return enabled && (thermalStatus >= MODERATE || (headroom != null && headroom < PAUSE_BELOW));
    }

    /** Keep hysteresis on clock readings. A missing reading alone must never hold dispatch. */
    public static boolean recovered(Float headroom, int thermalStatus) {
        return thermalStatus < MODERATE && (headroom == null || headroom >= RESUME_AT);
    }

    public static Float parse(String scalingMaxRaw, String cpuinfoMaxRaw) {
        if (scalingMaxRaw == null || cpuinfoMaxRaw == null) return null;
        try {
            long scaling = Long.parseLong(scalingMaxRaw.trim());
            long nominal = Long.parseLong(cpuinfoMaxRaw.trim());
            if (scaling <= 0 || nominal <= 0) return null;
            return Math.min(1f, (float) scaling / (float) nominal);
        } catch (NumberFormatException error) {
            return null;
        }
    }
}
