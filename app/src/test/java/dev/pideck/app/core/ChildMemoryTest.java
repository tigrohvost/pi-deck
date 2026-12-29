package dev.pideck.app.core;

import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class ChildMemoryTest {
    @Test public void useKernelHighWaterMarkOrResidentSampleOfThisChildOnly() {
        String header = "Name:\tserver\nPid:\t46\nPPid:\t41\n";
        String sample = header + "VmSize: 20000000 kB\nVmHWM: 9000000 kB\nVmRSS: 7500000 kB\n";
        assertEquals(9_000_000L * 1024L, ChildMemory.parse(sample, 46, 41));
        assertEquals(0L, ChildMemory.parse(sample, 40, 41));
        assertEquals(0L, ChildMemory.parse(sample, 46, 40));
        assertEquals(42 * 1024L, ChildMemory.parse(header + "VmRSS: 42 kB", 46, 41));
        assertEquals(0L, ChildMemory.parse(header + "VmRSS: 4000 B\nVmHWM: -1 kB", 46, 41));
        assertEquals(0L, ChildMemory.parse(header + "VmRSS: 9223372036854775807 kB", 46, 41));
    }

    @Test public void unknownProcessDescriptionsCannotIdentifyAChild() {
        assertEquals(123L, ChildMemory.pidHint("Process[pid=123, hasExited=false]"));
        assertEquals(-1L, ChildMemory.pidHint("Process@7172199"));
        assertEquals(-1L, ChildMemory.pidHint("Process[ppid=123]"));
        assertEquals(-1L, ChildMemory.pidHint("Process[pid=999999999999999999999]"));
    }

    @Test public void realChildReportsItsOwnPeakUntilExit() throws Exception {
        Assume.assumeTrue(Files.isReadable(Path.of("/proc/self/status"))
                && Files.isExecutable(Path.of("/bin/sleep")));
        Process child = new ProcessBuilder("/bin/sleep", "10").start();
        long pid = ChildMemory.findPid(child, -1);
        long parent = Long.parseLong(Files.readSymbolicLink(Path.of("/proc/self")).toString());
        try {
            assertTrue(pid > 0);
            assertTrue(ChildMemory.peak(child, pid, parent) > 0L);
        } finally {
            child.destroyForcibly().waitFor();
        }
        assertEquals(0L, ChildMemory.peak(child, pid, parent));
    }
}
