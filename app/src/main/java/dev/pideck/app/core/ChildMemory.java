package dev.pideck.app.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Best-effort procfs readings for the Service's own child. No reflection or process enumeration. */
final class ChildMemory {
    private static final Pattern PID = Pattern.compile("\\bpid=([1-9][0-9]*)\\b");

    private ChildMemory() {}

    // Android's public Process API does not expose pid(). Check only the dedicated
    // launch thread's children while that thread exists. Some kernels omit this file.
    static long findPid(Process child, int launcherTid) {
        try {
            String children = read("/proc/self/task/" + launcherTid + "/children").trim();
            if (children.matches("[1-9][0-9]*")) return Long.parseLong(children);
        } catch (IOException | RuntimeException ignored) {
        }
        return pidHint(child.toString());
    }

    static long pidHint(String description) {
        Matcher match = PID.matcher(description);
        if (!match.find()) return -1L;
        try {
            return Long.parseLong(match.group(1));
        } catch (NumberFormatException invalid) {
            return -1L;
        }
    }

    static long peak(Process child, long pid, long parentPid) {
        if (pid <= 0 || !child.isAlive()) return 0L;
        try {
            long peak = parse(read("/proc/" + pid + "/status"), pid, parentPid);
            return child.isAlive() ? peak : 0L;
        } catch (IOException | RuntimeException unavailable) {
            return 0L;
        }
    }

    private static String read(String path) throws IOException {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.US_ASCII);
    }

    static long parse(String status, long pid, long parentPid) {
        boolean ownChild = false;
        boolean expectedPid = false;
        long peak = 0L;
        for (String line : status.split("\n")) {
            if (line.startsWith("PPid:")) {
                ownChild = Long.toString(parentPid).equals(line.substring(5).trim());
            } else if (line.startsWith("Pid:")) {
                expectedPid = Long.toString(pid).equals(line.substring(4).trim());
            } else if (line.startsWith("VmHWM:") || line.startsWith("VmRSS:")) {
                String field = line.substring(6).trim();
                if (!field.endsWith(" kB")) continue;
                try {
                    long kib = Long.parseLong(field.substring(0, field.length() - 3).trim());
                    if (kib > 0 && kib <= Long.MAX_VALUE / 1024L) peak = Math.max(peak, kib * 1024L);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return ownChild && expectedPid ? peak : 0L;
    }
}
