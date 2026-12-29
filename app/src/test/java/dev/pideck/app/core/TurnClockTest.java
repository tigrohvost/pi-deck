package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class TurnClockTest {
    @Test
    public void elapsedTimeRunsUntilTheFirstOutput() {
        TurnClock clock = new TurnClock();
        assertFalse(clock.running());
        clock.begin(10_000L);
        assertTrue(clock.awaitingFirstOutput());
        assertEquals(65L, clock.elapsedSeconds(75_000L));
        assertTrue(clock.output(80_000L, 5));
        assertFalse("only the first output starts the rate", clock.output(80_100L, 5));
        assertFalse(clock.awaitingFirstOutput());
        clock.end();
        assertFalse(clock.running());
        assertEquals(0L, clock.elapsedSeconds(90_000L));
    }

    @Test
    public void theLiveRateIsThrottledAndRestartsAfterATool() {
        TurnClock clock = new TurnClock();
        clock.begin(500L);
        clock.output(1_000L, 40);
        assertFalse("too soon after the first token", clock.rateDue(1_100L));
        assertTrue(clock.rateDue(1_300L));
        assertFalse("redrawn at most every 750 ms", clock.rateDue(1_600L));
        clock.output(1_900L, 400);
        assertTrue(clock.rateDue(2_100L));
        assertNotNull(clock.speed(2_100L));
        clock.restartOutput(3_000L);
        assertTrue(clock.awaitingFirstOutput());
        assertFalse(clock.rateDue(3_500L));
    }

    @Test
    public void hiddenAndVisibleOutputShareOneRateButOnlyTextStartsWriting() throws Exception {
        TurnClock clock = new TurnClock();
        clock.begin(1000);
        assertFalse(clock.rateDue(60_000)); // A long prompt is not decode time.
        assertTrue(clock.hiddenOutput(60_000, new JSONObject()
                .put("hiddenChars", 4).put("decodeDurationMs", 0)));
        assertFalse(clock.rateDue(60_100));
        JSONObject counters = new JSONObject().put("hiddenChars", 380).put("decodeDurationMs", 5000);
        assertTrue(clock.hiddenOutput(65_200, counters)); // Includes 200 ms of polling delay.
        assertTrue(clock.awaitingFirstOutput());
        assertTrue(clock.rateDue(65_200));
        assertEquals(20, clock.speed(65_200).tokensPerSecond, 0.001);
        assertTrue(clock.speed(65_200).estimated);
        assertFalse(clock.hiddenOutput(65_300, counters));
        assertFalse(clock.output(65_300, 0));
        assertTrue(clock.output(66_200, 76));
        assertFalse(clock.awaitingFirstOutput());
        assertTrue(clock.rateDue(66_200));
        assertEquals(120, clock.speed(66_200).outputTokens);
        assertEquals(20, clock.speed(66_200).tokensPerSecond, 0.001);
        assertFalse(clock.output(66_210, 10));
        clock.restartOutput(80_000);
        assertTrue(clock.awaitingFirstOutput());
        assertFalse(clock.rateDue(81_000));
        assertTrue(clock.hiddenOutput(82_000, new JSONObject()
                .put("hiddenChars", 38).put("decodeDurationMs", 1000)));
        assertEquals(10, clock.speed(82_000).tokensPerSecond, 0.001);
        clock.end();
        assertFalse(clock.rateDue(83_000));
        clock.begin(90_000);
        assertTrue(clock.output(91_000, 19));
        assertEquals(5, clock.speed(92_000).tokensPerSecond, 0.001);
    }

    @Test
    public void invalidOrUnrelatedDiagnosticsDoNotStartDecode() throws Exception {
        TurnClock clock = new TurnClock();
        clock.begin(1000);
        assertFalse(clock.hiddenOutput(2000, new JSONObject().put("prefill", new JSONObject())));
        for (Object count : new Object[]{0, -1, 100_000_001, 1.5, "500", true}) {
            assertFalse(clock.hiddenOutput(2000, new JSONObject()
                    .put("hiddenChars", count).put("decodeDurationMs", 1000)));
        }
        for (Object duration : new Object[]{-1, 3_600_001, 1.5, "500", false}) {
            assertFalse(clock.hiddenOutput(2000, new JSONObject()
                    .put("hiddenChars", 500).put("decodeDurationMs", duration)));
        }
        assertFalse(clock.rateDue(3000));
        assertTrue(clock.awaitingFirstOutput());
    }

    @Test
    public void elapsedIsFormattedAsMinutesAndSeconds() {
        assertEquals("01:05", TurnClock.formatElapsed(65L));
        assertEquals("99:59", TurnClock.formatElapsed(99L * 60L + 59L + 3_600L * 5L));
    }
}
