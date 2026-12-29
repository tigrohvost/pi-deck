package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;

import dev.pideck.app.core.GenerationSpeed;
import dev.pideck.app.core.RuntimeTelemetry;
import dev.pideck.app.core.TurnStats;
import dev.pideck.app.core.UiLanguage;

@RunWith(AndroidJUnit4.class)
public final class TelemetryDetailsDeviceTest {
    @Test public void toolsAndHistoryReplayNeverRestoreTheOldInputReading() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        inst.runOnMainSync(() -> {
            Context context = inst.getTargetContext();
            TelemetryView panel = new TelemetryView(context, new DeckStyle(context, Palette.nord(), 1f),
                    Palette.nord(), UiLanguage.RUSSIAN);
            ViewGroup speed = (ViewGroup) panel.getChildAt(0);
            TextView label = (TextView) speed.getChildAt(0);
            TextView value = (TextView) speed.getChildAt(1);
            panel.setActivity(true, true);
            panel.addSample(SystemClock.uptimeMillis(), 96.7, false, 0, 0, 32, true);
            assertEquals("Чтение", label.getText().toString());
            panel.setActivity(true, false);
            panel.addSample(SystemClock.uptimeMillis(), 96.7, false, 0, 0, 32, true);
            assertEquals("Инструмент", value.getText().toString());
            panel.setActivity(true, true);
            panel.clearHistory();
            panel.addSample(SystemClock.uptimeMillis() - 2_000L, 96.7, false, 0, 0, 32, true);
            assertEquals("Замер…", value.getText().toString());
            panel.addSample(SystemClock.uptimeMillis(), 26.3, true, 0, 0, 32);
            assertEquals("Скорость", label.getText().toString());
            assertTrue(value.getText().toString().startsWith("≈26"));
            panel.setActivity(false, false);
            assertFalse(value.getText().toString().contains("26"));
            panel.setResult(GenerationSpeed.exact(8.3, 80));
            panel.addSample(SystemClock.uptimeMillis() + 2000L, 0, false, 0, 0, 32);
            assertEquals("Итог", label.getText().toString());
            assertEquals("8,3 ток/с", value.getText().toString());
            panel.setActivity(true, true);
            assertEquals("Замер…", value.getText().toString());
        });
    }

    @Test public void settledRateMatchesAnswerAtHalfTenths() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        inst.runOnMainSync(() -> {
            Context context = inst.getTargetContext();
            for (UiLanguage lang : UiLanguage.values()) {
                TelemetryView panel = new TelemetryView(context,
                        new DeckStyle(context, Palette.nord(), 1f), Palette.nord(), lang);
                TextView value = (TextView) ((ViewGroup) panel.getChildAt(0)).getChildAt(1);
                for (double rate : new double[]{44.85, 8.25, 1.05}) {
                    GenerationSpeed speed = GenerationSpeed.exact(rate, 43L);
                    panel.setActivity(true, true);
                    panel.setResult(speed);
                    panel.setActivity(false, false);
                    assertTrue(speed.label(lang.locale, lang).endsWith(" · " + value.getText()));
                }
            }
        });
    }

    @Test public void narrowDetailsShowSeparateChartsAndNoSyntheticSensorReadings() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        inst.runOnMainSync(() -> {
            Context context = inst.getTargetContext();
            for (Palette palette : List.of(Palette.nord(), Palette.deck())) {
                for (UiLanguage language : UiLanguage.values()) {
                    DeckStyle style = new DeckStyle(context, palette, 1.3f);
                    TelemetryDetails panel = new TelemetryDetails(context, style, language, true);
                    TurnStats.Point read = new TurnStats.Point(2_000, TurnStats.Kind.PREFILL, 96.7);
                    TurnStats.Point decode = new TurnStats.Point(6_000, TurnStats.Kind.ESTIMATE, 26.3);
                    panel.turn(new TurnStats("LFM3", 12_000, 5_000, 8_000,
                            1, 500, GenerationSpeed.exact(21.6, 388), List.of(read, decode), read, decode));
                    render(style, panel);
                    String text = allText(panel);
                    assertTrue(text.contains("LFM3"));
                    assertTrue(text.contains("388"));
                    assertTrue(text.contains("≈26"));
                    assertTrue(text.contains("96"));
                    assertTrue(text.contains(language.pick("До видимого текста", "First visible text")));
                    TelemetryDetails battery = new TelemetryDetails(context, style, language, false);
                    battery.sensor("—", List.of(new RuntimeTelemetry.Sample(10, Double.NaN,
                            false, 0, 0, Double.NaN, false)), false);
                    render(style, battery);
                    assertTrue(allText(battery).contains(language.pick("Нет замеров", "No samples")));
                }
            }
        });
    }

    private static String allText(View view) {
        if (view instanceof TextView text) return text.getText().toString();
        StringBuilder result = new StringBuilder();
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) result.append(allText(group.getChildAt(i)));
        }
        return result.toString();
    }

    private static void render(DeckStyle style, View view) {
        view.measure(View.MeasureSpec.makeMeasureSpec(style.dp(270), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));
        bitmap.recycle();
    }
}
