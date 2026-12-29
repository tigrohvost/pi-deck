package dev.pideck.app.core;

import android.content.SharedPreferences;

/** Observations are specific to the weights, engine revision and actual launch window. */
final class ModelMemory {
    private static final long RESERVE = 512L * 1_048_576L;
    private final String key;
    private final String pressureKey;
    private final int window;

    ModelMemory(String modelId, String hash, String build, int window) {
        String profile = "model_memory_v1/" + modelId + "/" + hash + "/" + build + "/";
        this.key = profile + window;
        this.pressureKey = profile + "pressure_window";
        this.window = window;
    }

    ModelMemory(ModelSpec model) {
        this(model.id, model.sha256, model.nativeRuntimeBuild(), model.recommendedContext);
    }

    long peak(SharedPreferences prefs) {
        return read(prefs, key);
    }

    private static long read(SharedPreferences prefs, String name) {
        try {
            return Math.max(0L, prefs.getLong(name, 0L));
        } catch (ClassCastException invalid) {
            return 0L;
        }
    }

    /** A short turn can reveal a higher peak, but cannot establish that a full window fits. */
    void observe(SharedPreferences prefs, long peak, long availableAtStart,
                 boolean hadPressure, long completedTokens) {
        boolean updatePeak = peak > peak(prefs);
        // Pressure at 12K also rules out an untested 16K. A healthy 8K run
        // cannot clear this limit. A representative 12K or larger run can.
        long failedWindow = read(prefs, pressureKey);
        boolean clearPressure = failedWindow > 0 && window >= failedWindow && peak > 0 && !hadPressure
                && completedTokens >= window * 3L / 4L && completedTokens <= window;
        boolean newPressure = hadPressure && (failedWindow == 0 || window < failedWindow);
        if (!updatePeak && !newPressure && !clearPressure) return;
        SharedPreferences.Editor edit = prefs.edit();
        if (updatePeak) {
            edit.putLong(key, peak);
            edit.putLong(key + "/available", Math.max(0L, availableAtStart));
        }
        if (newPressure || clearPressure) edit.putLong(pressureKey, hadPressure ? window : 0L);
        edit.apply();
    }

    private boolean tooLarge(SharedPreferences prefs, long available) {
        long failedWindow = read(prefs, pressureKey);
        if (failedWindow > 0 && window >= failedWindow) return true;
        long measured = peak(prefs);
        if (measured == 0L || available <= 0L) return false;
        // RSS includes reclaimable mapped weights. Require a material drop from the
        // measured start as well as a small margin around the observed working set.
        long cold = read(prefs, key + "/available");
        return available - RESERVE < measured && (cold == 0L || available < cold - RESERVE);
    }

    /** Start at 16K. Only a known shortage justifies taking the next smaller step. */
    static int suggest(SharedPreferences prefs, long available) {
        int index = TarkhFiles.CONTEXTS.indexOf(TarkhFiles.DEFAULT_CONTEXT);
        while (index > 0) {
            int window = TarkhFiles.CONTEXTS.get(index);
            ModelMemory observation = new ModelMemory(
                    TarkhFiles.ID, TarkhFiles.MODEL_SHA, TarkhRuntime.BUILD, window);
            if (!observation.tooLarge(prefs, available)) return window;
            index--;
        }
        return TarkhFiles.CONTEXTS.get(0);
    }
}
