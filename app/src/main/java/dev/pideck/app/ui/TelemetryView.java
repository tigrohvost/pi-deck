package dev.pideck.app.ui;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import dev.pideck.app.core.UiLanguage;

/** Three compact graphs; sampling and background history belong to RuntimeTelemetry. */
@SuppressLint("ViewConstructor")
public final class TelemetryView extends LinearLayout {
    private static final double GIB = 1_073_741_824d;
    private final UiLanguage language;
    private final Palette palette;
    private final Metric speed;
    private final Metric memory;
    private final Metric temperature;
    private boolean active;
    private boolean computing;

    public TelemetryView(Context context, DeckStyle style, Palette palette, UiLanguage language) {
        super(context);
        this.language = language;
        this.palette = palette;
        setOrientation(HORIZONTAL);
        setBaselineAligned(false);
        // Keep the panel below 72dp at larger text scales without shrinking the readings.
        int inset = style.dp(style.textScale() > 1f ? 2 : 4);
        setPadding(style.dp(8), inset, style.dp(8), inset);
        setBackgroundColor(palette.background);
        speed = new Metric(context, style, palette, language.pick("Скорость", "Speed"), palette.accent);
        memory = new Metric(context, style, palette, language.pick("Память", "Memory"), palette.muted);
        temperature = new Metric(context, style, palette, language.pick("Батарея", "Battery"), palette.muted);
        for (Metric metric : new Metric[]{speed, memory, temperature}) {
            LayoutParams params = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            params.leftMargin = params.rightMargin = 0;
            addView(metric, params);
        }
    }

    public void clearHistory() {
        speed.graph.clear();
        memory.graph.clear();
        temperature.graph.clear();
    }

    public void setActivity(boolean active, boolean computing) {
        if (this.active == active && this.computing == computing) return;
        this.active = active;
        this.computing = computing;
        speed.label.setText(language.pick("Скорость", "Speed"));
        if (active) {
            showPending();
            return;
        }
        speed.graph.waiting(false);
        speed.reading(number(0) + language.pick(" ток/с", " tok/s"), palette.accent,
                language.pick("Генерация завершена", "Generation stopped"));
    }

    private void showPending() {
        String text = computing ? language.pick("Замер…", "Measuring…")
                : language.pick("Инструмент", "Tool in use");
        speed.graph.waiting(computing);
        speed.reading(text, palette.accent, computing
                ? language.pick("Жду первую метрику движка", "Waiting for an engine sample")
                : language.pick("Работает инструмент, генерация на паузе",
                        "A tool is running. Generation is paused."));
    }

    public void addSample(long timeMs, double tokensPerSecond, boolean estimated,
                          long usedBytes, long totalBytes, double batteryCelsius) {
        addSample(timeMs, tokensPerSecond, estimated, usedBytes, totalBytes, batteryCelsius, false);
    }

