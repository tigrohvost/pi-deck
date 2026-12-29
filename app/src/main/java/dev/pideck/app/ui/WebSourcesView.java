package dev.pideck.app.ui;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import dev.pideck.app.core.UiLanguage;

/** One tap reveals the tool's evidence. Opening a URL requires a separate, explicit user action. */
public final class WebSourcesView {
    private WebSourcesView() { }

    public static void attach(LinearLayout footer, DeckStyle style, UiLanguage language,
                              List<ConsoleEntry> entries, ConsoleEntry answer) {
        List<WebSources> receipts = forAnswer(entries, answer);
        if (receipts.isEmpty()) return;
        Set<URI> links = WebSources.answerLinks(answer.text);
        for (WebSources receipt : receipts) {
            LinearLayout.LayoutParams lp = fullWidth();
            lp.topMargin = style.dp(8);
            footer.addView(card(footer.getContext(), style, language, receipt, links), lp);
        }
    }

    static List<WebSources> forAnswer(List<ConsoleEntry> entries, ConsoleEntry answer) {
        List<WebSources> results = new ArrayList<>();
        int end = entries.lastIndexOf(answer);
        if (end < 0) end = entries.size();
        String operation = null;
        for (int i = end - 1; i >= 0; i--) {
            ConsoleEntry item = entries.get(i);
            if (item.channel == ConsoleEntry.Channel.USER) break;
            if (item.channel == ConsoleEntry.Channel.AGENT) {
                // During finishStreaming the last entry still holds the streaming placeholder.
                if (i == end - 1 && item.time == answer.time) continue;
                break;
            }
            if (!item.isTrace()) continue;
            if (operation == null) operation = item.traceOperationId;
            if (!operation.equals(item.traceOperationId)) break;
            if ("web_research".equals(item.verb) && item.toolError.isEmpty() && item.webSources != null
                    && (item.outcome == ConsoleEntry.Outcome.DONE || item.outcome == ConsoleEntry.Outcome.PARTIAL)) {
                results.add(item.webSources);
            }
        }
        Collections.reverse(results);
        return results;
    }

    private static LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private static View card(Context context, DeckStyle style, UiLanguage lang,
                             WebSources receipt, Set<URI> links) {
        Palette p = style.palette;
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(style.outlined(p.cardFill, p.stroke, 14));
        int linked = 0;
        List<String> domains = new ArrayList<>();
        for (int i = 0; i < receipt.sources.size(); i++) {
            WebSources.Source page = receipt.sources.get(i);
            if (links.contains(page.url())) linked++;
            String host = page.url().getHost();
            if (i < receipt.attemptedCount && !domains.contains(host)) domains.add(host);
        }
        String domainLabel = String.join(" · ", domains);
        String summary = lang.pick("Найдено ", "Found ") + receipt.resultCount
                + lang.pick(" · прочитано ", " · read ") + receipt.readCount + "/" + receipt.expectedCount
                + lang.pick(" · в ответе ", " · cited ") + linked;
        String label = receipt.partial() ? lang.pick("Неполная проверка", "Partial coverage")
                : lang.pick("Источники", "Sources");
        if (receipt.cached) label += lang.pick(" · из кэша", " · cached");
        LinearLayout header = new LinearLayout(context) {
            @Override public CharSequence getAccessibilityClassName() {
                return android.widget.Button.class.getName();
            }
        };
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(style.dp(13), style.dp(10), style.dp(13), style.dp(10));
        header.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        header.setBackground(style.pressable(0, p.cardFillHover, 0, 14));
        TextView title = style.rowTitle(label);
        title.setTextColor(receipt.partial() ? p.warn : p.accent);
        header.addView(title, fullWidth());
        LinearLayout.LayoutParams lp = fullWidth();
        lp.topMargin = style.dp(5);
        header.addView(style.monoMeta(summary, p.textSecondary), lp);
        TextView preview = style.monoMeta(domainLabel, p.accent);
        preview.setMaxLines(1);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(preview, new LinearLayout.LayoutParams(lp));
        card.addView(header, fullWidth());

        // Long turns may contain many searches. Construct the rows only when someone opens a card.
        LinearLayout rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setVisibility(View.GONE);
        card.addView(rows, fullWidth());
        String name = label;
        Runnable update = () -> {
            boolean open = rows.getVisibility() == View.VISIBLE;
            title.setText(name + (open ? "  ▴" : "  ▾"));
            preview.setVisibility(open ? View.GONE : View.VISIBLE);
            header.setContentDescription(name + ". " + summary + ". " + domainLabel + ". " + (open
                    ? lang.pick("Свернуть источники", "Hide sources")
                    : lang.pick("Показать источники", "Show sources")));
        };
        style.clickable(header, () -> {
            style.hapticTick(header);
            boolean open = rows.getVisibility() != View.VISIBLE;
            if (open && rows.getChildCount() == 0) {
                if (receipt.expectedCount > receipt.attemptedCount) {
                    TextView note = style.bodySecondary(lang.pick(
                            "Для сравнения не хватило второго источника.",
                            "A second source was unavailable for comparison."));
                    note.setPadding(style.dp(13), 0, style.dp(13), style.dp(9));
                    rows.addView(note, fullWidth());
                }
                for (int i = 0; i < receipt.sources.size(); i++) {
                    WebSources.Source page = receipt.sources.get(i);
                    boolean attempted = i < receipt.attemptedCount;
                    String state = page.read() ? lang.pick("Прочитано", "Read")
                            : attempted ? lang.pick("Не удалось прочитать", "Could not read")
                            : lang.pick("Только в выдаче", "Search result only");
                    if (links.contains(page.url())) state += lang.pick(" · ссылка в ответе", " · cited");
                    rows.addView(sourceRow(context, style, lang, page, state, attempted), fullWidth());
                }
            }
            rows.setVisibility(open ? View.VISIBLE : View.GONE);
            if (open && style.animationsEnabled()) {
                rows.setAlpha(0.35f);
                rows.animate().alpha(1f).setDuration(160L).start();
            }
            update.run();
        });
        update.run();
        return card;
    }

