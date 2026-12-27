package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import dev.pideck.app.core.UiLanguage;

/** Android-owned boundary between a read-only planning pass and plan execution. */
@SuppressLint("ViewConstructor")
public final class PlanDecisionCardView extends LinearLayout {
    public static final class Decision {
        public final String approvalId;
        public final String goal;
        public final List<String> steps = new ArrayList<>();

        public Decision(String approvalId, String goal) {
            this.approvalId = approvalId == null ? "" : approvalId;
            this.goal = goal == null ? "" : goal;
        }

        public String transcriptText(UiLanguage language) {
            return language.pick(
                    "План готов: " + steps.size() + " шагов. Ожидается решение об исполнении.",
                    "Plan ready: " + steps.size() + " steps. Waiting for execution approval."
            );
        }
    }

    public interface Listener {
        void onDecision(String approvalId, boolean confirmed);
    }

    public PlanDecisionCardView(
            Context context,
            DeckStyle style,
            Decision decision,
            UiLanguage language,
            Listener listener
    ) {
        super(context);
        UiLanguage selected = language == null ? UiLanguage.RUSSIAN : language;
        Palette palette = style.palette;
        setOrientation(VERTICAL);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(VERTICAL);
        card.setBackground(style.outlined(
                palette.panel, palette.stroke, 16
        ));
        card.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16));
        addView(card, matchWidth());

        card.addView(style.monoLabel(selected.pick("План готов", "Plan ready"), palette.accent));
        TextView title = style.cardTitle(selected.pick(
                "Выполнить этот план?", "Execute this plan?"
        ));
        LayoutParams titleLp = matchWidth();
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        titleLp.topMargin = style.dp(8);
        card.addView(title, titleLp);

        if (!decision.goal.isBlank()) {
            TextView goal = style.bodySecondary(decision.goal);
            LayoutParams goalLp = matchWidth();
            goalLp.topMargin = style.dp(8);
            card.addView(goal, goalLp);
        }

        LinearLayout list = new LinearLayout(context);
        list.setOrientation(VERTICAL);
        list.setBackground(style.round(palette.background, 14));
        list.setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12));
        for (int index = 0; index < decision.steps.size(); index++) {
            LinearLayout stepRow = new LinearLayout(context);
            stepRow.setOrientation(HORIZONTAL);
            stepRow.setGravity(Gravity.TOP);
            TextView num = style.rowTitle((index + 1) + ".");
            num.setTextColor(palette.accent);
            LayoutParams number = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            number.setMarginEnd(style.dp(8));
            stepRow.addView(num, number);
            TextView row = style.bodySecondary(decision.steps.get(index));
            stepRow.addView(row, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LayoutParams rowLp = matchWidth();
            if (index > 0) rowLp.topMargin = style.dp(8);
            list.addView(stepRow, rowLp);
        }
        LayoutParams listLp = matchWidth();
        listLp.topMargin = style.dp(12);
        card.addView(list, listLp);

        TextView note = style.caption(selected.pick(
                "Пока ничего не изменилось. На подтверждение есть 2 минуты. Права на запись останутся прежними.",
                "Nothing has changed yet. You have 2 minutes to approve. Write permissions stay the same."
        ));
        LayoutParams noteLp = matchWidth();
        noteLp.topMargin = style.dp(12);
        card.addView(note, noteLp);

        DecisionCardView.addActions(card, style,
                style.primaryButton(selected.pick("Выполнить план", "Run plan"),
                        () -> listener.onDecision(decision.approvalId, true)),
                style.outlinedButton(selected.pick("Не выполнять", "Skip this plan"),
                        palette.textSecondary, () -> listener.onDecision(decision.approvalId, false)));
    }

    private LayoutParams matchWidth() {
        return new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
    }
}
