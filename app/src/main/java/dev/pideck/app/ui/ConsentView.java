package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.pideck.app.core.UiLanguage;

/** Explain local inference, Termux permissions and network use before enabling the agent. */
@SuppressLint("ViewConstructor")
public final class ConsentView extends ScrollView {
    public interface Listener {
        void onConsentGranted(boolean askBeforeOverwrite);
    }

    private final DeckStyle style;
    private final UiLanguage language;

    public ConsentView(Context context, DeckStyle style, String workspacePath,
                       UiLanguage language, Listener listener) {
        super(context);
        this.style = style;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        Palette p = style.palette;
        setBackgroundColor(p.background);
        setFillViewport(true);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(24));
        addView(column, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        column.addView(style.monoLabel(t("Шаг 2 из 2", "Step 2 of 2"), p.accent));
        column.addView(style.screenTitle(t("Доступ агента", "Agent access")), full(8));
        column.addView(style.bodySecondary(t(
                "Модель работает на телефоне. Для генерации ответов переписка не отправляется на сервер.",
                "The model runs on your phone. Your conversation stays on the device during inference."
        )), full(8));

        LinearLayout files = section(t("Файлы и команды", "Files and commands"), t(
                "Агент может читать, создавать и менять файлы, запускать Bash, Git и Python с правами Termux.",
                "The agent can read, create and edit files and run Bash, Git and Python with Termux permissions."
        ));
        files.addView(style.monoLabel(t("Рабочая папка", "Workspace"), p.accent), full(12));
        TextView path = style.monoMeta(workspacePath, p.text);
        path.setTextIsSelectable(true);
        files.addView(path, full(4));
        column.addView(files, full(16));

        column.addView(section(t("Границы доступа", "Access limits"), t(
                "Команды могут работать и за пределами этой папки. Приложение не даёт агенту root-доступ "
                        + "или доступ к закрытым данным других приложений.",
                "Commands can reach beyond this folder. The app does not grant root access or access "
                        + "to other apps’ private data."
        )), full(12));
        column.addView(section(t("Интернет", "Internet"), t(
                "Поиск и погода передают внешним сервисам запросы, адреса страниц или названия мест. "
                        + "Команды Termux тоже могут отправлять данные в сеть.",
                "Search and weather tools send queries, URLs or place names to external services. "
                        + "Termux commands can also send data over the network."
        )), full(12));

        CheckBox ask = new CheckBox(context);
        ask.setChecked(true);
        ask.setText(t("Спрашивать перед изменением файлов, которые агент не создавал",
                "Ask before changing files the agent did not create"));
        ask.setTypeface(style.sansMediumTypeface());
        ask.setTextSize(14f * style.textScale());
        ask.setLineSpacing(0f, 1.18f);
        ask.setTextColor(p.text);
        ask.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        ask.setButtonTintList(ColorStateList.valueOf(p.accent));
        ask.setPadding(style.dp(8), style.dp(12), style.dp(8), style.dp(12));
        ask.setMinHeight(style.dp(48));
        column.addView(ask, full(12));
        TextView allow = style.primaryButton(t("Разрешить доступ", "Allow access"),
                () -> listener.onConsentGranted(ask.isChecked()));
        allow.setBackground(style.round(p.accent, 16));
        column.addView(allow, full(16));
    }

    private LinearLayout section(String title, String content) {
        LinearLayout block = new LinearLayout(getContext());
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackground(style.round(style.palette.panel, 16));
        int inset = style.dp(16);
        block.setPadding(inset, inset, inset, inset);
        block.addView(style.cardTitle(title), full(0));
        block.addView(style.bodySecondary(content), full(8));
        return block;
    }

    private LinearLayout.LayoutParams full(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = style.dp(top);
        return lp;
    }

    private String t(String ru, String en) {
        return language.pick(ru, en);
    }
}
