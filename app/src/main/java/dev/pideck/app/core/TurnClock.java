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
    // Observation times for the entire request. Unlike firstDecodeAtMs these survive tool calls.
    private long firstFragmentMs;
    private long firstVisibleMs;
    private long hiddenCharacters;
    private boolean visibleOutput;
    private boolean preparingTool;
    private long streamedCharacters;
    private long lastRateUpdateMs;

    public void begin(long nowMs) {
        startedAtMs = nowMs;
        firstFragmentMs = firstVisibleMs = -1L;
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
        preparingTool = Boolean.TRUE.equals(payload.opt("toolArgs"));
        observeFragment(nowMs, false);
        // The bridge times generation before Android polls. A replayed batch can arrive at once.
        firstDecodeAtMs = nowMs - elapsed;
        return true;
    }

    /** Returns true only for the first visible fragment, even after a long reasoning block. */
    public boolean output(long nowMs, int characters) {
        if (characters <= 0) return false;
        observeFragment(nowMs, true);
        boolean first = !visibleOutput;
        if (first && hiddenCharacters == 0L) firstDecodeAtMs = nowMs;
        visibleOutput = true;
        streamedCharacters += characters;
        return first;
    }

    private void observeFragment(long nowMs, boolean visible) {
        if (!running() || nowMs < startedAtMs) return;
        if (firstFragmentMs < 0L) firstFragmentMs = nowMs - startedAtMs;
        if (visible && firstVisibleMs < 0L) firstVisibleMs = nowMs - startedAtMs;
    }

    long firstFragmentMs() { return running() ? firstFragmentMs : -1L; }
    long firstVisibleMs() { return running() ? firstVisibleMs : -1L; }

    /** A tool call or a discarded answer starts a fresh decode segment. */
    public void restartOutput(long nowMs) {
        firstDecodeAtMs = 0L;
        visibleOutput = false;
        hiddenCharacters = 0L;
        preparingTool = false;
        streamedCharacters = 0L;
        lastRateUpdateMs = nowMs;
    }

    public boolean running() {
        return startedAtMs > 0L;
    }

    public String hiddenPhase(UiLanguage language) {
        return preparingTool ? language.pick("Готовлю вызов", "Preparing tool")
                : language.pick("Модель рассуждает", "Reasoning");
    }

    public boolean hasHiddenOutput() {
        return hiddenCharacters > 0;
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
