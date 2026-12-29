package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.pideck.app.core.UiLanguage;

/** Tool summaries and expandable original arguments, in execution order. */
@SuppressLint("ViewConstructor")
public final class TraceFeedView extends LinearLayout {
    private static final int COLLAPSE_FROM = 3;
    private final DeckStyle style;
    private final UiLanguage language;
    private final List<ToolRow> rows = new ArrayList<>();
    private final TextView expander;
    private boolean expanded;

    public TraceFeedView(Context context, DeckStyle style, UiLanguage language) {
        super(context);
        this.style = style;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        setOrientation(VERTICAL);
        setBackground(style.outlined(style.palette.cardFill, style.palette.strokeFaint, 16));
        setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4));
        expander = style.inlineAction("", style.palette.accent, () -> {
            style.hapticTick(this);
            expanded = !expanded;
            applyCollapse();
        });
        expander.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        addView(expander, fullWidth());
        expander.setVisibility(GONE);
    }

    private static String target(String argument) {
        String value = argument == null ? "" : argument.trim();
        if (!value.startsWith("{")) return value;
        try {
            JSONObject args = new JSONObject(value);
            for (String key : new String[]{"request", "location", "path", "file", "filePath",
                    "command", "pattern", "query", "host", "capability"}) {
                String field = args.optString(key, "").trim();
                if (!field.isEmpty()) return field;
            }
        } catch (JSONException ignored) {
            // Older transcripts can hold an incomplete JSON object. Preserve it in details.
        }
        return "";
    }

    private static String pageAddress(String value) {
        if (!value.regionMatches(true, 0, "http://", 0, 7)
                && !value.regionMatches(true, 0, "https://", 0, 8)) return "";
        try {
            URI uri = URI.create(value);
            if (uri.getHost() == null) return "";
            String path = uri.getRawPath();
            return uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
                    + (path == null || path.equals("/") ? "" : path);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    /** Same concise label for the phase indicator and the transcript. */
    public static String operation(String verb, String argument, UiLanguage language) {
        UiLanguage l = language == null ? UiLanguage.RUSSIAN : language;
        String key = verb == null ? "" : verb.trim().toLowerCase(Locale.ROOT);
        if (key.startsWith("pideck_")) key = key.substring(7);
        return switch (key) {
            case "web_research" -> pageAddress(target(argument)).isEmpty()
                    ? l.pick("Веб-поиск", "Web search") : l.pick("Чтение страницы", "Reading page");
            case "weather" -> l.pick("Прогноз погоды", "Weather forecast");
            case "ping" -> l.pick("Проверка связи", "Checking connection");
            case "read" -> l.pick("Чтение файла", "Reading file");
            case "write" -> l.pick("Запись файла", "Writing file");
            case "create" -> l.pick("Создание файла", "Creating file");
            case "edit", "edit_text", "replace_lines" -> l.pick("Изменение файла", "Editing file");
            case "delete" -> l.pick("Удаление файла", "Deleting file");
            case "bash" -> l.pick("Запуск команды", "Running command");
            case "code_nav", "grep", "find" -> l.pick("Поиск по проекту", "Project search");
            case "ls" -> l.pick("Просмотр папки", "Listing folder");
            case "run_tests" -> l.pick("Запуск тестов", "Running tests");
            case "load_tools" -> l.pick("Загрузка инструментов", "Loading tools");
            case "", "tool" -> l.pick("Вызов инструмента", "Tool call");
            default -> verb;
        };
    }

    public void add(String verb, String argument, String detail) {
        add(ConsoleEntry.trace(verb, argument, detail));
    }

    void add(ConsoleEntry entry) {
        ToolRow row = new ToolRow(getContext(), entry);
        rows.add(row);
        addView(row, fullWidth());
        applyCollapse();
    }

    public void completeLast(String detail) {
        if (rows.isEmpty() || detail == null || detail.isBlank()) return;
        ToolRow row = rows.get(rows.size() - 1);
        row.setResult(row.entry.withResult(detail, ""));
        applyCollapse();
    }

    boolean update(ConsoleEntry before, ConsoleEntry after) {
        for (ToolRow row : rows) {
            if (row.entry == before) {
                row.setResult(after);
                applyCollapse();
                if (style.animationsEnabled() && row.isShown()) {
                    row.animate().cancel();
                    row.setTranslationY(style.dpf(4));
                    row.setAlpha(0.5f);
                    row.animate().alpha(1f).translationY(0f).setDuration(180).start();
                }
                return true;
            }
        }
        return false;
    }

    void removeFirstRow() {
        if (rows.isEmpty()) return;
        removeView(rows.remove(0));
        applyCollapse();
    }

    public int size() {
        return rows.size();
    }

    private static LayoutParams fullWidth() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
    }

    private final class ToolRow extends LinearLayout {
        private final LinearLayout summary;
        private final TextView state;
        private final View arrow;
        private final TextView details;
        private final String description;

        private ConsoleEntry entry;
        private boolean retried;

        void markRetried(boolean value) {
            if (retried == value) return;
            retried = value;
            state.setText(value ? language.pick("Повтор удался", "Retry passed") : entry.detail);
            state.setTextColor(value ? style.palette.ok : style.palette.errorText);
            updateDescription();
        }

        ToolRow(Context context, ConsoleEntry entry) {
            super(context);
            String verb = entry.verb;
            String argument = entry.text;
            setOrientation(VERTICAL);
            Palette p = style.palette;
            String name = operation(verb, argument, language);
            String value = target(argument);
            String address = pageAddress(value);
            if (!address.isEmpty()) value = address;
            description = name + (value.isBlank() ? "" : ", " + value);

            summary = new LinearLayout(context) {
                @Override public CharSequence getAccessibilityClassName() {
                    return android.widget.Button.class.getName();
                }
            };
            summary.setOrientation(HORIZONTAL);
            summary.setGravity(Gravity.CENTER_VERTICAL);
            summary.setBaselineAligned(false);
            summary.setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8));
            summary.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
            summary.setBackground(style.pressable(0, p.cardFillHover, 0, 14));
            LinearLayout labels = new LinearLayout(context);
            labels.setOrientation(VERTICAL);
            labels.addView(style.rowTitle(name), fullWidth());
            if (!value.isBlank()) {
                TextView subject = style.monoTrace(value, p.textSecondary);
                subject.setMaxLines(1);
                subject.setEllipsize(TextUtils.TruncateAt.END);
                LayoutParams lp = fullWidth();
                lp.topMargin = style.dp(4);
                labels.addView(subject, lp);
            }
            summary.addView(labels, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            state = style.monoLabel("", p.accent);
            state.setMaxWidth(style.dp(104));
            state.setGravity(Gravity.END);
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(style.dp(8));
            summary.addView(state, lp);
            arrow = new View(context) {
                private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);

                @Override protected void onDraw(Canvas canvas) {
                    pen.setStrokeWidth(style.dpf(1.75f));
                    pen.setStrokeCap(Paint.Cap.ROUND);
                    pen.setColor(p.textSecondary);
                    float x = getWidth() / 2f, y = getHeight() / 2f, d = style.dpf(4);
                    canvas.drawLine(x - d, y - d / 2, x, y + d / 2, pen);
                    canvas.drawLine(x, y + d / 2, x + d, y - d / 2, pen);
                }
            };
            arrow.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            summary.addView(arrow, new LayoutParams(style.dp(24), style.dp(24)));
            addView(summary, fullWidth());

            String raw = argument == null || argument.isBlank() ? "" : "\n" + argument;
            details = style.monoTrace(verb + raw, p.textSecondary);
            details.setTypeface(style.monoTypeface());
            details.setTextIsSelectable(true);
            details.setBackground(style.round(p.background, 14));
            details.setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12));
            details.setVisibility(GONE);
            addView(details, fullWidth());
            style.clickable(summary, () -> {
                style.hapticTick(summary);
                boolean open = details.getVisibility() != VISIBLE;
                details.setVisibility(open ? VISIBLE : GONE);
                arrow.setRotation(open ? 180 : 0);
                updateDescription();
            });
            setResult(entry);
        }

        void setResult(ConsoleEntry entry) {
            this.entry = entry;
            String value = entry.detail.trim();
            String lower = value.toLowerCase(Locale.ROOT);
            int color = style.palette.textSecondary;
            if (value.isEmpty()) {
                value = language.pick("В работе", "Running");
                color = style.palette.accent;
            } else if (lower.equals("готово") || lower.equals("done") || lower.equals("ok")) {
                value = language.pick("Готово", "Done");
                color = style.palette.ok;
            } else if (lower.equals("ошибка") || lower.equals("error")) {
                value = language.pick("Ошибка", "Error");
                color = style.palette.errorText;
            } else if (lower.contains("passed") || lower.contains("прошли")) {
                color = style.palette.ok;
            } else if (lower.matches(".*(error|fail|denied|blocked|ошиб|сбой|отказ|упали|timed out|истекло).*")) {
                color = style.palette.errorText;
            }
            if (entry.outcome == ConsoleEntry.Outcome.FAILED) color = style.palette.errorText;
            else if (entry.outcome == ConsoleEntry.Outcome.DONE) color = style.palette.ok;
            else if (entry.outcome != ConsoleEntry.Outcome.UNKNOWN) color = style.palette.warn;
            if (!entry.toolError.isBlank()) {
                TextView error = style.bodySecondary(entry.toolError);
                error.setTextColor(style.palette.errorText);
                error.setPadding(style.dp(12), 0, style.dp(12), style.dp(10));
                addView(error, 1, fullWidth());
            }
            state.setText(value);
            state.setTextColor(color);
            updateDescription();
        }

        private void updateDescription() {
            summary.setContentDescription(description + ", " + state.getText() + ". "
                    + (details.getVisibility() == VISIBLE
                    ? language.pick("Скрыть подробности", "Hide details")
                    : language.pick("Показать подробности", "Show details")));
        }
    }

    /** Keep actionable and uncertain rows in sight even when callbacks finish out of order. */
    private void applyCollapse() {
        int done = 0, failed = 0, pending = 0;
        // A later success must involve the same operation, verb and full target. The
        // original error stays visible and its details remain accessible after a retry.
        java.util.Set<List<String>> succeeded = new java.util.HashSet<>();
        for (int i = rows.size() - 1; i >= 0; i--) {
            ToolRow row = rows.get(i);
            ConsoleEntry item = row.entry;
            if (!item.traceOperationId.isBlank() && !item.text.isBlank() && !item.text.endsWith("…")
                    && (FileResults.isFileAction(item.verb) || item.verb.equals("read")
                    || item.verb.equals("run_tests"))) {
                List<String> target = List.of(item.traceOperationId, item.verb, item.text);
                if (item.outcome == ConsoleEntry.Outcome.FAILED) row.markRetried(succeeded.contains(target));
                if (item.outcome == ConsoleEntry.Outcome.DONE && item.canCollapse()) succeeded.add(target);
            }
            boolean success = item.canCollapse();
            if (success) done++;
            else if (item.detail.isEmpty()) pending++;
            else if (!row.retried && (item.outcome == ConsoleEntry.Outcome.FAILED
                    || !item.toolError.isEmpty())) failed++;
            row.setVisibility(expanded || !success || rows.size() < COLLAPSE_FROM ? VISIBLE : GONE);
        }
        if (rows.size() < COLLAPSE_FROM || done == 0) {
            expander.setVisibility(GONE);
            return;
        }
        String label = language.pick("Готово ", "Done ") + done + "/" + rows.size();
        if (failed > 0) label += language.pick(" · ошибок ", " · errors ") + failed;
        if (pending > 0) label += language.pick(" · в работе ", " · running ") + pending;
        expander.setText(label + (expanded ? "  ▴" : "  ▾"));
        expander.setContentDescription(label + (expanded
                ? language.pick(". Свернуть действия", ". Collapse actions")
                : language.pick(". Все действия", ". All actions")));
        expander.setVisibility(VISIBLE);
    }
}
