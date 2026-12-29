package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public final class TurnStatsTest {
    private final TurnClock clock = new TurnClock();
    private TurnStats.Recorder turn;

    @Before public void begin() {
        clock.begin(1_000);
        turn = new TurnStats.Recorder("op-1", "LFM3", clock);
    }

    private void sample(long now, double rate, boolean estimated, boolean prompt) {
        turn.sample(new RuntimeTelemetry.Sample(now, rate, estimated, 0, 0, Double.NaN, prompt));
    }

    @Test public void firstFragmentAndVisibleTextRemainDistinctAcrossToolRestarts() throws Exception {
        assertTrue(clock.hiddenOutput(5_000, new JSONObject().put("hiddenChars", 380)
                .put("decodeDurationMs", 3000)));
        assertTrue(clock.hasHiddenOutput());
        assertFalse(clock.output(5_500, 0));
        assertEquals(-1, turn.snapshot(5_500, null).firstVisibleMs());
        clock.restartOutput(6_000);
        assertFalse(clock.hasHiddenOutput());
        clock.output(9_000, 8);
        clock.restartOutput(10_000);
        clock.output(11_000, 6);
        TurnStats stats = turn.snapshot(12_000, null);
        assertEquals(4_000, stats.firstFragmentMs());
        assertEquals(8_000, stats.firstVisibleMs());
        assertEquals(11_000, stats.elapsedMs());
        clock.begin(13_000);
        assertNull(turn.snapshot(13_100, null));
        assertEquals(-1, clock.firstFragmentMs());
        assertEquals(-1, clock.firstVisibleMs());
    }

    @Test public void directVisibleTextSetsBothTimingsAndMissingDataStaysMissing() {
        TurnStats empty = TurnStats.parse(turn.snapshot(3_000, null).encode());
        assertNotNull(empty);
        assertNull(empty.result());
        assertEquals(-1L, empty.firstFragmentMs());
        assertEquals(-1L, empty.firstVisibleMs());
        clock.output(3_001, 2);
        assertEquals(2_001L, clock.firstFragmentMs());
        assertEquals(clock.firstFragmentMs(), clock.firstVisibleMs());
        clock.end();
        assertNull(turn.snapshot(4_000, null));
    }

    @Test public void overlappingToolsCountOnlyOnceTowardsTimeAndBreakTheCurves() {
        sample(2_000, 19, true, false);
        turn.tool("secret-call", true, 2_100);
        turn.tool("secret-call", true, 2_300);
        turn.tool("other", true, 2_400);
        turn.tool("missing-id", false, 2_500);
        sample(2_600, 99, true, false);
        turn.tool("other", false, 2_700);
        assertEquals(700, turn.snapshot(2_800, null).toolMs());
        turn.tool("secret-call", false, 2_900);
        sample(4_000, 7, false, false);
        TurnStats stats = turn.snapshot(5_000, null);
        assertEquals(2, stats.toolCalls());
        assertEquals(800, stats.toolMs());
        assertEquals(3, stats.points().size());
        assertEquals(TurnStats.Kind.TOOL, stats.points().get(1).kind());
        assertFalse(stats.encode().contains("secret-call"));
        assertFalse(stats.encode().contains("op-1"));
    }

    @Test public void legacyToolsWithoutIdsAndGapsNeverCreateSpeedSamples() {
        turn.tool("", true, 2_000);
        turn.tool(null, true, 2_100);
        turn.tool(null, false, 2_300);
        turn.tool("", false, 2_800);
        turn.tool("", false, 2_900);
        sample(3_000, Double.NaN, false, false);
        sample(4_000, 0, false, false);
        TurnStats stats = turn.snapshot(5_000, null);
        assertEquals(2, stats.toolCalls());
        assertEquals(800, stats.toolMs());
        for (TurnStats.Point p : stats.points()) {
            assertFalse(p.matches(true));
            assertFalse(p.matches(false));
        }
    }

    @Test public void replayRetainsSeparateScalesAndProviderTotalWithoutMixingEstimates() {
        sample(500, 122, false, true); // prior task
        sample(2_000, 96.7, false, true);
        sample(4_000, 26.312, true, false);
        sample(6_000, 20.43, false, false);
        String json = turn.snapshot(7_000, GenerationSpeed.exact(21.6, 388)).encode();
        TurnStats result = TurnStats.parse(json);
        assertNotNull(result);
        assertEquals("LFM3", TurnStats.modelName(json));
        assertEquals(3, result.points().size());
        assertTrue(result.points().get(0).matches(true));
        assertFalse(result.points().get(0).matches(false));
        assertTrue(result.points().get(1).matches(false));
        assertFalse(result.points().get(1).matches(true));
        assertEquals(TurnStats.Kind.ESTIMATE, result.points().get(1).kind());
        assertEquals(26.31, result.points().get(1).rate(), 0.001);
        assertEquals(TurnStats.Kind.DECODE, result.points().get(2).kind());
        assertFalse(result.result().estimated);
        assertEquals(388, result.result().outputTokens);
        assertEquals(21.6, result.result().tokensPerSecond, 0);
    }

    @Test public void twoMinuteWindowUsesRelativeTimeAndNeverExceedsTranscriptBudget() {
        for (int i = 0; i <= 200; i++) sample(1_000 + i * 2_000L, 99_999.99, true, false);
        String json = turn.snapshot(401_000, GenerationSpeed.fromStreaming(1000, 3000)).encode();
        assertTrue(json.length() < 4096);
        TurnStats stats = TurnStats.parse(json);
        assertNotNull(stats);
        assertTrue(stats.result().estimated);
        assertEquals(61, stats.points().size());
        assertEquals(280_000, stats.points().get(0).offsetMs());
        assertEquals(400_000, stats.points().get(60).offsetMs());
        assertTrue(turn.snapshot(522_000, null).points().isEmpty());
    }

    @Test public void longAnswerKeepsThePrefillReadingWhenTheChartHasScrolledPastIt() {
        sample(2_000, 97, false, true);
        sample(140_000, 7, true, false);
        TurnStats stats = TurnStats.parse(turn.snapshot(141_000, null).encode());
        assertNotNull(stats);
        assertEquals(1, stats.points().size());
        assertEquals(1_000L, stats.lastPrefill().offsetMs());
        assertEquals(97, stats.lastPrefill().rate(), 0.001);
        assertEquals(7, stats.lastDecode().rate(), 0.001);
    }

    @Test public void corruptedOrUnsupportedSnapshotsDoNotBecomeReadings() throws Exception {
        sample(2_000, 8, false, false);
        JSONObject raw = new JSONObject(turn.snapshot(3_000, null).encode());
        assertNull(TurnStats.parse(raw.put("tools", -1).toString()));
        assertNull(TurnStats.parse(raw.put("tools", 0).put("visible", 3000).toString()));
        assertNull(TurnStats.parse(raw.put("visible", -1).put("v", 42).toString()));
        raw.put("v", 1).getJSONArray("points").getJSONArray(0).put(1, "FICTION");
        assertNull(TurnStats.parse(raw.toString()));
        assertNull(TurnStats.parse(""));
        assertNull(TurnStats.parse(null));
        assertEquals("", TurnStats.modelName("{"));
    }
}
