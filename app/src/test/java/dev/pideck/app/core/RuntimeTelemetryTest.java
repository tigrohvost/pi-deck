package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class RuntimeTelemetryTest {
    private final RuntimeTelemetry.SpeedTracker tracker = new RuntimeTelemetry.SpeedTracker();

    @Before
    public void begin() {
        tracker.setActive(true, 1_000L);
    }

    @After
    public void clear() {
        ServerProgress.reset();
    }

    private RuntimeTelemetry.Sample sample(long now) {
        return tracker.sample(now, 100, 200, 38.0);
    }

    @Test
    public void reasoningReplacesPrefillBeforeAnyVisibleTextAndYieldsToEngineDecode() throws Exception {
        TurnClock clock = new TurnClock();
        clock.begin(1_000L);
        assertTrue(Double.isNaN(sample(1_100L).speed()));
        ServerProgress.publish(ServerProgress.parse(
                "[chat:prefill] 512/2048 (25%) | 54.6 tok/s | 9.4s elapsed", 10_400L));
        assertTrue(sample(11_000L).prompt());
        assertEquals(54.6, sample(11_000L).speed(), 0.001);

        assertTrue(clock.hiddenOutput(12_000L,
                new JSONObject().put("hiddenChars", 38).put("decodeDurationMs", 1_000)));
        assertTrue(clock.awaitingFirstOutput());
        assertTrue(clock.rateDue(12_000L));
        tracker.record(clock.speed(12_000L), 12_000L);
        RuntimeTelemetry.Sample estimate = sample(12_100L);
        assertTrue(estimate.estimated());
        assertFalse(estimate.prompt());
        assertEquals(10.0, estimate.speed(), 0.001);

        ServerProgress.publish(ServerProgress.parse(
                "[chat:live] gen=31 tok | avg=7.8 tok/s | cur=8.5 tok/s", 13_000L));
        tracker.record(GenerationSpeed.fromStreaming(76L, 2_000L), 14_000L);
        assertFalse(sample(14_100L).estimated());
        assertEquals(8.5, sample(14_100L).speed(), 0.001);
        assertTrue(Double.isNaN(sample(21_001L).speed()));
    }

    @Test
    public void toolAndNewTurnCannotInheritStreamOrServerReadings() {
        tracker.record(GenerationSpeed.fromStreaming(38L, 1_000L), 2_000L);
        tracker.setComputing(false, 2_100L);
        tracker.record(GenerationSpeed.fromStreaming(76L, 1_000L), 2_200L);
        assertEquals(0, sample(2_300L).speed(), 0);
        ServerProgress.publish(ServerProgress.parse("n_decoded = 31, tg = 8.5 t/s", 2_400L));
        tracker.setComputing(true, 2_400L);
        assertTrue(Double.isNaN(sample(2_500L).speed()));
        tracker.record(GenerationSpeed.fromStreaming(38L, 1_000L), 3_000L);
        tracker.setActive(true, 3_100L);
        assertEquals(10.0, sample(3_200L).speed(), 0.001);
        tracker.setActive(false, 3_300L);
        assertEquals(0, sample(3_400L).speed(), 0);
        tracker.setActive(true, 3_500L);
        assertTrue(Double.isNaN(sample(3_600L).speed()));
    }

    @Test
    public void aNewerPromptSupersedesTheEstimateAndOldReadingsExpire() {
        tracker.record(GenerationSpeed.fromStreaming(38L, 1_000L), 2_000L);
        assertTrue(sample(8_000L).estimated());
        assertTrue(Double.isNaN(sample(8_001L).speed()));
        tracker.record(GenerationSpeed.fromStreaming(38L, 1_000L), 9_000L);
        ServerProgress.publish(ServerProgress.parse(
                "[chat:prefill] 5/10 (50.0%) | 25.0 tok/s | 0.2s elapsed", 9_100L));
        assertTrue(sample(9_200L).prompt());
        assertFalse(sample(9_200L).estimated());
        assertTrue(Double.isNaN(sample(21_101L).speed()));
    }
}
