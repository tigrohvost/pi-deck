package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.widget.TextView;
import android.view.ViewGroup;
import dev.pideck.app.ui.DeckStyle;
import dev.pideck.app.ui.Palette;
import dev.pideck.app.ui.TelemetryView;
import org.json.JSONObject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public final class RuntimeTelemetryDeviceTest {
    @Test
    public void graphShowsEstimatedSpeedBeforeTheFirstVisibleWord() throws Exception {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        Context context = inst.getTargetContext();
        CountDownLatch sampled = new CountDownLatch(1);
        AtomicReference<String> reading = new AtomicReference<>();
        JSONObject counters = new JSONObject().put("hiddenChars", 380).put("decodeDurationMs", 5000);
        inst.runOnMainSync(() -> {
            TelemetryView panel = new TelemetryView(context,
                    new DeckStyle(context, Palette.nord(), 1f), Palette.nord(), UiLanguage.ENGLISH);
            panel.setActivity(true, true);
            RuntimeTelemetry telemetry = new RuntimeTelemetry(context.getApplicationContext());
            telemetry.setInferenceActive(true);
            TurnClock clock = new TurnClock();
            long now = SystemClock.uptimeMillis();
            clock.begin(now - 8000);
            assertTrue(clock.hiddenOutput(now, counters));
            assertTrue(clock.awaitingFirstOutput());
            assertTrue(clock.rateDue(now));
            telemetry.recordStreamingSpeed(clock.speed(now));
            telemetry.observe(new RuntimeTelemetry.Listener() {
                @Override public void onSample(RuntimeTelemetry.Sample point) {
                    telemetry.removeObserver(this);
                    panel.addSample(point.timeMs(), point.speed(), point.estimated(), point.usedRam(),
                            point.totalRam(), point.batteryCelsius(), point.prompt());
                    ViewGroup speed = (ViewGroup) panel.getChildAt(0);
                    reading.set(((TextView) speed.getChildAt(1)).getText().toString());
                    telemetry.setInferenceActive(false);
                    sampled.countDown();
                }
            });
        });
        assertTrue("Missing speed sample", sampled.await(5, TimeUnit.SECONDS));
        assertEquals("≈20.0 tok/s", reading.get());
    }

    @Test
    public void serviceKeepsHistoryAfterUiLeavesAndStopsWhenBothOwnersLeave() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        AtomicReference<RuntimeTelemetry> ref = new AtomicReference<>();
        AtomicInteger deliveries = new AtomicInteger();
        AtomicLong lastTime = new AtomicLong();
        RuntimeTelemetry.Listener listener = sample -> deliveries.incrementAndGet();
        instrumentation.runOnMainSync(() -> {
            RuntimeTelemetry telemetry = new RuntimeTelemetry(
                    instrumentation.getTargetContext().getApplicationContext());
            ref.set(telemetry);
            telemetry.setCoreRunning(true);
            telemetry.observe(listener);
        });
        try {
            Thread.sleep(2_200L);
            instrumentation.runOnMainSync(() -> {
                RuntimeTelemetry telemetry = ref.get();
                assertTrue(telemetry.history().size() >= 1);
                telemetry.removeObserver(listener);
                lastTime.set(telemetry.history().get(telemetry.history().size() - 1).timeMs());
            });
            int before = deliveries.get();
            Thread.sleep(2_200L);
            instrumentation.runOnMainSync(() -> {
                RuntimeTelemetry telemetry = ref.get();
                assertEquals("Stopped Activity still receives samples", before, deliveries.get());
                long newest = telemetry.history().get(telemetry.history().size() - 1).timeMs();
                assertTrue("Background service lost telemetry", newest > lastTime.get());
                telemetry.observe(listener);
                assertTrue("Returning UI did not receive history", deliveries.get() > before);
                telemetry.removeObserver(listener);
                telemetry.setCoreRunning(false);
                lastTime.set(newest);
            });
            Thread.sleep(2_200L);
            instrumentation.runOnMainSync(() -> {
                RuntimeTelemetry telemetry = ref.get();
                assertEquals("Sampler survived both owners", lastTime.get(),
                        telemetry.history().get(telemetry.history().size() - 1).timeMs());
            });
        } finally {
            instrumentation.runOnMainSync(() -> {
                ref.get().removeObserver(listener);
                ref.get().setCoreRunning(false);
            });
        }
    }
}
