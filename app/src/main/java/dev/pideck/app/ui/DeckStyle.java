package dev.pideck.app.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.TextView;

import java.util.Locale;

/**
 * The type ramp, spacing scale and shapes of the deck, in one place.
 *
 * <p>Every screen builds its views through these factories rather than spelling out sizes, so a
 * kerning or scale decision is made once. Colours still come from {@link Palette}; nothing here
 * introduces a literal.
 */
public final class DeckStyle {
    /** Text size multipliers offered in CORE, applied to every sp value below. */
    public static final float[] TEXT_SCALES = {1.0f, 1.15f, 1.3f};

    public final Palette palette;

    private final Context context;
    private final float density;
    private final float textScale;
    private final Typeface sans;
    private final Typeface sansMedium;
    private final Typeface mono;
    private final Typeface monoMedium;

    public DeckStyle(Context context, Palette palette, float textScale) {
        this.context = context;
        this.palette = palette;
        this.density = context.getResources().getDisplayMetrics().density;
        this.textScale = normalizeScale(textScale);
        this.sans = Typeface.SANS_SERIF;
        this.sansMedium = weighted(Typeface.SANS_SERIF, "sans-serif-medium", 600);
        this.mono = Typeface.MONOSPACE;
        this.monoMedium = weighted(Typeface.MONOSPACE, "monospace", 600);
    }

    public static float normalizeScale(float value) {
        float closest = TEXT_SCALES[0];
        for (float candidate : TEXT_SCALES) {
            if (Math.abs(candidate - value) < Math.abs(closest - value)) closest = candidate;
        }
        return closest;
    }

    public float textScale() {
        return textScale;
    }

    public Typeface sansTypeface() {
        return sans;
    }

    public Typeface sansMediumTypeface() {
        return sansMedium;
    }

    public Typeface monoTypeface() {
        return mono;
    }

    public Typeface monoMediumTypeface() {
        return monoMedium;
    }

    /** Light tactile confirmation that respects system haptics without needing VIBRATE permission. */
    public void hapticTick(View view) {
        if (view != null) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    /** «Дека готова», «Сессии», «Ядро». */
    public TextView screenTitle(String value) {
        return build(value, sansMedium, 24f, 1.2f, -0.01f, palette.text, false);
    }

    /** Heading of a decision or failure card. */
    public TextView cardTitle(String value) {
        return build(value, sansMedium, 16f, 1.14f, 0f, palette.text, false);
    }

    /** List row or scenario headline. */
    public TextView rowTitle(String value) {
        return build(value, sansMedium, 15f, 1.12f, 0f, palette.text, false);
    }

    /** Human replies and agent answers. */
    public TextView body(String value) {
        return build(value, sans, 16f, 1.15f, 0f, palette.text, false);
    }

    /** Explanations inside cards. */
    public TextView bodySecondary(String value) {
        return build(value, sans, 14f, 1.12f, 0f, palette.textSecondary, false);
    }

    /** Footnotes: «Агент видит только…». */
    public TextView caption(String value) {
        return build(value, sans, 13f, 1.1f, 0f, palette.muted, false);
    }

    /** Legacy mono* names are UI roles. Only literal code opts in to monoTypeface(). */
    public TextView monoLabel(String value, int color) {
        return build(value, sansMedium, 12f, 1.08f, 0f, color, false);
    }

    /** Tool trace lines and their metadata. */
    public TextView monoTrace(String value, int color) {
        return build(value, sans, 13f, 1.12f, 0f, color, false);
    }

    /** Paths, sizes, status line. */
    public TextView monoMeta(String value, int color) {
        return build(value, sans, 13f, 1.12f, 0f, color, false);
    }

    /** Button faces. */
    public TextView monoButton(String value, int color) {
        return build(value, sansMedium, 14f, 1.1f, 0f, color, false);
    }

    /** π//DECK in the header. */
    public TextView wordmark(String value) {
        return build(value, monoMedium, 16f, 1.2f, 0.02f, palette.accent, false);
    }

    /** A label at an explicit size, for the few places the ramp does not cover. */
    public TextView monoAt(String value, float sizeSp, int color, boolean upper) {
        return build(value, sansMedium, Math.max(12f, sizeSp), 1.1f, 0f, color, false);
    }

    private TextView build(
            String value,
            Typeface typeface,
            float sizeSp,
            float lineMultiplier,
            float tracking,
            int color,
            boolean upper
    ) {
        TextView view = new TextView(context);
        view.setText(upper ? value.toUpperCase(Locale.getDefault()) : value);
        view.setTypeface(typeface);
        view.setTextSize(sizeSp * textScale);
        view.setTextColor(color);
        view.setLineSpacing(0f, lineMultiplier);
        view.setLetterSpacing(tracking);
        view.setIncludeFontPadding(false);
        return view;
    }

    /** Flat rounded fill. */
    public GradientDrawable round(int fill, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dpf(radiusDp));
        return drawable;
    }