    public void addSample(long timeMs, double tokensPerSecond, boolean estimated,
                          long usedBytes, long totalBytes, double batteryCelsius, boolean prompt) {
        boolean knownSpeed = Double.isFinite(tokensPerSecond) && tokensPerSecond >= 0;
        boolean pending = active && (!computing || !knownSpeed || tokensPerSecond == 0);
        speed.label.setText(prompt && !pending ? language.pick("Контекст", "Prefill")
                : language.pick("Скорость", "Speed"));
        if (pending) {
            showPending();
            speed.graph.add(timeMs, Double.NaN, 0, 10);
        } else {
            speed.graph.waiting(false);
            String speedText = knownSpeed
                    ? (estimated && tokensPerSecond > 0 ? "≈" : "") + number(tokensPerSecond)
                        + language.pick(" ток/с", " tok/s") : "—";
            String title = prompt ? language.pick("Обработка контекста", "Prompt processing")
                    : language.pick("Скорость генерации", "Generation speed");
            speed.update(timeMs, knownSpeed ? tokensPerSecond : Double.NaN, 0, 10,
                    speedText, prompt ? palette.ok : palette.accent,
                    title + " · " + speedText + (estimated
                            ? language.pick(". Оценка.", ". Estimated.")
                            : language.pick(". По данным движка.", ". Reported by the engine.")));
        }

        boolean knownMemory = totalBytes > 0 && usedBytes >= 0 && usedBytes <= totalBytes;
        String memoryText = knownMemory ? number(usedBytes / GIB) + language.pick(" ГБ", " GiB") : "—";
        boolean highMemory = knownMemory && ((double) usedBytes / totalBytes) >= 0.90d;
        memory.update(timeMs, knownMemory ? usedBytes / GIB : Double.NaN, 0,
                knownMemory ? totalBytes / GIB : 1,
                memoryText, highMemory ? palette.errorText : palette.text,
                language.pick("Занятая RAM всего телефона: ", "Whole-phone used RAM: ")
                        + memoryText + (knownMemory ? language.pick(" из ", " of ")
                        + number(totalBytes / GIB) + language.pick(" ГБ", " GiB") : ""));

        boolean knownTemperature = Double.isFinite(batteryCelsius)
                && batteryCelsius >= -40 && batteryCelsius <= 100;
        String temperatureText = knownTemperature ? number(batteryCelsius) + " °C" : "—";
        boolean hotBattery = knownTemperature && batteryCelsius >= 42.0d;
        temperature.update(timeMs, knownTemperature ? batteryCelsius : Double.NaN, 20, 50,
                temperatureText, hotBattery ? palette.errorText : palette.text,
                language.pick("Температура батареи: ", "Battery temperature: ")
                        + temperatureText + language.pick(". Это не температура CPU.", ". This is not CPU temperature."));
    }

    private String number(double value) {
        return String.format(language.locale, "%.1f", value);
    }

    private static final class Metric extends LinearLayout {
        private final TextView label;
        private final TextView value;
        private final Sparkline graph;
        private String lastDescription = "";

