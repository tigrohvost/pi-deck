package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import dev.pideck.app.core.UiLanguage;

/**
 * The pause before the agent changes something it did not create.
 *
 * <p>The card is what makes the AGENTS.md rule — explain the intent before overwriting user data
 * — visible: the agent's own words for why, and enough of the diff to judge them. The
 * destructive-looking action is not red, because it is the one the user asked for and the agent
 * has just justified; the red would be theatre.
 */
@SuppressLint("ViewConstructor")
public final class DecisionCardView extends LinearLayout {
    /** One pending overwrite, as the bridge described it. */
    public static final class Decision {
        public final String approvalId;
        public final String path;
        public final String reason;
        public final int addedLines;
        public final int removedLines;
        public final boolean selfCreated;
        public final List<String> preview = new ArrayList<>();

        public Decision(
                String approvalId,
                String path,
                String reason,
                int addedLines,
                int removedLines,
                boolean selfCreated
        ) {
            this.approvalId = approvalId;
            this.path = path == null ? "" : path;
            this.reason = reason == null ? "" : reason;
            this.addedLines = addedLines;
            this.removedLines = removedLines;
            this.selfCreated = selfCreated;
        }

        public String fileName() {
            int slash = path.lastIndexOf('/');
            return slash < 0 || slash == path.length() - 1 ? path : path.substring(slash + 1);
        }

        /** Flattened for the stored transcript, where the buttons cannot survive. */
        public String transcriptText() {
            return "Нужно ваше решение: перезаписать " + fileName() + ".\n" + reason;
        }

        public String transcriptText(UiLanguage language) {
            return language.pick(
                    "Нужно ваше решение: перезаписать " + fileName() + ".\n" + reason,
                    "Your decision is required: overwrite " + fileName() + ".\n" + reason
            );
        }
    }

    public interface Listener {
        void onDecision(String approvalId, boolean confirmed);
    }

    public DecisionCardView(
            Context context,
            DeckStyle style,
            Decision decision,
            UiLanguage language,
            Listener listener
    ) {
        super(context);
        UiLanguage selectedLanguage = language == null
                ? UiLanguage.RUSSIAN : language;
        Palette palette = style.palette;
        setOrientation(VERTICAL);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(VERTICAL);
        card.setBackground(style.outlined(
                palette.panel, palette.stroke, 16
        ));
        card.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16));
        addView(card, matchWidth());

        card.addView(style.monoLabel(
                selectedLanguage.pick("Подтверждение записи", "Write approval"),
                palette.warn
        ));

        TextView title = style.cardTitle(selectedLanguage.pick("Перезаписать файл?", "Overwrite this file?"));
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        LayoutParams titleLp = matchWidth();
        titleLp.topMargin = style.dp(8);
        card.addView(title, titleLp);

        if (!decision.path.isBlank()) {
            TextView path = style.monoTrace(decision.path, palette.accent);
            path.setTypeface(style.monoTypeface());
            path.setTextIsSelectable(true);
            LayoutParams pathLp = matchWidth();
            pathLp.topMargin = style.dp(8);
            card.addView(path, pathLp);
        }

        if (!decision.reason.isEmpty()) {
            TextView reason = style.bodySecondary(decision.reason);
            LayoutParams reasonLp = matchWidth();
            reasonLp.topMargin = style.dp(8);
            card.addView(reason, reasonLp);
        }

        if (!decision.preview.isEmpty()) {
            LinearLayout diffFrame = new LinearLayout(context);
            diffFrame.setOrientation(VERTICAL);
            diffFrame.setBackground(style.round(palette.background, 14));
            diffFrame.setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12));

            HorizontalScrollView scroller = new HorizontalScrollView(context);
            scroller.setHorizontalScrollBarEnabled(true);
            scroller.setScrollbarFadingEnabled(true);
            scroller.setHorizontalFadingEdgeEnabled(true);
            scroller.setFadingEdgeLength(style.dp(20));

            LinearLayout diffLines = new LinearLayout(context);
            diffLines.setOrientation(VERTICAL);
            for (String line : decision.preview) {
                int color = line.startsWith("+")
                        ? palette.ok
                        : line.startsWith("−") || line.startsWith("-")
                        ? palette.errorText
                        : palette.muted;
                TextView row = style.monoTrace(line, color);
                row.setTypeface(style.monoTypeface());
                row.setSingleLine(true);
                diffLines.addView(row, new LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ));
            }
            scroller.addView(diffLines);
            diffFrame.addView(scroller, matchWidth());

            String removed = "−" + decision.removedLines;
            String added = "+" + decision.addedLines;
            String summaryText = removed + "  ·  " + added;
            SpannableString summarySpan = new SpannableString(summaryText);
            summarySpan.setSpan(
                    new ForegroundColorSpan(palette.errorText),
                    0, removed.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            );
            summarySpan.setSpan(
                    new ForegroundColorSpan(palette.ok),
                    summaryText.length() - added.length(), summaryText.length(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            );
            TextView summary = style.monoTrace("", palette.muted);
            summary.setText(summarySpan);
            summary.setContentDescription(selectedLanguage.pick(
                    "Удалено строк " + decision.removedLines + ", добавлено " + decision.addedLines,
                    decision.removedLines + " lines removed, " + decision.addedLines + " added"));
            LayoutParams summaryLp = matchWidth();
            summaryLp.topMargin = style.dp(8);
            diffFrame.addView(summary, summaryLp);

            LayoutParams diffLp = matchWidth();
            diffLp.topMargin = style.dp(12);
            card.addView(diffFrame, diffLp);
        }

        TextView note = style.caption(decision.selfCreated
                ? selectedLanguage.pick(
                        "Агент создал файл в этой сессии. Для таких файлов подтверждение можно отключить в настройках ядра.",
                        "The agent created this file in this session. You can turn off these prompts in Core settings.")
                : selectedLanguage.pick(
                        "Для перезаписи этого файла всегда требуется ваше разрешение.",
                        "Overwriting this file always requires your approval."));
        LayoutParams noteLp = matchWidth();
        noteLp.topMargin = style.dp(12);
        card.addView(note, noteLp);

        addActions(card, style,
                style.primaryButton(selectedLanguage.pick("Перезаписать", "Overwrite"),
                        () -> listener.onDecision(decision.approvalId, true)),
                style.outlinedButton(selectedLanguage.pick("Оставить без изменений", "Leave unchanged"),
                        palette.textSecondary, () -> listener.onDecision(decision.approvalId, false)));
    }

    /** Full-width actions keep both choices legible at the largest text setting. */
    static void addActions(LinearLayout card, DeckStyle style, TextView primary, TextView secondary) {
        LayoutParams first = matchWidth();
        first.topMargin = style.dp(16);
        card.addView(primary, first);
        LayoutParams second = matchWidth();
        second.topMargin = style.dp(8);
        card.addView(secondary, second);
    }

    private static LayoutParams matchWidth() {
        return new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
