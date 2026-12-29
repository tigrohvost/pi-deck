package dev.pideck.app.ui;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import dev.pideck.app.core.UiLanguage;

/** A completed tool operation is evidence of a change. A proposed diff by itself is not. */
public final class FileResults {
    private FileResults() {}

    public static boolean isFileAction(String verb) {
        return switch (verb) {
            case "create", "write", "edit", "delete" -> true;
            default -> false;
        };
    }

    /** Never print raw arguments (including file content) or hand off a truncated path. */
    public static String target(String args) {
        try {
            JSONObject object = new JSONObject(args);
            for (String name : List.of("path", "file", "filePath")) {
                if (object.opt(name) instanceof String value && valid(value)) return value;
            }
        } catch (JSONException ignored) {
            // Truncated input is not a usable file target.
        }
        return "";
    }

    private static boolean valid(String path) {
        return !path.isBlank() && path.length() <= 1024 && !path.endsWith("…")
                && path.chars().noneMatch(Character::isISOControl);
    }

    static Map<String, ConsoleEntry> changes(List<ConsoleEntry> entries, ConsoleEntry answer) {
        Map<String, ConsoleEntry> result = new LinkedHashMap<>();
        int end = entries.lastIndexOf(answer);
        if (end < 0) end = entries.size();
        String operation = null;
        for (int i = end - 1; i >= 0; i--) {
            ConsoleEntry entry = entries.get(i);
            if (entry.channel == ConsoleEntry.Channel.USER || entry.channel == ConsoleEntry.Channel.AGENT) break;
            if (!entry.isTrace()) continue;
            if (operation == null) operation = entry.traceOperationId;
            if (!operation.equals(entry.traceOperationId)) break;
            if (entry.outcome == ConsoleEntry.Outcome.DONE && entry.toolError.isEmpty()
                    && !entry.detail.isBlank() && isFileAction(entry.verb) && valid(entry.text)) {
                result.putIfAbsent(entry.text, entry);
            }
        }
        return result;
    }

    /** Report only a test receipt after the last confirmed edit in this turn. */
    static String verification(List<ConsoleEntry> entries, ConsoleEntry answer, UiLanguage lang) {
        int end = entries.lastIndexOf(answer);
        if (end < 0) end = entries.size();
        String operation = null;
        for (int i = end - 1; i >= 0; i--) {
            ConsoleEntry item = entries.get(i);
            if (item.channel == ConsoleEntry.Channel.USER || item.channel == ConsoleEntry.Channel.AGENT) break;
            if (!item.isTrace()) continue;
            if (operation == null) operation = item.traceOperationId;
            if (!operation.equals(item.traceOperationId)) break;
            if (isFileAction(item.verb) && item.outcome == ConsoleEntry.Outcome.DONE) break;
            if ("run_tests".equals(item.verb) && !item.detail.isBlank()) {
                return lang.pick("Проверка · ", "Verification · ") + item.detail;
            }
        }
        return lang.pick("Запуск тестов не подтверждён",
                "No confirmed test run after the changes");
    }

    /** Only a unique live match may inherit the preview. Never persist file contents to history. */
    static ConsoleEntry match(List<ConsoleEntry> entries, String path) {
        ConsoleEntry match = null;
        for (int i = entries.size() - 1; i >= 0; i--) {
            ConsoleEntry entry = entries.get(i);
            if (entry.channel == ConsoleEntry.Channel.USER) break;
            if (!entry.isTrace() || !entry.detail.isBlank() || !isFileAction(entry.verb)
                    || !valid(entry.text)) continue;
            if (path.equals(entry.text) || (!entry.text.startsWith("/") && path.endsWith("/" + entry.text))) {
                if (match != null) return null;
                match = entry;
            }
        }
        return match;
    }

    static void attach(LinearLayout footer, DeckStyle style, UiLanguage lang, List<ConsoleEntry> entries,
                       ConsoleEntry answer, Consumer<String> open,
                       IdentityHashMap<ConsoleEntry, DecisionCardView.Decision> previews) {
        Map<String, ConsoleEntry> changes = changes(entries, answer);
        if (changes.isEmpty()) return;
        Palette p = style.palette;
        LinearLayout card = new LinearLayout(footer.getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(style.outlined(p.cardFill, p.stroke, 14));
        LinearLayout list = new LinearLayout(footer.getContext());
        list.setOrientation(LinearLayout.VERTICAL);
        list.setVisibility(View.GONE);
        String header = lang.pick("Изменения файлов · ", "File changes · ") + changes.size();
        TextView toggle = style.inlineAction(header + "  ▾", p.accent, () -> {});
        toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        style.clickable(toggle, () -> {
            style.hapticTick(toggle);
            boolean expand = list.getVisibility() == View.GONE;
            toggle.setText(header + (expand ? "  ▴" : "  ▾"));
            list.setVisibility(expand ? View.VISIBLE : View.GONE);
        });
        card.addView(toggle, width());
        for (ConsoleEntry change : changes.values()) {
            String path = change.text;
            boolean deleted = change.verb.equals("delete");
            String action = switch (change.verb) {
                case "delete" -> lang.pick("Удалён", "Deleted");
                case "edit" -> lang.pick("Изменён", "Edited");
                case "create" -> lang.pick("Создан", "Created");
                default -> lang.pick("Записан", "Written");
            };
            TextView title = style.monoTrace(action + " · " + path, deleted ? p.warn : p.text);
            title.setTextIsSelectable(true);
            title.setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8));
            list.addView(title, width());
            DecisionCardView.Decision approved = previews.get(change);
            if (approved != null && !approved.preview.isEmpty()) {
                TextView label = style.caption(lang.pick("Согласованный фрагмент", "Approved preview")
                        + "  +" + approved.addedLines + "  −" + approved.removedLines);
                label.setPadding(style.dp(12), 0, style.dp(12), style.dp(6));
                list.addView(label, width());
                for (String line : approved.preview) {
                    int color = line.startsWith("+") ? p.ok
                            : line.startsWith("-") || line.startsWith("−") ? p.errorText : p.textSecondary;
                    TextView text = style.monoTrace(line, color);
                    text.setBackgroundColor(p.background);
                    text.setPadding(style.dp(12), style.dp(3), style.dp(12), style.dp(3));
                    text.setTextIsSelectable(true);
                    list.addView(text, width());
                }
            }
            if (!deleted) {
                TextView button = style.inlineAction(lang.pick("Скопировать путь и открыть Termux",
                        "Copy path and open Termux"), p.accent, () -> open.accept(path));
                button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                list.addView(button, width());
            }
        }
        TextView tests = style.caption(verification(entries, answer, lang));
        tests.setPadding(style.dp(12), 0, style.dp(12), style.dp(10));
        card.addView(tests, width());
        card.addView(list, width());
        LinearLayout.LayoutParams lp = width();
        lp.topMargin = style.dp(8);
        footer.addView(card, lp);
    }

    private static LinearLayout.LayoutParams width() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }
}
