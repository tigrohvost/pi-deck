package dev.pideck.app.ui;

import android.app.AlertDialog;
import android.graphics.drawable.InsetDrawable;
import android.view.Window;
import android.widget.Button;
import android.widget.TextView;

/**
 * Keeps platform AlertDialogs visually anchored to the active NORD / DECK palette instead of
 * flashing stock Material grey over the deck.
 */
public final class DeckDialogs {
    private DeckDialogs() {
    }

    public static AlertDialog show(AlertDialog.Builder builder, DeckStyle style) {
        return show(builder, style, false);
    }

    public static AlertDialog show(
            AlertDialog.Builder builder,
            DeckStyle style,
            boolean destructivePositive
    ) {
        AlertDialog dialog = builder.create();
        dialog.show();
        apply(dialog, style, destructivePositive);
        return dialog;
    }

    public static void apply(AlertDialog dialog, DeckStyle style) {
        apply(dialog, style, false);
    }

    public static void apply(
            AlertDialog dialog,
            DeckStyle style,
            boolean destructivePositive
    ) {
        if (dialog == null || style == null) return;
        Palette p = style.palette;
        Window window = dialog.getWindow();
        if (window != null) {
            int inset = style.dp(16);
            window.setBackgroundDrawable(new InsetDrawable(
                    style.round(p.panel, 16), inset, inset, inset, inset
            ));
        }

        int titleId = dialog.getContext().getResources()
                .getIdentifier("alertTitle", "id", "android");
        if (titleId != 0) {
            TextView title = dialog.findViewById(titleId);
            if (title != null) {
                title.setTypeface(style.sansMediumTypeface());
                title.setTextColor(p.text);
                title.setTextSize(20f * style.textScale());
                title.setSingleLine(false);
                title.setMaxLines(5);
                title.setLetterSpacing(0f);
                if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
            }
        }
        TextView message = dialog.findViewById(android.R.id.message);
        if (message != null) {
            message.setTypeface(style.sansTypeface());
            message.setTextColor(p.textSecondary);
            message.setTextSize(15f * style.textScale());
            message.setLineSpacing(0f, 1.25f);
        }

        styleButton(
                dialog.getButton(AlertDialog.BUTTON_POSITIVE),
                style,
                destructivePositive ? p.errorText : p.accent
        );
        styleButton(dialog.getButton(AlertDialog.BUTTON_NEGATIVE), style, p.textSecondary);
        styleButton(dialog.getButton(AlertDialog.BUTTON_NEUTRAL), style, p.textSecondary);
    }

    private static void styleButton(Button button, DeckStyle style, int color) {
        if (button == null) return;
        button.setTypeface(style.sansMediumTypeface());
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setMaxLines(4);
        button.setMinWidth(style.dp(DeckStyle.MIN_TOUCH_DP));
        button.setTextColor(color);
        button.setTextSize(14f * style.textScale());
        button.setLetterSpacing(0f);
        button.setMinHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
    }
}