    /** Rounded fill with the 1 dp border the deck uses everywhere. */
    public GradientDrawable outlined(int fill, int stroke, float radiusDp) {
        GradientDrawable drawable = round(fill, radiusDp);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    /** Input field and action chips: a capsule whose radius is half its height. */
    public GradientDrawable pill(int fill, int stroke, float radiusDp) {
        return stroke == fill ? round(fill, radiusDp) : outlined(fill, stroke, radiusDp);
    }

    /**
     * Body of a failure card: square on the leading edge, rounded on the trailing one, so the
     * 3 dp stripe view sitting in front of it reads as part of the same shape.
     */
    public GradientDrawable stripedCard(int fill, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        float radius = dpf(radiusDp);
        drawable.setCornerRadii(new float[]{0f, 0f, radius, radius, radius, radius, 0f, 0f});
        return drawable;
    }

    /** Leading accent stripe whose outer corners match {@link #stripedCard(int, float)}. */
    public GradientDrawable leftStripe(int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        float radius = dpf(radiusDp);
        drawable.setCornerRadii(new float[]{radius, radius, 0f, 0f, 0f, 0f, radius, radius});
        return drawable;
    }

    /** Compact status pill (e.g. RECOMMENDED, SELECTED, CURRENT) with subtle tint and hairline border. */
    public TextView badge(String label, int color) {
        TextView view = monoLabel(label, color);
        view.setSingleLine(true);
        view.setBackground(outlined(
                palette.surfaceTint(color, 0.12f),
                Palette.withAlpha(color, 0x55),
                10
        ));
        view.setPadding(dp(8), dp(3), dp(8), dp(3));
        return view;
    }

    /**
     * Compact tactile action button inside cards (model download/select, secondary file attach):
     * visibly distinct from plain labels while keeping a 48 dp minimum touch height.
     */
    public TextView cardActionButton(String label, int color, boolean emphasized, Runnable action) {
        TextView view = monoAt(label, 13f, color, false);
        view.setGravity(android.view.Gravity.CENTER);
        int fill = emphasized
                ? palette.surfaceTint(color, 0.12f)
                : palette.background;
        int pressedFill = palette.surfaceTint(color, 0.22f);
        int border = emphasized
                ? Palette.withAlpha(color, 0x77)
                : palette.stroke;
        int inset = dp(4);
        view.setBackground(new android.graphics.drawable.InsetDrawable(
                pressable(fill, pressedFill, border, 12),
                0, inset, 0, inset
        ));
        view.setPadding(dp(10), dp(8) + inset, dp(10), dp(8) + inset);
        view.setMinHeight(dp(MIN_TOUCH_DP));
        clickable(view, () -> {
            hapticTick(view);
            action.run();
        });
        return view;
    }

    /**
     * Pressed feedback for rows and cards. Android draws the pressed entry of the list, so the
     * 180 ms the spec asks for is the platform's own state transition rather than an animator.
     */
    public StateListDrawable pressable(int fill, int pressedFill, int stroke, float radiusDp) {
        StateListDrawable states = new StateListDrawable();
        states.setEnterFadeDuration(180);
        states.setExitFadeDuration(180);
        states.addState(
                new int[]{android.R.attr.state_pressed},
                outlined(pressedFill, palette.accent, radiusDp)
        );
        states.addState(new int[0], outlined(fill, stroke, radiusDp));
        return states;
    }

    /** Android's minimum comfortable touch target; visuals may be smaller, the hit area is not. */
    public static final int MIN_TOUCH_DP = 48;

    /** Primary button: accent fill, background-coloured text, 1 dp travel when pressed. */
    public TextView primaryButton(String label, Runnable action) {
        TextView view = monoButton(label, palette.background);
        view.setBackground(round(palette.accent, 12));
        view.setGravity(android.view.Gravity.CENTER);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setMinHeight(dp(MIN_TOUCH_DP));
        clickable(view, () -> {
            hapticTick(view);
            action.run();
        });
        view.setOnTouchListener((target, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN -> {
                    target.setAlpha(0.88f);
                    target.setTranslationY(dpf(1));
                }
                case android.view.MotionEvent.ACTION_UP,
                     android.view.MotionEvent.ACTION_CANCEL -> {
                    target.setAlpha(1f);
                    target.setTranslationY(0f);
                }
                default -> {
                }
            }
            return false;
        });
        return view;
    }

