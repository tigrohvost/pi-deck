package dev.pideck.app.core;

import org.junit.Test;

import static dev.pideck.app.core.MemoryPressurePolicy.Action.*;
import static org.junit.Assert.*;

public class ResidentMemoryWatchTest {
    @Test public void coldAndTransientSamplesDoNotStopAProcess() {
        ResidentMemoryWatch watch = new ResidentMemoryWatch();
        for (int i = 0; i < 8; i++) {
            assertEquals(NONE, watch.observe(i * 5000L, false, false, true, 10, 20));
        }
        assertEquals(NONE, watch.observe(40000, true, false, true, 10, 20));
        assertEquals(NONE, watch.observe(45000, true, false, true, 10, 20));
        assertEquals(NONE, watch.observe(50000, true, false, false, 30, 20));
        assertEquals(NONE, watch.observe(55000, true, false, false, 10, 20));
        assertFalse(watch.hadPressure());
    }

    @Test public void confirmedPressureWarnsDuringTurnAndOnlyStopsAfterFreshIdleSamples() {
        ResidentMemoryWatch watch = new ResidentMemoryWatch();
        assertEquals(NONE, watch.observe(5000, true, true, true, 30, 20));
        assertEquals(NONE, watch.observe(10000, true, true, true, 30, 20));
        assertEquals(WARN_ACTIVE_TURN, watch.observe(15000, true, true, true, 30, 20));
        assertTrue(watch.hadPressure());
        assertEquals(NONE, watch.observe(20000, true, true, true, 30, 20));
        watch.resetStreak();
        assertEquals(NONE, watch.observe(25000, true, false, false, 20, 20));
        assertEquals(NONE, watch.observe(30000, true, false, false, 19, 20));
        assertEquals(STOP_IDLE_CORE, watch.observe(35000, true, false, false, 18, 20));
    }

    @Test public void missingDataAndSchedulingGapsBreakConfirmation() {
        ResidentMemoryWatch watch = new ResidentMemoryWatch();
        for (long ms : new long[]{1000, 6000, 56000, 56001, 61000}) {
            assertEquals(NONE, watch.observe(ms, true, false, true, 0, 0));
        }
        assertEquals(NONE, watch.observe(66000, true, false, false, 0, 0));
        assertEquals(NONE, watch.observe(71000, true, false, true, 10, 20));
        assertFalse(watch.hadPressure());
    }
}
