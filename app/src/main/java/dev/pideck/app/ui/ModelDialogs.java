package dev.pideck.app.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

import dev.pideck.app.core.ModelLifecycle;
import dev.pideck.app.core.UiLanguage;

/** The quick picker can only start verified installs. File management stays in model details. */
public final class ModelDialogs {
    private ModelDialogs() {}

    public static void picker(Context context, DeckStyle style, UiLanguage language,
                              List<CoreRootView.ModelRow> installed, boolean locked, Runnable all) {
        LinearLayout list = content(context, style);
        AlertDialog dialog = dialog(context, language, list, language.pick("На телефоне", "On this phone"))
                .setNeutralButton(language.pick("Все модели", "All models"), (d, w) -> all.run())
                .create();
        String note = installed.isEmpty()
                ? language.pick("Сначала установите модель в разделе «Ядро».",
                                "Install a model in Core first.")
                : locked ? language.pick("Сменить модель можно после завершения задачи.",
                                         "You can switch models once the task finishes.")
                : language.pick("Смена модели перезапустит ядро. История останется в сессии.",
                                "Changing models restarts the core and keeps your session history.");
        list.addView(style.bodySecondary(note));
        for (CoreRootView.ModelRow model : installed) {
            boolean active = model.stage == ModelLifecycle.Stage.ACTIVE;
            boolean enabled = !locked && !active && model.action != null;
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10));
            row.setMinimumHeight(style.dp(48));
            row.setBackground(style.pressable(
                    model.selected ? style.palette.surfaceTint(style.palette.accent, 0.12f)
                            : style.palette.background,
                    style.palette.cardFillHover, style.palette.stroke, 12));
            row.addView(style.rowTitle(model.title));
            String status = active ? language.pick("Активна", "Active")
                    : enabled ? model.actionLabel : model.state;
            row.addView(style.monoMeta(model.meta + " · " + status,
                    active ? style.palette.ok : enabled ? style.palette.accent : style.palette.textSecondary));
            if (!model.measurement.isEmpty()) {
                row.addView(style.monoMeta(model.measurement, style.palette.textSecondary));
            }
            if (enabled) {
                style.clickable(row, () -> {
                    style.hapticTick(row);
                    dialog.dismiss();
                    model.action.run();
                });
                row.setContentDescription(model.title + ", " + status + ", " + model.meta
                        + (model.measurement.isEmpty() ? "" : ", " + model.measurement));
            }
            list.addView(row, spaced(style));
        }
        dialog.show();
        DeckDialogs.apply(dialog, style);
    }

    public static void details(Context context, DeckStyle style, UiLanguage language,
                               CoreRootView.ModelRow model, String description, Runnable page) {
        LinearLayout list = content(context, style);
        AlertDialog dialog = dialog(context, language, list, model.title)
                .setNeutralButton(language.pick("Страница модели", "Model page"), (d, w) -> page.run())
                .create();
        list.addView(style.monoMeta(model.state, model.stateColor == style.palette.muted
                ? style.palette.textSecondary : model.stateColor));
        if (model.actionLabel != null) {
            TextView primary = style.primaryButton(model.actionLabel, () -> {
                dialog.dismiss();
                if (model.action != null) model.action.run();
            });
            primary.setEnabled(model.action != null && model.available);
            if (!primary.isEnabled()) primary.setAlpha(.55f);
            list.addView(primary, spaced(style));
        }
        if (!model.deleteSource) addSecondary(list, dialog, style, model);
        list.addView(style.bodySecondary(description), spaced(style));
        if (model.deleteSource) addSecondary(list, dialog, style, model);
        dialog.show();
        DeckDialogs.apply(dialog, style);
    }

    private static void addSecondary(LinearLayout list, AlertDialog dialog, DeckStyle style,
                                     CoreRootView.ModelRow model) {
        if (model.secondaryLabel == null) return;
        TextView secondary = style.outlinedButton(model.secondaryLabel,
                model.deleteSource ? style.palette.errorText : style.palette.textSecondary, () -> {
                    dialog.dismiss();
                    if (model.secondary != null) model.secondary.run();
                });
        secondary.setEnabled(model.secondary != null);
        if (!secondary.isEnabled()) secondary.setAlpha(.55f);
        list.addView(secondary, spaced(style));
    }

    private static LinearLayout content(Context context, DeckStyle style) {
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(style.dp(22), style.dp(12), style.dp(22), style.dp(8));
        return body;
    }

    private static AlertDialog.Builder dialog(Context context, UiLanguage language,
                                              LinearLayout body, String title) {
        ScrollView scroll = new ScrollView(context);
        scroll.addView(body);
        return new AlertDialog.Builder(context)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton(language.pick("Закрыть", "Close"), null);
    }

    private static LinearLayout.LayoutParams spaced(DeckStyle style) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = style.dp(12);
        return lp;
    }
}
