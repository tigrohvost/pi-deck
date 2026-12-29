package dev.pideck.app.core;

/** A fresh run of low-memory samples is required after both startup and each active turn. */
final class ResidentMemoryWatch {
    static final long INTERVAL_MS = 5_000L;
    private static final int REQUIRED = 3;
    private int consecutive;
    private long previousMs;
    private boolean hadPressure;

    boolean hadPressure() {
        return hadPressure;
    }

    void confirmPressure() {
        hadPressure = true;
    }

    void resetStreak() {
        consecutive = 0;
    }

    MemoryPressurePolicy.Action observe(long timeMs, boolean ready, boolean active,
                                        boolean lowMemory, long available, long threshold) {
        boolean low = lowMemory || (available > 0 && threshold > 0 && available <= threshold);
        if (!ready || !low) {
            resetStreak();
            return MemoryPressurePolicy.Action.NONE;
        }
        // Do not count a queued burst after sleep or long main-thread stalls.
        if (timeMs - previousMs > 2 * INTERVAL_MS) resetStreak();
        if (consecutive > 0 && timeMs - previousMs < INTERVAL_MS / 2) {
            return MemoryPressurePolicy.Action.NONE;
        }
        previousMs = timeMs;
        if (++consecutive != REQUIRED) return MemoryPressurePolicy.Action.NONE;
        hadPressure = true;
        return active ? MemoryPressurePolicy.Action.WARN_ACTIVE_TURN
                : MemoryPressurePolicy.Action.STOP_IDLE_CORE;
    }
}
