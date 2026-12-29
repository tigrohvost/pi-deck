package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import dev.pideck.app.core.SessionContextUsage;
import dev.pideck.app.core.UiLanguage;

/** Physical-device regression coverage for the narrow in-progress metrics row. */
@RunWith(AndroidJUnit4.class)
public final class ContextStatusLayoutDeviceTest {


    @Test
    public void inProgressContextStaysCompleteAndOnOneLineAtLargestTextScale()
            throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        SessionContextUsage usage = SessionContextUsage.parse(
                new JSONObject()
                        .put("tokens", 986)
                        .put("contextWindow", 10_240)
                        .put("estimated", true),
                10_240
        );

        assertLanguageFits(instrumentation, context, usage, UiLanguage.ENGLISH);
        assertLanguageFits(instrumentation, context, usage, UiLanguage.RUSSIAN);
    }

    @Test
    public void highContextAndDistinctModelFitNarrowConsole() throws Exception {
        SessionContextUsage high = SessionContextUsage.parse(
                new JSONObject().put("tokens", 8500).put("contextWindow", 10000), 10000);
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            for (UiLanguage lang : UiLanguage.values()) {
                DeckView deck = new DeckView(context, noOpListener(), Palette.nord(),
                        DeckStyle.TEXT_SCALES[DeckStyle.TEXT_SCALES.length - 1], lang);
                deck.setModelPicker(() -> {});
                deck.setModelLabel("Qwen3.5 0.8B", "Agent");
                deck.setCoreStatus(DeckView.CoreStatus.READY, "");
                deck.setContextUsage(high, true, false);
                float density = context.getResources().getDisplayMetrics().density;
                int width = Math.round(320 * density), height = Math.round(700 * density);
                deck.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                deck.layout(0, 0, width, height);
                for (String label : List.of("Qwen 0.8B ▾", lang.pick("Окно 85%", "Window 85%"))) {
                    TextView text = findText(deck, label);
                    assertNotNull(label, text);
                    assertTrue(label, text.getWidth() > 0);
                    assertEquals(label, 0, text.getLayout().getEllipsisCount(0));
                }
                deck.setContextUsage(null, false, false);
                assertTrue(!findText(deck, lang.pick("Окно —", "Window —")).isClickable());
            }
        });
    }

    @Test
    public void tappingTheModelTextOpensThePickerExactlyOnce() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        inst.runOnMainSync(() -> {
            Context context = inst.getTargetContext();
            DeckView deck = new DeckView(context, noOpListener(), Palette.deck(), 1f, UiLanguage.RUSSIAN);
            int[] taps = {0};
            deck.setModelPicker(() -> taps[0]++);
            deck.setModelLabel("Qwen4 35B-A3B", "Агент");
            deck.setCoreStatus(DeckView.CoreStatus.READY, "");
            deck.setContextUsage(null, false, false);
            TextView label = findText(deck, "Qwen4 ▾");
            assertNotNull(label);
            ViewGroup target = (ViewGroup) label.getParent();
            target.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            target.layout(0, 0, target.getMeasuredWidth(), target.getMeasuredHeight());
            // A detached view queues performClick on ACTION_UP until it joins a window.
            // Check who handles DOWN and invoke the owning click listener synchronously.
            long now = android.os.SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                    label.getWidth() / 2f, label.getHeight() / 2f, 0);
            try {
                assertTrue("Model label intercepted a tap", !label.dispatchTouchEvent(down));
            } finally {
                down.recycle();
            }
            assertTrue(target.performClick());
            assertEquals(1, taps[0]);
        });
    }

    private static void assertLanguageFits(
            Instrumentation instrumentation,
            Context context,
            SessionContextUsage usage,
            UiLanguage language
    ) {
        AtomicReference<TextView> contextMetric = new AtomicReference<>();
        AtomicReference<TextView> progressMetric = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            DeckView deck = new DeckView(
                    context,
                    noOpListener(),
                    Palette.nord(),
                    DeckStyle.TEXT_SCALES[DeckStyle.TEXT_SCALES.length - 1],
                    language
            );
            deck.setContextUsage(usage, false, false);
            deck.setModelLabel("Qwen4 35B-A3B","Agent");
            deck.setModelPicker(() -> {});
            deck.setBusy(true, "Prepare");
            deck.setCoreStatus(DeckView.CoreStatus.BUSY, "");
            String progress = language == UiLanguage.ENGLISH
                    ? "Task in progress… · 00:59"
                    : "Задача выполняется… · 00:59";
            deck.setGenerationProgress(progress);

            float density = context.getResources().getDisplayMetrics().density;
            int width = Math.round(360f * density);
            int height = Math.round(800f * density);
            deck.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            );
            deck.layout(0, 0, width, height);

            contextMetric.set(findText(deck, language.pick("Окно ", "Window ") + "≈10% · 986/10240"));
            progressMetric.set(findText(deck, "Qwen4 ▾"));
        });

        TextView contextView = contextMetric.get();
        assertNotNull(contextView);
        assertNotNull(contextView.getLayout());
        assertEquals(1, contextView.getLineCount());
        assertEquals(0, contextView.getLayout().getEllipsisCount(0));
        assertTrue(contextView.getContentDescription().toString().contains("10"));
        assertTrue(contextView.getContentDescription().toString().contains("240"));

        TextView progressView = progressMetric.get();
        assertNotNull(progressView);
        assertEquals(1, progressView.getLineCount());
        // The status label and dot share a pill. Compare the pill and CTX in row coordinates.
        ViewGroup pill = (ViewGroup) progressView.getParent();
        assertEquals(contextView.getParent(), pill.getParent());
        assertEquals(0, progressView.getLayout().getEllipsisCount(0));
        assertTrue(progressView.getRight() <= pill.getWidth());
        assertTrue(pill.getRight() <= contextView.getLeft());
        assertTrue(pill.getTop() < contextView.getBottom());
        assertTrue(contextView.getTop() < pill.getBottom());
        assertTrue(progressView.getContentDescription().toString().contains("00:59"));
    }

    private static TextView findText(View view, String expected) {
        if (view instanceof TextView text && expected.contentEquals(text.getText())) return text;
        if (!(view instanceof ViewGroup group)) return null;
        for (int index = 0; index < group.getChildCount(); index++) {
            TextView found = findText(group.getChildAt(index), expected);
            if (found != null) return found;
        }
        return null;
    }

    private static DeckView.Listener noOpListener() {
        return (DeckView.Listener) Proxy.newProxyInstance(
                DeckView.Listener.class.getClassLoader(),
                new Class<?>[]{DeckView.Listener.class},
                (proxy, method, arguments) -> null
        );
    }
}
