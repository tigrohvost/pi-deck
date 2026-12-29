package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

public class ThermalHeadroomTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void readsOnlyOnlineAllowedPoliciesAndSurvivesHiddenFiles() throws Exception {
        Path root = temporary.getRoot().toPath();
        writeFixture(root.resolve("online"), "0-2,5,8");
        for (int cpu : new int[] {0, 1, 3, 5, 8}) {
            Path policy = Files.createDirectories(root.resolve("cpu" + cpu + "/cpufreq"));
            writeFixture(policy.resolve("cpuinfo_max_freq"), "1000");
            writeFixture(policy.resolve("scaling_max_freq"), switch (cpu) {
                case 1 -> "940";
                case 5 -> "770";
                case 8 -> "unknown";
                default -> "200";
            });
            if (cpu == 1) writeFixture(policy.resolve("affected_cpus"), "1 2\n");
        }
        assertEquals(0.77f, ThermalHeadroom.read(root, "Cpus_allowed_list: 1-5,8"), 0.001f);
        assertEquals(0.94f, ThermalHeadroom.read(root, "Cpus_allowed_list: 1-3,8"), 0.001f);
        assertNull(ThermalHeadroom.read(root, "Cpus_allowed_list: 3,8"));
        assertEquals(0.20f, ThermalHeadroom.read(root, null), 0.001f);
    }

    @Test
    public void statusAndClockUseHysteresisEvenWhenSysfsIsUnavailable() {
        assertEquals(true, ThermalHeadroom.shouldPace(null, true, 2));
        assertEquals(false, ThermalHeadroom.shouldPace(0.5f, false, 4));
        assertEquals(false, ThermalHeadroom.shouldPace(0.85f, true, 1));
        assertEquals(false, ThermalHeadroom.recovered(0.94f, 0));
        assertEquals(true, ThermalHeadroom.recovered(0.95f, 1));
        assertEquals(false, ThermalHeadroom.recovered(1f, 2));
        assertEquals(false, ThermalHeadroom.recovered(null, 4));
        assertEquals(true, ThermalHeadroom.recovered(null, 0));
    }


    @Test
    public void parsesFractionOfNominalClock() {
        assertEquals(0.55f, ThermalHeadroom.parse("1848000\n", "3360000\n"), 0.001f);
        assertEquals(1.0f, ThermalHeadroom.parse("3360000", "3360000"), 0.001f);
    }

    @Test
    public void pacingTriggersOnlyWhenEnabledAndThrottled() {
        assertEquals(false, ThermalHeadroom.shouldPace(null, true));
        assertEquals(false, ThermalHeadroom.shouldPace(0.5f, false));
        assertEquals(false, ThermalHeadroom.shouldPace(0.9f, true));
        assertEquals(true, ThermalHeadroom.shouldPace(0.84f, true));
    }

    @Test
    public void refusesGarbageFailClosed() {
        assertNull(ThermalHeadroom.parse("", "3360000"));
        assertNull(ThermalHeadroom.parse("abc", "3360000"));
        assertNull(ThermalHeadroom.parse("1848000", "0"));
        assertNull(ThermalHeadroom.parse(null, null));
    }
    private static void writeFixture(java.nio.file.Path path, String value) throws java.io.IOException {
        Files.write(path, value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
