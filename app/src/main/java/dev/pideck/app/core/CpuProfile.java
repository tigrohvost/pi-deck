package dev.pideck.app.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** CPU affinity snapshot for a single server launch. Android can change its cpuset at any time. */
public final class CpuProfile {
    public static final int MAX_DECODE_THREADS = 5;
    public static final int MAX_BATCH_THREADS = 8;
    private static final int MASK_BITS = 512; // GGML_MAX_N_THREADS in b13159
    static final Path CPU_ROOT = Paths.get("/sys/devices/system/cpu");

    public final boolean strictAffinity;
    public final int decodeThreads;
    public final int batchThreads;
    // Human-readable lists for diagnostics and the external server metadata contract.
    public final String decodeCpuSet;
    public final String batchCpuSet;
    final String decodeMask;
    final String batchMask;

    private final int[] ranked;
    private final String topology;
    private final boolean singlePool;

    private CpuProfile(int[] ranked, int decode, int batch, String topology, boolean singlePool) {
        this.ranked = ranked;
        this.topology = topology;
        this.singlePool = singlePool;
        strictAffinity = ranked != null && !singlePool;
        decodeThreads = decode;
        batchThreads = singlePool ? decode : batch;
        BigInteger decodeBits = firstCpus(ranked, decodeThreads);
        BigInteger batchBits = firstCpus(ranked, batchThreads);
        decodeMask = ranked == null ? null : "0x" + decodeBits.toString(16);
        batchMask = ranked == null ? null : "0x" + batchBits.toString(16);
        decodeCpuSet = ranked == null ? "auto" : cpuList(decodeBits);
        batchCpuSet = ranked == null ? "auto" : cpuList(batchBits);
    }

    public static CpuProfile detect() {
        return detect(CPU_ROOT, processStatus(), Runtime.getRuntime().availableProcessors());
    }

    static CpuProfile detect(Path root, String status, int processors) {
        BitSet allowed = allowedCpus(status);
        BitSet online = parseCpuList(read(root.resolve("online")));
        if (allowed == null || online == null) {
            int count = Math.max(1, processors);
            if (allowed != null) count = Math.min(count, allowed.cardinality());
            if (online != null) count = Math.min(count, online.cardinality());
            return automatic(count);
        }
        allowed.and(online);
        if (allowed.isEmpty()) return automatic(1);

        long[] frequencies = new long[allowed.length()];
        long[] capacities = new long[allowed.length()];
        boolean allCapacities = true;
        for (int cpu = allowed.nextSetBit(0); cpu >= 0; cpu = allowed.nextSetBit(cpu + 1)) {
            Path dir = root.resolve("cpu" + cpu);
            capacities[cpu] = readPositive(dir.resolve("cpu_capacity"));
            if (capacities[cpu] == 0) allCapacities = false;
            Path policy = dir.resolve("cpufreq");
            frequencies[cpu] = readPositive(policy.resolve("cpuinfo_max_freq"));
            if (frequencies[cpu] == 0) {
                frequencies[cpu] = readPositive(policy.resolve("scaling_max_freq"));
            }
        }
        return select(allowed, frequencies, allCapacities ? capacities : null);
    }

    private static CpuProfile automatic(int count) {
        // Neither an unverified CPU number nor a zero mask is passed to llama.cpp.
        return new CpuProfile(null, Math.min(MAX_DECODE_THREADS, count),
                Math.min(MAX_BATCH_THREADS, count), "auto", false);
    }

    public String topology() {
        return topology;
    }

    /** Keep the fastest subset without changing the prompt pool for ordinary models. */
    public CpuProfile withDecodeThreads(int limit) {
        int count = Math.max(1, Math.min(decodeThreads, limit));
        return count == decodeThreads ? this
                : new CpuProfile(ranked, count, batchThreads, topology, singlePool);
    }

    /** K2 was measured with equal decode/batch pools and polling disabled. */
    public CpuProfile forModel(ModelSpec model) {
        return "k2horizon".equals(model.serverFlavor)
                ? new CpuProfile(ranked, decodeThreads, decodeThreads, topology, true)
                : this;
    }

    public static boolean hasDotProd() { return ArmCapabilities.current().dotProd; }
    public static boolean hasFp16() { return ArmCapabilities.current().fp16; }
    public static boolean hasI8mm() { return ArmCapabilities.current().i8mm; }
    public static boolean supportsDotFp16() { return hasDotProd() && hasFp16(); }
    public static boolean supportsI8mm() { return supportsDotFp16() && hasI8mm(); }
    static String missingDotFp16() { return ArmCapabilities.current().missingDotFp16(); }

