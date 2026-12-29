package dev.pideck.app.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Process-wide ISA features, independent of the current Android scheduling cpuset. */
final class ArmCapabilities {
    // Linux arm64 UAPI asm/hwcap.h. The application only ships arm64-v8a binaries.
    private static final long HWCAP_ASIMDDP = 1L << 20;
    private static final long HWCAP_ASIMDHP = 1L << 10;
    private static final long HWCAP2_I8MM = 1L << 13;

    final boolean dotProd;
    final boolean fp16;
    final boolean i8mm;

    private ArmCapabilities(boolean dotProd, boolean fp16, boolean i8mm) {
        this.dotProd = dotProd;
        this.fp16 = fp16;
        this.i8mm = i8mm;
    }

    private static class Holder {
        static final ArmCapabilities CURRENT = detect();
    }

    static ArmCapabilities current() { return Holder.CURRENT; }

    String missingDotFp16() {
        if (dotProd) return fp16 ? "" : "FP16";
        return fp16 ? "DotProd" : "DotProd + FP16";
    }

    private static ArmCapabilities detect() {
        String arch = System.getProperty("os.arch", "");
        if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            try {
                ArmCapabilities value = fromAuxv(Files.readAllBytes(Paths.get("/proc/self/auxv")));
                if (value != null) return value;
            } catch (IOException | SecurityException ignored) {
                // The procfs permission policy varies across Android releases and vendors.
            }
        }
        return fromCpuInfo(CpuProfile.read(Paths.get("/proc/cpuinfo")));
    }

    /** Elf64_auxv_t entries are pairs of 64-bit words, terminated by AT_NULL. */
    static ArmCapabilities fromAuxv(byte[] data) {
        ByteBuffer bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        long hwcap = 0, hwcap2 = 0;
        boolean found = false;
        while (bytes.remaining() >= 16) {
            long key = bytes.getLong();
            long value = bytes.getLong();
            if (key == 0) {
                if (!found) return null;
                return new ArmCapabilities((hwcap & HWCAP_ASIMDDP) != 0,
                        (hwcap & HWCAP_ASIMDHP) != 0, (hwcap2 & HWCAP2_I8MM) != 0);
            }
            if (key == 16) { // AT_HWCAP
                hwcap = value;
                found = true;
            }
            if (key == 26) hwcap2 = value; // AT_HWCAP2
        }
        return null;
    }

    /** Require each feature in every reported feature set on heterogeneous devices. */
    static ArmCapabilities fromCpuInfo(String cpuInfo) {
        boolean found = false, dot = true, half = true, matrix = true;
        if (cpuInfo != null) {
            for (String line : cpuInfo.split("\n")) {
                int colon = line.indexOf(':');
                if (colon < 0 || !"features".equalsIgnoreCase(line.substring(0, colon).trim())) continue;
                List<String> flags = Arrays.asList(line.substring(colon + 1).trim()
                        .toLowerCase(Locale.ROOT).split("\\s+"));
                dot &= flags.contains("asimddp");
                half &= flags.contains("asimdhp");
                matrix &= flags.contains("i8mm");
                found = true;
            }
        }
        return new ArmCapabilities(found && dot, found && half, found && matrix);
    }
}
