package dev.pideck.app.core;

import org.json.JSONObject;

import java.util.Locale;

/** Tracks decode time separately from the first visible text and the overall turn. */
public final class TurnClock {
    /** Too early a rate is noise from the first token's latency. */
    static final long FIRST_RATE_AFTER_MS = 250L;
    /** The live rate is redrawn at most this often. */
    static final long RATE_INTERVAL_MS = 750L;

    private long startedAtMs;
    private long firstDecodeAtMs;
    private long hiddenCharacters;
    private boolean visibleOutput;
    private long streamedCharacters;
    private long lastRateUpdateMs;

    public void begin(long nowMs) {
        startedAtMs = nowMs;
        restartOutput(nowMs);
    }

    public void end() {
        startedAtMs = 0L;
        restartOutput(0L);
    }

    /** Cumulative per-message counts survive batching. They never start the visible answer. */
    public boolean hiddenOutput(long nowMs, JSONObject payload) {
        Object count = payload.opt("hiddenChars");
        Object duration = payload.opt("decodeDurationMs");
        if (!(count instanceof Integer || count instanceof Long)
                || !(duration instanceof Integer || duration instanceof Long)) return false;
        long characters = ((Number) count).longValue();
        long elapsed = ((Number) duration).longValue();
        if (characters <= hiddenCharacters || characters > 100_000_000L
                || elapsed < 0 || elapsed > 3_600_000L) return false;
        hiddenCharacters = characters;
        // The bridge times generation before Android polls. A replayed batch can arrive at once.
        firstDecodeAtMs = nowMs - elapsed;
        return true;
    }

    /** Returns true only for the first visible fragment, even after a long reasoning block. */
    public boolean output(long nowMs, int characters) {
        if (characters <= 0) return false;
        boolean first = !visibleOutput;
        if (first && hiddenCharacters == 0L) firstDecodeAtMs = nowMs;
        visibleOutput = true;
        streamedCharacters += characters;
        return first;
    }

    /** A tool call or a discarded answer starts a fresh decode segment. */
    public void restartOutput(long nowMs) {
        firstDecodeAtMs = 0L;
        visibleOutput = false;
        hiddenCharacters = 0L;
        streamedCharacters = 0L;
        lastRateUpdateMs = nowMs;
    }

    public boolean running() {
        return startedAtMs > 0L;
    }

    /** The phase ticker stays visible during reasoning, independently of the graph. */
    public boolean awaitingFirstOutput() {
        return startedAtMs > 0L && !visibleOutput;
    }

    public long startedAtMs() {
        return startedAtMs;
    }

    public long elapsedSeconds(long nowMs) {
        return startedAtMs <= 0L ? 0L : Math.max(0L, (nowMs - startedAtMs) / 1_000L);
    }

    /** Whether a new live rate is due; consumes the slot when it is. */
    public boolean rateDue(long nowMs) {
        if ((!visibleOutput && hiddenCharacters == 0L)
                || nowMs - firstDecodeAtMs < FIRST_RATE_AFTER_MS
                || nowMs - lastRateUpdateMs < RATE_INTERVAL_MS) {
            return false;
        }
        lastRateUpdateMs = nowMs;
        return true;
    }

    public GenerationSpeed speed(long nowMs) {
        return GenerationSpeed.fromStreaming(streamedCharacters + hiddenCharacters, nowMs - firstDecodeAtMs);
    }

    public static String formatElapsed(long seconds) {
        long minutes = Math.min(99L, seconds / 60L);
        long remainder = seconds % 60L;
        return String.format(Locale.ROOT, "%02d:%02d", minutes, remainder);
    }
}