    public static boolean supportsDotFp16(String cpuInfo) {
        ArmCapabilities caps = ArmCapabilities.fromCpuInfo(cpuInfo);
        return caps.dotProd && caps.fp16;
    }

    public static boolean supportsI8mm(String cpuInfo) {
        ArmCapabilities caps = ArmCapabilities.fromCpuInfo(cpuInfo);
        return caps.dotProd && caps.fp16 && caps.i8mm;
    }

    static CpuProfile fromMaxFrequencies(long[] maximumFrequencies) {
        if (maximumFrequencies == null || maximumFrequencies.length == 0) {
            throw new IllegalArgumentException("At least one CPU is required");
        }
        if (maximumFrequencies.length > MASK_BITS) return automatic(maximumFrequencies.length);
        BitSet all = new BitSet();
        all.set(0, maximumFrequencies.length);
        return select(all, maximumFrequencies, null);
    }

    private static CpuProfile select(BitSet active, long[] frequencies, long[] capacities) {
        Integer[] order = new Integer[active.cardinality()];
        Map<Long, BigInteger> groups = new LinkedHashMap<>();
        int next = 0;
        for (int cpu = active.nextSetBit(0); cpu >= 0; cpu = active.nextSetBit(cpu + 1)) {
            order[next++] = cpu;
            long khz = frequencies[cpu];
            groups.put(khz, groups.getOrDefault(khz, BigInteger.ZERO).setBit(cpu));
        }
        // CPU capacity, when consistently exported, compares different microarchitectures.
        Arrays.sort(order, Comparator.comparingLong((Integer cpu) -> capacities == null ? 0 : capacities[cpu])
                .thenComparingLong(cpu -> frequencies[cpu])
                .thenComparingInt(cpu -> cpu).reversed());
        int[] ranked = new int[Math.min(MAX_BATCH_THREADS, order.length)];
        for (int i = 0; i < ranked.length; i++) ranked[i] = order[i];
        List<String> clusters = new ArrayList<>();
        for (Map.Entry<Long, BigInteger> group : groups.entrySet()) {
            long khz = group.getKey();
            clusters.add("CPU " + cpuList(group.getValue())
                    + (khz > 0 ? " @ " + khz / 1000 + " MHz" : ""));
        }
        return new CpuProfile(ranked, Math.min(MAX_DECODE_THREADS, ranked.length),
                ranked.length, String.join(" · ", clusters), false);
    }

    static String processStatus() {
        String status = read(Paths.get("/proc/thread-self/status"));
        return status != null ? status : read(Paths.get("/proc/self/status"));
    }

    static BitSet allowedCpus(String status) {
        if (status == null) return null;
        for (String line : status.split("\n")) {
            if (line.startsWith("Cpus_allowed_list:")) return parseCpuList(line.substring(line.indexOf(':') + 1));
        }
        return null;
    }

    /** Kernel cpulist syntax. A partial or unrepresentable mask must never become a hard pin. */
    static BitSet parseCpuList(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        BitSet ids = new BitSet();
        try {
            for (String range : raw.trim().split(",", -1)) {
                if (!range.matches("[0-9]+(-[0-9]+)?")) return null;
                int dash = range.indexOf('-');
                int lo = Integer.parseInt(dash < 0 ? range : range.substring(0, dash));
                int hi = dash < 0 ? lo : Integer.parseInt(range.substring(dash + 1));
                if (lo > hi || hi >= MASK_BITS) return null;
                ids.set(lo, hi + 1);
            }
        } catch (NumberFormatException error) {
            return null;
        }
        return ids;
    }

    static String read(Path path) {
        try {
            return new String(Files.readAllBytes(path), StandardCharsets.US_ASCII);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static long readPositive(Path path) {
        String raw = read(path);
        if (raw == null) return 0;
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static BigInteger firstCpus(int[] ranked, int count) {
        BigInteger mask = BigInteger.ZERO;
        if (ranked != null) {
            for (int i = 0; i < count; i++) mask = mask.setBit(ranked[i]);
        }
        return mask;
    }

    private static String cpuList(BigInteger mask) {
        List<String> ranges = new ArrayList<>();
        for (int cpu = 0; cpu < mask.bitLength(); cpu++) {
            if (!mask.testBit(cpu)) continue;
            int first = cpu;
            while (mask.testBit(cpu + 1)) cpu++;
            ranges.add(cpu == first ? Integer.toString(cpu) : first + "-" + cpu);
        }
        return String.join(",", ranges);
    }

    @Override
    public String toString() {
        return "decode=" + decodeThreads + "@" + decodeCpuSet
                + ", batch=" + batchThreads + "@" + batchCpuSet;
    }
}
