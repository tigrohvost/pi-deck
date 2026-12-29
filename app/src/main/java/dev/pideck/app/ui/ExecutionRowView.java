package dev.pideck.app.ui;

import android.animation.ObjectAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

import dev.pideck.app.core.UiLanguage;

/**
 * The answer to "is it still alive?".
 *
 * <p>The row explains the current phase between prompt acceptance, model streaming and tools:
 * a pulsing dot, elapsed time, and the stop control where a user looks for it.
 */
@SuppressLint("ViewConstructor")
public final class ExecutionRowView extends LinearLayout {
    private final DeckStyle style;
    private final PulseDot dot;
    private final TextView operation;
    private final TextView elapsed;
    private ObjectAnimator pulse;
    private final View stopAction;
    private long startedAtUptimeMs;
    private boolean running;
    private boolean awaiting;
    private String phaseLabel = "";
    private final UiLanguage language;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            elapsed.setText(format(SystemClock.uptimeMillis() - startedAtUptimeMs));
            postDelayed(this, 1_000L);
        }
    };

    public ExecutionRowView(
            Context context,
            DeckStyle style,
            Runnable onStop,
            UiLanguage language
    ) {
        super(context);
        this.style = style;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        setOrientation(VERTICAL);
        setBackground(style.outlined(
                style.palette.panel,
                style.palette.stroke,
                16
        ));
        setPadding(style.dp(13), style.dp(3), style.dp(8), style.dp(3));

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBaselineAligned(false);

        dot = new PulseDot(context, style.palette.accent);
        LayoutParams dotLp = new LayoutParams(style.dp(12), style.dp(12));
        dotLp.rightMargin = style.dp(8);
        head.addView(dot, dotLp);

        operation = style.rowTitle("");
        // Phase changes (reading, thinking, tool, writing) are announced politely by TalkBack.
        operation.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        operation.setMaxLines(3);
        operation.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(operation, new LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        elapsed = style.monoMeta("0:00", style.palette.accent);
        LayoutParams elapsedLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        elapsedLp.leftMargin = style.dp(8);
        elapsedLp.rightMargin = style.dp(8);
        head.addView(elapsed, elapsedLp);

        TextView stop = style.cardActionButton(
                this.language.pick("Стоп", "Stop"),
                style.palette.errorText,
                true,
                onStop
        );
        stop.setContentDescription(this.language.pick("Остановить выполнение", "Stop task"));
        stop.setMinWidth(style.dp(56));
        stopAction = stop;
        head.addView(stopAction);
        addView(head, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        setVisibility(GONE);
    }

    /** Shows the row and restarts the clock; a second call with a new label keeps the clock. */
    public void start(String label) {
        if (!running) {
            running = true;
            startedAtUptimeMs = SystemClock.uptimeMillis();
            elapsed.setText(format(0));
            removeCallbacks(tick);
            postDelayed(tick, 1_000L);
            startPulse();
        }
        setOperation(label);
        setVisibility(VISIBLE);
    }

    /** Every JSONL event moves this line — that is what makes it worth trusting. */
    public void setOperation(String label) {
        String phase = label == null || label.isBlank() ? language.pick("В работе", "Working") : label;
        phaseLabel = phase;
        renderPhase();
    }

    public void awaitDecision(boolean value) {
        if (awaiting == value) return;
        awaiting = value;
        operation.setTextColor(value ? style.palette.warn : style.palette.text);
        renderPhase();
    }

    private void renderPhase() {
        String phase = awaiting ? language.pick("Нужно решение", "Needs your input") : phaseLabel;
        if (phase.contentEquals(operation.getText())) return;
        operation.setText(phase);
        if (!isShown() || !style.animationsEnabled()) return;
        operation.animate().cancel();
        operation.setAlpha(0.65f);
        operation.animate().alpha(1f).setDuration(150).start();
    }

    public void stop() {
        running = false;
        removeCallbacks(tick);
        stopPulse();
        setVisibility(GONE);
    }

    public boolean isRunning() {
        return running;
    }

    /** Stop is offered only for work that can actually be stopped. */
    public void setStopAvailable(boolean available) {
        stopAction.setVisibility(available ? VISIBLE : GONE);
    }

    private void startPulse() {
        if (pulse != null) return;
        pulse = style.boundedPulse(dot, 0.35f, 1_200L);
    }

    private void stopPulse() {
        if (pulse == null) return;
        pulse.cancel();
        pulse = null;
        dot.setAlpha(1f);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (running) {
            removeCallbacks(tick);
            tick.run();
            startPulse();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        stopPulse();
        super.onDetachedFromWindow();
    }

    private static String format(long millis) {
        long seconds = Math.max(0L, millis / 1_000L);
        if (seconds < 3_600L) {
            return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
        }
        return String.format(
                Locale.ROOT, "%d:%02d:%02d", seconds / 3_600, (seconds % 3_600) / 60, seconds % 60
        );
    }

    /** Concentric live indicator dot that says work is in flight. */
    private static final class PulseDot extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int coreColor;
        private final int haloColor;

        PulseDot(Context context, int color) {
            super(context);
            this.coreColor = color;
            this.haloColor = Palette.withAlpha(color, 0x38);
            paint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float radius = Math.min(getWidth(), getHeight()) / 2f;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            paint.setColor(haloColor);
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setColor(coreColor);
            canvas.drawCircle(cx, cy, radius * 0.56f, paint);
        }
    }
}
