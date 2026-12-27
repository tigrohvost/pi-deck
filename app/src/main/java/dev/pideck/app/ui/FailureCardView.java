package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Every failure the deck can hit, in one shape.
 *
 * <p>The order is fixed because it is the order a stuck user needs: what class of thing broke,
 * what happened in plain words, what it cost, what the deck already saved, and the one action
 * that continues. No error code in the headline and no blame — a corrupt download and a killed
 * Termux are the same kind of event to the person holding the phone.
 */
@SuppressLint("ViewConstructor")
public final class FailureCardView extends LinearLayout {
    private final DeckStyle style;
    private final boolean blocking;
    private final TextView category;
    private final LinearLayout body;
    private TextView primaryView;
    private TextView secondaryView;
    private boolean resolved;

    /** One failure, ready to render. */
    public static final class Failure {
        public final String category;
        public final String title;
        public final String cause;
        /** What survived — listed so the user does not have to guess. */
        public final List<String> recovered = new ArrayList<>();
        /** Blocking failures keep their recovery actions until the problem is fixed. */
        public final boolean blocking;
        public String primaryLabel = "";
        public Runnable primary;
        public String secondaryLabel = "";
        public Runnable secondary;

        public Failure(String category, String title, String cause, boolean blocking) {
            this.category = category;
            this.title = title;
            this.cause = cause;
            this.blocking = blocking;
        }

        public Failure recovered(String... items) {
            for (String item : items) recovered.add(item);
            return this;
        }

        public Failure primary(String label, Runnable action) {
            this.primaryLabel = label;
            this.primary = action;
            return this;
        }

        public Failure secondary(String label, Runnable action) {
            this.secondaryLabel = label;
            this.secondary = action;
            return this;
        }

        /** Flattened for the stored transcript, where the buttons cannot survive. */
        public String transcriptText() {
            StringBuilder text = new StringBuilder(category).append(". ").append(title);
            if (!cause.isEmpty()) text.append('\n').append(cause);
            for (String item : recovered) text.append("\n· ").append(item);
            return text.toString();
        }
    }

    public FailureCardView(Context context, DeckStyle style, Failure failure) {
        super(context);
        this.style = style;
        this.blocking = failure.blocking;
        Palette palette = style.palette;
        setOrientation(VERTICAL);
        body = new LinearLayout(context);
        body.setOrientation(VERTICAL);
        body.setBackground(style.outlined(palette.panel, palette.stroke, 16));
        body.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16));
        addView(body, matchWidth());

        category = style.monoLabel(failure.category, failure.blocking ? palette.errorText : palette.warn);
        body.addView(category, matchWidth());

        TextView title = style.cardTitle(failure.title);
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        LinearLayout.LayoutParams titleLp = matchWidth();
        titleLp.topMargin = style.dp(8);
        body.addView(title, titleLp);

        if (!failure.cause.isEmpty()) {
            TextView cause = style.bodySecondary(failure.cause);
            LinearLayout.LayoutParams causeLp = matchWidth();
            causeLp.topMargin = style.dp(8);
            body.addView(cause, causeLp);
        }

        if (!failure.recovered.isEmpty()) {
            LinearLayout saved = new LinearLayout(context);
            saved.setOrientation(VERTICAL);
            saved.setBackground(style.round(palette.background, 14));
            saved.setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12));
            for (int index = 0; index < failure.recovered.size(); index++) {
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(HORIZONTAL);
                TextView check = style.monoTrace("✓", palette.ok);
                check.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                LayoutParams mark = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                mark.setMarginEnd(style.dp(8));
                row.addView(check, mark);
                row.addView(style.bodySecondary(failure.recovered.get(index)), new LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));
                LinearLayout.LayoutParams rowLp = matchWidth();
                if (index > 0) rowLp.topMargin = style.dp(8);
                saved.addView(row, rowLp);
            }
            LinearLayout.LayoutParams savedLp = matchWidth();
            savedLp.topMargin = style.dp(12);
            body.addView(saved, savedLp);
        }

        if (failure.primary != null) {
            primaryView = style.primaryButton(failure.primaryLabel, failure.primary);
            LinearLayout.LayoutParams primaryLp = matchWidth();
            primaryLp.topMargin = style.dp(16);
            body.addView(primaryView, primaryLp);
        }

        if (failure.secondary != null) {
            secondaryView = style.outlinedButton(failure.secondaryLabel, palette.textSecondary, failure.secondary);
            LayoutParams secondaryLp = matchWidth();
            secondaryLp.topMargin = style.dp(primaryView == null ? 16 : 8);
            body.addView(secondaryView, secondaryLp);
        }
    }

    /**
     * A warning-style recovery card must not keep offering a stale action after the user has
     * successfully started a newer turn. Blocking setup failures remain actionable.
     */
    public void resolveNonBlocking(String message) {
        if (blocking || resolved) return;
        resolved = true;
        if (primaryView != null) {
            body.removeView(primaryView);
            primaryView = null;
        }
        if (secondaryView != null) {
            body.removeView(secondaryView);
            secondaryView = null;
        }
        category.setTextColor(style.palette.textSecondary);
        TextView status = style.monoTrace("✓ " + message, style.palette.ok);
        LinearLayout.LayoutParams statusLp = matchWidth();
        statusLp.topMargin = style.dp(12);
        body.addView(status, statusLp);
    }

    private LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
    }
}