    /** Outlined button: the border colour carries the meaning, the fill is a 13% wash of it. */
    public TextView outlinedButton(String label, int color, Runnable action) {
        TextView view = monoButton(label, color);
        view.setBackground(pressable(
                palette.fill(color, 0.05f, 0x00),
                Palette.withAlpha(color, 0x22),
                Palette.withAlpha(color, 0x80),
                12
        ));
        view.setGravity(android.view.Gravity.CENTER);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setMinHeight(dp(MIN_TOUCH_DP));
        clickable(view, () -> {
            hapticTick(view);
            action.run();
        });
        return view;
    }

    /**
     * Action chip above an answer: a compact capsule whose border lights up on press. The capsule
     * is inset inside a 48 dp tall view, so it stays visually small while the hit area meets the
     * touch-target minimum.
     */
    public TextView chip(String label, Runnable action) {
        TextView view = monoLabel(label, palette.textSecondary);
        int inset = dp(8);
        view.setBackground(new android.graphics.drawable.InsetDrawable(pressable(
                palette.background,
                palette.cardFillHover,
                palette.stroke,
                20
        ), 0, inset, 0, inset));
        view.setGravity(android.view.Gravity.CENTER);
        view.setPadding(dp(12), dp(8) + inset, dp(12), dp(8) + inset);
        view.setMinHeight(dp(MIN_TOUCH_DP));
        clickable(view, () -> {
            hapticTick(view);
            action.run();
        });
        return view;
    }

    /** Inline text action such as «СТОП»: small type, but a 48 dp target. */
    public TextView inlineAction(String label, int color, Runnable action) {
        TextView view = monoLabel(label, color);
        view.setGravity(android.view.Gravity.CENTER);
        view.setPadding(dp(11), dp(13), dp(11), dp(13));
        view.setMinHeight(dp(MIN_TOUCH_DP));
        view.setMinWidth(dp(MIN_TOUCH_DP));
        clickable(view, action);
        return view;
    }

    public void clickable(View view, Runnable action) {
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(ignored -> action.run());
    }

    /**
     * Honours the system animation scale: with animations off, infinite loops never start and
     * one-shot entrances jump to their end state.
     */
    public boolean animationsEnabled() {
        float scale = Settings.Global.getFloat(
                context.getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
        );
        return scale > 0f;
    }

    /**
     * Attention pulses settle after a few cycles. A view that animates forever keeps the whole
     * window composing frames for minutes of local inference, stealing shared memory bandwidth and
     * thermal headroom from the decode threads; the elapsed clock already proves liveness.
     */
    public static final int ATTENTION_PULSE_REPEATS = 4;

    /** Starts a bounded alpha pulse that always comes to rest fully opaque; null when disabled. */
    public ObjectAnimator boundedPulse(View target, float dimmest, long halfCycleMs) {
        if (!animationsEnabled()) return null;
        ObjectAnimator pulse = ObjectAnimator.ofFloat(target, View.ALPHA, dimmest, 1f);
        pulse.setDuration(halfCycleMs);
        pulse.setRepeatMode(ObjectAnimator.REVERSE);
        // An even repeat count makes an odd number of runs, so the last run ends on 1f.
        pulse.setRepeatCount(ATTENTION_PULSE_REPEATS);
        pulse.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                target.setAlpha(1f);
            }
        });
        pulse.start();
        return pulse;
    }

    public int dp(float value) {
        return Math.round(value * density);
    }

    public float dpf(float value) {
        return value * density;
    }

    private static Typeface weighted(Typeface base, String family, int weight) {
        if (Build.VERSION.SDK_INT >= 28) return Typeface.create(base, weight, false);
        return Typeface.create(family, Typeface.NORMAL);
    }
}
