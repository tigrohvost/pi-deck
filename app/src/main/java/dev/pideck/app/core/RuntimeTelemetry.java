package dev.pideck.app.core;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Application-owned bounded history; the native foreground service keeps it alive in background. */
public final class RuntimeTelemetry {
    public record Sample(long timeMs, double speed, boolean estimated,
                         long usedRam, long totalRam, double batteryCelsius, boolean prompt) { }
    public interface Listener { void onSample(Sample sample); }
    // Only the Application context is retained; Activity observers detach in onStop.
    @android.annotation.SuppressLint("StaticFieldLeak")
    private static RuntimeTelemetry instance;

    public static synchronized RuntimeTelemetry get(Context context) {
        if (instance == null) instance = new RuntimeTelemetry(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Listener> listeners = new LinkedHashSet<>();
    private final ArrayDeque<Sample> history = new ArrayDeque<>();
    private boolean coreRunning;
    private final SpeedTracker speed = new SpeedTracker();
    private boolean scheduled;
    private TurnStats.Recorder turn;
    private TurnStats lastTurn;
    private long batterySampleMs;
    private double batteryCelsius = Double.NaN;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!coreRunning && listeners.isEmpty()) {
                scheduled = false;
                return;
            }
            Sample sample = readSample();
            if (turn != null) turn.sample(sample);
            if (history.size() == TurnStats.MAX_POINTS) history.removeFirst();
            history.addLast(sample);
            for (Listener listener : List.copyOf(listeners)) listener.onSample(sample);
            if (coreRunning || !listeners.isEmpty()) handler.postDelayed(this, 2_000L);
            else scheduled = false;
        }
    };

    // All lifecycle and observation calls are made on the main thread.
    RuntimeTelemetry(Context context) { this.context = context; }

    public void observe(Listener listener) {
        if (!listeners.add(listener)) return;
        for (Sample sample : history) listener.onSample(sample);
        updateSchedule();
    }

    public void removeObserver(Listener listener) {
        listeners.remove(listener);
        updateSchedule();
    }

    public List<Sample> history() { return List.copyOf(history); }

    public void beginTurn(String operationId, String model, TurnClock clock) {
        lastTurn = null;
        turn = new TurnStats.Recorder(operationId, model, clock);
    }

    public void toolEvent(String operationId, String callId, boolean started) {
        if (turn != null && turn.operation.equals(operationId)) {
            turn.tool(callId, started, SystemClock.uptimeMillis());
        }
    }

    /** The snapshot never crosses task boundaries, including delayed completions and replays. */
    public String finishTurn(String operationId, GenerationSpeed result) {
        if (turn == null || !turn.operation.equals(operationId)) return "";
        lastTurn = turn.snapshot(SystemClock.uptimeMillis(), result);
        turn = null;
        return lastTurn == null ? "" : lastTurn.encode();
    }

    public TurnStats currentTurn() {
        return turn == null ? lastTurn : turn.snapshot(SystemClock.uptimeMillis(), null);
    }

    public void setCoreRunning(boolean running) {
        coreRunning = running;
        if (!running) setInferenceActive(false);
        updateSchedule();
    }

    public void setInferenceActive(boolean active) {
        speed.setActive(active, SystemClock.uptimeMillis());
    }

    public void setModelComputing(boolean computing) {
        speed.setComputing(computing, SystemClock.uptimeMillis());
    }

    public void recordStreamingSpeed(GenerationSpeed reading) {
        speed.record(reading, SystemClock.uptimeMillis());
    }

    private void updateSchedule() {
        if (!coreRunning && listeners.isEmpty()) {
            handler.removeCallbacks(tick);
            scheduled = false;
        } else if (!scheduled) {
            scheduled = true;
            handler.post(tick);
        }
    }

    private Sample readSample() {
        long now = SystemClock.uptimeMillis();
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        if (batterySampleMs == 0 || now - batterySampleMs >= 10_000L) {
            batterySampleMs = now;
            try {
                Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int tenths = battery == null ? Integer.MIN_VALUE
                        : battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                batteryCelsius = tenths >= -400 && tenths <= 1000 ? tenths / 10d : Double.NaN;
            } catch (SecurityException unavailable) {
                batteryCelsius = Double.NaN;
            }
        }
        return speed.sample(now, Math.max(0L, memory.totalMem - memory.availMem),
                memory.totalMem, batteryCelsius);
    }

    /** A tool pauses decoding without ending the turn. A new phase needs fresh observations. */
    static final class SpeedTracker {
        private boolean active;
        private boolean computing = true;
        private long phaseStart;
        private long streamedAt;
        private GenerationSpeed streamed;

        void setActive(boolean active, long now) {
            if (this.active == active) return;
            this.active = active;
            reset(now);
        }

        void setComputing(boolean computing, long now) {
            if (this.computing == computing) return;
            this.computing = computing;
            reset(now);
        }

        private void reset(long now) {
            phaseStart = now;
            streamed = null;
            ServerProgress.reset();
        }

        void record(GenerationSpeed reading, long now) {
            if (!active || !computing) return;
            streamed = reading;
            streamedAt = now;
        }

        Sample sample(long now, long usedRam, long totalRam, double batteryCelsius) {
            double rate = 0;
            boolean estimated = false;
            boolean prompt = false;
            if (active && computing) {
                // Engine decode covers both private and visible output. A newer stream estimate
                // supersedes a prompt reading, but a later prompt invalidates that estimate.
                ServerProgress progress = ServerProgress.latestSince(Math.max(phaseStart, now - 12_000L));
                if (progress != null && progress.kind == ServerProgress.Kind.DECODE
                        && now - progress.observedAtMs <= 8_000L) {
                    rate = progress.tokensPerSecond;
                } else if (streamed != null && now - streamedAt <= 6_000L
                        && (progress == null || streamedAt >= progress.observedAtMs)) {
                    rate = streamed.tokensPerSecond;
                    estimated = streamed.estimated;
                } else if (progress != null && progress.kind == ServerProgress.Kind.PROMPT
                        && !progress.promptComplete()) {
                    rate = progress.tokensPerSecond;
                    prompt = true;
                } else {
                    rate = Double.NaN;
                }
            }
            return new Sample(now, rate, estimated, usedRam, totalRam, batteryCelsius, prompt);
        }
    }
}