    private static View sourceRow(Context context, DeckStyle style, UiLanguage lang,
                                  WebSources.Source page, String state, boolean attempted) {
        Palette p = style.palette;
        LinearLayout line = new LinearLayout(context) {
            @Override public CharSequence getAccessibilityClassName() {
                return android.widget.Button.class.getName();
            }
        };
        line.setOrientation(LinearLayout.VERTICAL);
        line.setPadding(style.dp(13), style.dp(10), style.dp(13), style.dp(10));
        line.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        line.setBackground(style.pressable(p.panel, p.cardFillHover, p.strokeFaint, 12));
        String host = page.url().getHost();
        TextView domain = style.monoButton(host + "  ›", p.accent);
        domain.setTextDirection(View.TEXT_DIRECTION_LTR);
        domain.setGravity(Gravity.START);
        line.addView(domain, fullWidth());
        if (!page.title().isBlank()) {
            TextView name = style.bodySecondary(page.title());
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = fullWidth();
            lp.topMargin = style.dp(5);
            line.addView(name, lp);
        }
        if (!page.excerpt().isBlank()) {
            TextView excerpt = style.monoMeta(page.excerpt(), p.textSecondary);
            excerpt.setMaxLines(2);
            excerpt.setEllipsize(TextUtils.TruncateAt.END);
            excerpt.setPadding(style.dp(9), style.dp(6), style.dp(9), style.dp(6));
            excerpt.setBackground(style.round(p.background, 8));
            LinearLayout.LayoutParams passage = fullWidth();
            passage.topMargin = style.dp(5);
            line.addView(excerpt, passage);
        }
        LinearLayout.LayoutParams lp = fullWidth();
        lp.topMargin = style.dp(5);
        line.addView(style.monoLabel(state, page.read() ? p.ok : attempted ? p.warn : p.textSecondary), lp);
        line.setContentDescription(host + ". " + state + ". " + page.title());
        style.clickable(line, () -> {
            style.hapticTick(line);
            StringBuilder text = new StringBuilder(state);
            if (!page.title().isBlank()) text.append("\n\n").append(page.title());
            if (!page.excerpt().isBlank()) text.append("\n\n")
                    .append(lang.pick("Фрагмент страницы", "Page excerpt"))
                    .append("\n").append(page.excerpt());
            text.append("\n\n").append(page.url());
            DeckDialogs.show(new AlertDialog.Builder(context)
                    .setTitle(host)
                    .setMessage(text)
                    .setNegativeButton(lang.pick("Закрыть", "Close"), null)
                    .setPositiveButton(lang.pick("Открыть ссылку", "Open link"), (dialog, which) -> {
                        try {
                            context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page.url().toString()))
                                    .addCategory(Intent.CATEGORY_BROWSABLE));
                        } catch (ActivityNotFoundException | SecurityException ignored) {
                            Toast.makeText(context, lang.pick("Не удалось открыть ссылку",
                                    "Could not open the link"), Toast.LENGTH_SHORT).show();
                        }
                    }), style);
        });
        return line;
    }
}