        Metric(Context context, DeckStyle style, Palette palette, String title, int color) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4));
            setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            label = style.monoLabel(title, palette.muted);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(label, new LayoutParams(-1, -2));
            value = style.monoAt("—", 14f, color, true);
            value.setMaxLines(1);
            value.setHorizontallyScrolling(false);
            value.setLetterSpacing(0f);
            value.setAutoSizeTextTypeUniformWithConfiguration(10,
                    Math.max(11, Math.round(14f * style.textScale())), 1,
                    TypedValue.COMPLEX_UNIT_SP);
            value.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams valueLp = new LayoutParams(-1, style.dp(Math.round(20 * style.textScale())));
            valueLp.topMargin = style.dp(2);
            addView(value, valueLp);
            graph = new Sparkline(context, style, palette, color);
            graph.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams graphLp = new LayoutParams(-1, style.dp(10));
            graphLp.topMargin = style.dp(2);
            addView(graph, graphLp);
            // Touchscreens have no hover for tooltipText: tapping reveals the exact reading.
            style.clickable(this, () -> {
                if (lastDescription.isEmpty()) return;
                style.hapticTick(this);
                Toast.makeText(getContext(), lastDescription, Toast.LENGTH_SHORT).show();
            });
        }

        void update(long timeMs, double sample, double minimum, double maximum,
                    String text, int valueColor, String description) {
            reading(text, valueColor, description);
            graph.add(timeMs, sample, minimum, maximum);
        }

        void reading(String text, int valueColor, String description) {
            value.setText(text);
            value.setTextColor(valueColor);
            lastDescription = description;
            setContentDescription(description);
            setTooltipText(description);
        }
    }

    private static final class Sparkline extends View {
        private static final int CAPACITY = 61;
        private static final long WINDOW_MS = 120_000L;
        private final long[] times = new long[CAPACITY];
        private final double[] values = new double[CAPACITY];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Path fillPath = new Path();
        private final int color;
        private final int haloColor;
        private final int guideColor;
        private final float stroke;
        private int next;
        private int count;
        private long now;
        private double minimum;
        private double maximum = 1;
        private boolean waiting;

        Sparkline(Context context, DeckStyle style, Palette palette, int color) {
            super(context);
            this.color = color;
            this.haloColor = Palette.withAlpha(color, 0x44);
            this.guideColor = Palette.withAlpha(palette.muted, 0x1E);
            this.stroke = style.dpf(1f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            fillPaint.setShader(new LinearGradient(
                    0f, stroke, 0f, Math.max(stroke + 1f, height - stroke),
                    Palette.withAlpha(color, 0x38),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
            ));
        }

        void clear() {
            next = count = 0;
            waiting = false;
            invalidate();
        }

        void waiting(boolean waiting) {
            if (this.waiting == waiting) return;
            this.waiting = waiting;
            invalidate();
        }

        void add(long timeMs, double sample, double minimum, double maximum) {
            now = timeMs;
            times[next] = timeMs;
            values[next] = sample;
            next = (next + 1) % CAPACITY;
            count = Math.min(CAPACITY, count + 1);
            this.minimum = minimum;
            this.maximum = maximum;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float width = Math.max(1f, getWidth() - 2f * stroke);
            float height = Math.max(1f, getHeight() - 2f * stroke);
            float bottom = stroke + height;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke * 0.5f);
            paint.setColor(guideColor);
            canvas.drawLine(stroke, bottom, stroke + width, bottom, paint);
            double low = minimum, high = maximum;
            for (int i = 0; i < count; i++) {
                int index = (next - count + i + CAPACITY) % CAPACITY;
                if (now - times[index] > WINDOW_MS || !Double.isFinite(values[index])) continue;
                low = Math.min(low, values[index]);
                high = Math.max(high, values[index] * 1.05);
            }
            path.reset();
            fillPath.reset();
            boolean connected = false;
            long previous = 0;
            float segmentStartX = 0f;
            float lastX = 0f, lastY = 0f;
            boolean hasPoint = false;
            for (int i = 0; i < count; i++) {
                int index = (next - count + i + CAPACITY) % CAPACITY;
                long age = now - times[index];
                if (age < 0 || age > WINDOW_MS || !Double.isFinite(values[index])) {
                    if (connected) {
                        fillPath.lineTo(lastX, bottom);
                        fillPath.lineTo(segmentStartX, bottom);
                        fillPath.close();
                    }
                    connected = false;
                    continue;
                }
                float x = stroke + width * (1f - (float) age / WINDOW_MS);
                float y = stroke + height * (float) (1d - (values[index] - low) / Math.max(0.01d, high - low));
                if (connected && times[index] - previous <= 6_000L) {
                    path.lineTo(x, y);
                    fillPath.lineTo(x, y);
                } else {
                    if (connected) {
                        fillPath.lineTo(lastX, bottom);
                        fillPath.lineTo(segmentStartX, bottom);
                        fillPath.close();
                    }
                    path.moveTo(x, y);
                    fillPath.moveTo(x, y);
                    segmentStartX = x;
                }
                connected = true;
                previous = times[index];
                lastX = x;
                lastY = y;
                hasPoint = true;
            }
            if (connected) {
                fillPath.lineTo(lastX, bottom);
                fillPath.lineTo(segmentStartX, bottom);
                fillPath.close();
            }
            if (hasPoint) {
                canvas.drawPath(fillPath, fillPaint);
            }
            paint.setStrokeWidth(stroke * 1.6f);
            paint.setColor(color);
            canvas.drawPath(path, paint);
            if (waiting) {
                boolean animate = ValueAnimator.areAnimatorsEnabled() && isShown();
                float phase = animate ? (SystemClock.uptimeMillis() % 1_600L) / 1_600f : 0.5f;
                float start = stroke + width * 0.8f * (1f - Math.abs(phase * 2f - 1f));
                canvas.drawLine(start, bottom, start + width * 0.2f, bottom, paint);
                if (animate) postInvalidateDelayed(80L);
            }
            if (hasPoint && now - previous <= 6_000L) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(haloColor);
                canvas.drawCircle(lastX, lastY, stroke * 3.0f, paint);
                paint.setColor(color);
                canvas.drawCircle(lastX, lastY, stroke * 1.6f, paint);
            }
        }
    }
}
