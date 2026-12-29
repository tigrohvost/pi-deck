package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import dev.pideck.app.core.RuntimeTelemetry;
import dev.pideck.app.core.TurnStats;
import dev.pideck.app.core.UiLanguage;

/** A scrolling, read-only detail panel, updated by the existing two-second telemetry observer. */
@SuppressLint("ViewConstructor")
final class TelemetryDetails extends LinearLayout {
    private final DeckStyle style;
    private final UiLanguage language;
    private final TextView headline;
    private final TextView summary;
    private final TextView note;
    private final Chart first;
    private final Chart second;

    TelemetryDetails(Context context, DeckStyle style, UiLanguage language, boolean rates) {
        super(context);
        this.style = style;
        this.language = language;
        setOrientation(VERTICAL);
        setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(8));
        headline = style.rowTitle("");
        summary = style.bodySecondary("");
        note = style.caption("");
        first = new Chart(rates ? style.palette.ok : style.palette.accent);
        second = rates ? new Chart(style.palette.accent) : null;
        addView(headline, new LayoutParams(-1, -2));
        addView(summary, below(6));
        addView(first.card, below(12));
        if (second != null) addView(second.card, below(10));
        addView(note, below(10));
    }

    private LayoutParams below(int margin) {
        LayoutParams params = new LayoutParams(-1, -2);
        params.topMargin = style.dp(margin);
        return params;
    }

    private String duration(long ms) {
        if (ms < 0) return "—";
        if (ms < 1_000) return ms + language.pick(" мс", " ms");
        return number(ms / 1000d) + language.pick(" с", " s");
    }

    private String number(double n) {
        return String.format(language.locale, "%.1f", n);
    }

    void turn(TurnStats turn) {
        headline.setText(turn.model());
        summary.setVisibility(VISIBLE);
        String result = turn.result() == null ? "" :
                language.pick("Итог · ", "Result · ") + turn.result().label(language.locale, language) + "\n";
        String tools = turn.toolCalls() == 0 ? "" : "\n"
                + language.pick("Вызовы инструментов · ", "Tool calls · ") + turn.toolCalls()
                + " · " + duration(turn.toolMs());
        summary.setText(result + language.pick("Весь запрос · ", "Whole request · ") + duration(turn.elapsedMs())
                + "\n" + language.pick("До первого фрагмента · ", "First fragment · ")
                + duration(turn.firstFragmentMs())
                + "\n" + language.pick("До видимого текста · ", "First visible text · ")
                + duration(turn.firstVisibleMs()) + tools);
        charts(turn.points(), turn.elapsedMs(), turn.lastPrefill(), turn.lastDecode());
    }

    /** No current or last request, e.g. after a process restart. Do not invent a request start. */
    void deviceSpeed(List<RuntimeTelemetry.Sample> history) {
        headline.setText(language.pick("История скорости", "Speed history"));
        summary.setVisibility(GONE);
        List<TurnStats.Point> points = new ArrayList<>(history.size());
        long start = history.isEmpty() ? 0 : history.get(0).timeMs();
        for (RuntimeTelemetry.Sample sample : history) {
            points.add(TurnStats.Point.at(sample.timeMs() - start, sample));
        }
        charts(points, points.isEmpty() ? 0 : points.get(points.size() - 1).offsetMs(), null, null);
    }

    private void charts(List<TurnStats.Point> points, long end, TurnStats.Point prefill, TurnStats.Point decode) {
        first.rates(points, end, true, prefill);
        second.rates(points, end, false, decode);
        note.setText(language.pick(
                "Шкалы раздельные. ≈ — оценка по потоку. Пробелы — паузы или нет замеров. "
                        + "Время до фрагментов измерено в приложении.",
                "Independent scales. ≈ indicates a stream estimate. Gaps show pauses or missing readings. "
                        + "Fragment times are observed in the app."));
    }

    void sensor(String description, List<RuntimeTelemetry.Sample> history, boolean memory) {
        headline.setText(description);
        summary.setVisibility(GONE);
        first.graph.clear();
        long end = history.isEmpty() ? 0 : history.get(history.size() - 1).timeMs();
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (RuntimeTelemetry.Sample sample : history) {
            if (end - sample.timeMs() > TurnStats.WINDOW_MS) continue;
            double used = sample.totalRam() > 0 && sample.usedRam() >= 0
                    && sample.usedRam() <= sample.totalRam() ? sample.usedRam() / 1_073_741_824d : Double.NaN;
            double value = memory ? used : sample.batteryCelsius();
            first.graph.add(sample.timeMs(), value, memory ? 0 : 20,
                    memory ? sample.totalRam() / 1_073_741_824d : 50);
            if (!Double.isFinite(value)) continue;
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        first.graph.window(end, TurnStats.WINDOW_MS);
        boolean measured = Double.isFinite(min);
        String unit = memory ? language.pick(" ГБ", " GiB") : " °C";
        first.update(language.pick("Последние 2 минуты", "Last 2 minutes"),
                measured ? language.pick("Мин. ", "Min ") + number(min)
                        + language.pick(" · макс. ", " · max ") + number(max) + unit : "", measured);
        note.setText(memory ? language.pick("Показано использование оперативной памяти всеми процессами.",
                "RAM usage includes all processes.") : language.pick(
                "Датчик батареи опрашивается не чаще одного раза в 10 секунд.",
                "The battery sensor is sampled at most once every 10 seconds."));
    }

    private final class Chart {
        final LinearLayout card = new LinearLayout(getContext());
        final TelemetryView.Sparkline graph;
        final TextView title;
        final TextView legend;

        Chart(int color) {
            int pad = style.dp(12);
            card.setPadding(pad, pad, pad, pad);
            card.setOrientation(VERTICAL);
            card.setBackground(style.round(style.palette.background, 14));
            title = style.monoButton("", color);
            legend = style.monoMeta("", style.palette.textSecondary);
            graph = new TelemetryView.Sparkline(getContext(), style, style.palette, color);
            graph.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(title, new LayoutParams(-1, -2));
            LayoutParams chart = below(8);
            chart.height = style.dp(56);
            card.addView(graph, chart);
            card.addView(legend, below(6));
        }

        void rates(List<TurnStats.Point> points, long end, boolean prompt, TurnStats.Point last) {
            graph.clear();
            long span = Math.min(TurnStats.WINDOW_MS, end);
            double peak = 0;
            boolean estimatedPeak = false;
            for (TurnStats.Point point : points) {
                if (point.offsetMs() < end - span) continue;
                boolean match = point.matches(prompt);
                graph.add(point.offsetMs(), match ? point.rate() : Double.NaN, 0, 0.01);
                if (!match) continue;
                last = point;
                if (point.rate() > peak) {
                    peak = point.rate();
                    estimatedPeak = point.kind() == TurnStats.Kind.ESTIMATE;
                }
            }
            graph.window(end, span);
            String label = prompt ? language.pick("Чтение", "Prefill") : language.pick("Генерация", "Decode");
            String unit = language.pick(" ток/с", " tok/s");
            if (last != null) {
                label += " · " + (last.kind() == TurnStats.Kind.ESTIMATE ? "≈" : "")
                        + number(last.rate()) + unit + " · " + duration(last.offsetMs());
            }
            String range = duration(end - span) + " – " + duration(end)
                    + language.pick(" · пик ", " · peak ") + (estimatedPeak ? "≈" : "") + number(peak) + unit;
            update(label, range, peak > 0);
            if (peak == 0 && last != null) {
                legend.setText(language.pick("Замер за пределами графика", "Sample outside chart window"));
            }
        }

        void update(String header, String caption, boolean measured) {
            title.setText(header);
            graph.setVisibility(measured ? View.VISIBLE : View.GONE);
            legend.setText(measured ? caption : language.pick("Нет замеров", "No samples"));
        }
    }
}
