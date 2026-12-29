package dev.pideck.app.ui;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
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
import android.widget.ScrollView;
import android.widget.TextView;

import dev.pideck.app.core.GenerationSpeed;
import dev.pideck.app.core.RuntimeTelemetry;
import dev.pideck.app.core.TurnStats;
import dev.pideck.app.core.UiLanguage;

/** Three compact graphs; sampling and background history belong to RuntimeTelemetry. */
@SuppressLint("ViewConstructor")
public final class TelemetryView extends LinearLayout {
    private static final double GIB = 1_073_741_824d;
    private final UiLanguage language;
    private final DeckStyle style;
    private AlertDialog dialog;
    private TelemetryDetails liveDetails;
    private Metric focusMetric;
    private final Palette palette;
    private final Metric speed;
    private final Metric memory;
    private final Metric temperature;
    private boolean active;
    private boolean computing;
    private long phaseSince;
    private GenerationSpeed settled;

    public TelemetryView(Context context, DeckStyle style, Palette palette, UiLanguage language) {
        super(context);
        this.language = language;
        this.style = style;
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

    /** Sensor sampling continues at idle. Never turn an exact completion back into a live zero. */
    void setResult(GenerationSpeed result) {
        if (result != null && result.estimated) return;
        if (settled == result) return;
        settled = result;
        if (!active) showIdle();
    }

    private void showIdle() {
        speed.graph.waiting(false);
        if (settled == null) {
            speed.label.setText(language.pick("Скорость", "Speed"));
            speed.reading("—", palette.accent, language.pick("Генерация завершена", "Generation stopped"));
            return;
        }
        speed.label.setText(language.pick("Итог", "Result"));
        speed.reading(number(settled.tokensPerSecond) + language.pick(" ток/с", " tok/s"),
                palette.accent, settled.contentDescription(language.locale, language));
    }

    public void setActivity(boolean active, boolean computing) {
        if (this.active == active && this.computing == computing) return;
        phaseSince = SystemClock.uptimeMillis();
        if (active) settled = null;
        if (this.active != active) {
            // The answer footer fades in as the graph settles. Keep the full time axis intact.
            Sparkline curve = speed.graph;
            curve.animate().cancel();
            float scale = active ? 1f : 0.35f;
            float opacity = active ? 1f : 0.58f;
            if (curve.isShown() && ValueAnimator.areAnimatorsEnabled()) {
                curve.setPivotY(curve.getHeight());
                curve.animate().scaleY(scale).alpha(opacity).setDuration(200).start();
            } else {
                curve.setScaleY(scale);
                curve.setAlpha(opacity);
            }
        }
        // Preserve a break even if the agent finishes its tool between two readings.
        if (this.active && active && !computing) {
            speed.graph.add(phaseSince, Double.NaN, 0, 1);
        }
        this.active = active;
        this.computing = computing;
        speed.label.setText(language.pick("Скорость", "Speed"));
        if (active) {
            showPending();
            return;
        }
        showIdle();
        refreshDetails();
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
        // Returning to the Activity replays old samples. Keep their original phases in the
        // sparkline, but never let an old prompt overwrite a tool, a new turn or the idle label.
        boolean replay = timeMs < phaseSince;
        speed.graph.add(timeMs, !knownSpeed || (pending && !replay)
                ? Double.NaN : tokensPerSecond, 0, 1, prompt);
        if (!replay && pending) {
            speed.label.setText(language.pick("Скорость", "Speed"));
            showPending();
        } else if (!replay && (active || settled == null)) {
            speed.label.setText(prompt ? language.pick("Чтение", "Prefill")
                    : language.pick("Скорость", "Speed"));
            speed.graph.waiting(false);
            String speedText = knownSpeed
                    ? (estimated && tokensPerSecond > 0 ? "≈" : "") + number(tokensPerSecond)
                        + language.pick(" ток/с", " tok/s") : "—";
            String title = prompt ? language.pick("Обработка контекста", "Prompt processing")
                    : language.pick("Скорость генерации", "Generation speed");
            speed.reading(speedText, prompt ? palette.ok : palette.accent,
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
        refreshDetails();
    }

    /** Answer-level snapshots remain tied to the original model after a session or profile change. */
    public void showTurn(String encoded) {
        TurnStats stats = TurnStats.parse(encoded);
        if (stats != null) openDetails(speed, stats);
    }

    private void openDetails(Metric metric, TurnStats saved) {
        if (!isAttachedToWindow()) return;
        if (dialog != null) dialog.dismiss();
        liveDetails = null;
        focusMetric = null;
        boolean rates = metric == speed;
        TelemetryDetails body = new TelemetryDetails(getContext(), style, language, rates);
        if (saved != null) {
            body.turn(saved);
        } else {
            liveDetails = body;
            focusMetric = metric;
            refreshDetails();
        }
        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(body);
        String title = rates ? language.pick("Замеры", "Measurements")
                : metric == memory ? language.pick("Память телефона", "Phone memory")
                : language.pick("Температура батареи", "Battery temperature");
        dialog = DeckDialogs.show(new AlertDialog.Builder(getContext())
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton(language.pick("Закрыть", "Close"), null), style);
        dialog.setOnDismissListener(closed -> {
            if (closed == dialog) {
                dialog = null;
                liveDetails = null;
                focusMetric = null;
            }
        });
    }

    private void refreshDetails() {
        if (liveDetails == null) return;
        RuntimeTelemetry runtime = RuntimeTelemetry.get(getContext());
        if (focusMetric == speed) {
            TurnStats turn = runtime.currentTurn();
            if (turn == null) liveDetails.deviceSpeed(runtime.history());
            else liveDetails.turn(turn);
        } else {
            liveDetails.sensor(focusMetric.lastDescription, runtime.history(), focusMetric == memory);
        }
    }

    @Override protected void onDetachedFromWindow() {
        if (dialog != null) dialog.dismiss();
        super.onDetachedFromWindow();
    }

    private String number(double value) {
        return String.format(language.locale, "%.1f", value);
    }

    private final class Metric extends LinearLayout {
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
            // The same bounded history powers the expanded charts. No extra sensor polling.
            style.clickable(this, () -> {
                style.hapticTick(this);
                openDetails(this, null);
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

    static final class Sparkline extends View {
        private static final int CAPACITY = TurnStats.MAX_POINTS;
        private long windowMs = TurnStats.WINDOW_MS;
        private final boolean[] prompt = new boolean[CAPACITY];
        private final int promptColor;
        private LinearGradient regularFill;
        private LinearGradient promptFill;
        private final long[] times = new long[CAPACITY];
        private final double[] values = new double[CAPACITY];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Path fillPath = new Path();
        private final int color;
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
            this.promptColor = palette.ok;
            this.guideColor = Palette.withAlpha(palette.muted, 0x1E);
            this.stroke = style.dpf(1f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            regularFill = gradient(height, color);
            promptFill = gradient(height, promptColor);
        }

        private LinearGradient gradient(int height, int tint) {
            return new LinearGradient(0f, stroke, 0f, Math.max(stroke + 1f, height - stroke),
                    Palette.withAlpha(tint, 0x38), Color.TRANSPARENT, Shader.TileMode.CLAMP);
        }

        void window(long nowMs, long spanMs) {
            now = nowMs;
            windowMs = Math.max(1L, spanMs);
            invalidate();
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
            add(timeMs, sample, minimum, maximum, false);
        }

        void add(long timeMs, double sample, double minimum, double maximum, boolean prefill) {
            now = timeMs;
            prompt[next] = prefill;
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
            // Two independent ranges. A fast prefill must not squash a slower decode trace.
            drawSeries(canvas, width, height, false);
            drawSeries(canvas, width, height, true);
            if (waiting) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(color);
                paint.setStrokeWidth(stroke * 1.6f);
                boolean animate = ValueAnimator.areAnimatorsEnabled() && isShown();
                float phase = animate ? (SystemClock.uptimeMillis() % 1_600L) / 1_600f : 0.5f;
                float start = stroke + width * 0.8f * (1f - Math.abs(phase * 2f - 1f));
                canvas.drawLine(start, bottom, start + width * 0.2f, bottom, paint);
                if (animate) postInvalidateDelayed(80L);
            }
        }

        private void drawSeries(Canvas canvas, float width, float height, boolean prefill) {
            double low = minimum, high = maximum;
            boolean present = false;
            float bottom = stroke + height;
            int tint = prefill ? promptColor : color;
            for (int i = 0; i < count; i++) {
                int index = (next - count + i + CAPACITY) % CAPACITY;
                if (prompt[index] != prefill || now - times[index] > windowMs
                        || !Double.isFinite(values[index])) continue;
                present = true;
                low = Math.min(low, values[index]);
                high = Math.max(high, values[index] * 1.05);
            }
            if (!present) return;
            paint.setColor(tint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke * 1.6f);
            fillPaint.setShader(prefill ? promptFill : regularFill);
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
                if (prompt[index] != prefill || age < 0 || age > windowMs || !Double.isFinite(values[index])) {
                    if (connected) {
                        fillPath.lineTo(lastX, bottom);
                        fillPath.lineTo(segmentStartX, bottom);
                        fillPath.close();
                    }
                    connected = false;
                    continue;
                }
                float x = stroke + width * (1f - (float) age / windowMs);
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
                    // An isolated sample (a brief prefill, for instance) still gets a visible mark.
                    canvas.drawPoint(x, y, paint);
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
            canvas.drawPath(path, paint);
            if (connected && hasPoint && now - previous <= 6_000L) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Palette.withAlpha(tint, 0x44));
                canvas.drawCircle(lastX, lastY, stroke * 3.0f, paint);
                paint.setColor(tint);
                canvas.drawCircle(lastX, lastY, stroke * 1.6f, paint);
            }
        }
    }
}
