package dev.pideck.app.ui;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * One item in the console stream.
 *
 * <p>Tool calls carry their three columns separately — verb, argument, result — because the trace
 * feed lays them out as columns rather than as a sentence, and because a stored transcript has to
 * come back as a feed rather than as flattened text.
 */
public final class ConsoleEntry {
    public enum Channel {
        USER,
        AGENT,
        INCOMPLETE,
        SYSTEM,
        TOOL,
        ERROR
    }

    /** Explicit outcomes for new calls. Unknown legacy values never prove a file write. */
    public enum Outcome {
        UNKNOWN, DONE, FAILED, PARTIAL, UNVERIFIED, CANCELLED;
        public static Outcome parse(String name) {
            try { return valueOf(name); }
            catch (IllegalArgumentException ignored) { return UNKNOWN; }
        }
    }

    public final Outcome outcome;
    public final WebSources webSources;
    public final String turnStats;
    public final Channel channel;
    /** Message body; for a tool call, the argument column. */
    public final String text;
    public final long time;
    /** Tool calls only: read, grep, bash, write… Empty on every other channel. */
    public final String verb;
    /** Tool calls only: result or duration, drawn on the trailing edge. */
    public final String detail;
    /** Identifies a single tool invocation across out-of-order results and view recreation. */
    public final String traceOperationId;
    public final String toolCallId;
    /** A short explanation shown directly below a failed tool call. */
    public final String toolError;
    /** Completed agent answers only: provider-backed decode throughput. */
    public final double tokensPerSecond;
    /** Completed agent answers only: provider-reported output tokens. */
    public final long outputTokens;

    public ConsoleEntry(Channel channel, String text) {
        this(channel, text, System.currentTimeMillis());
    }

    public ConsoleEntry(Channel channel, String text, long time) {
        this(channel, text, time, "", "");
    }

    public ConsoleEntry(Channel channel, String text, long time, String verb, String detail) {
        this(channel, text, time, verb, detail, Double.NaN, -1L);
    }

    public ConsoleEntry(
            Channel channel,
            String text,
            long time,
            String verb,
            String detail,
            double tokensPerSecond,
            long outputTokens
    ) {
        this(channel, text, time, verb, detail, tokensPerSecond, outputTokens, "", "", "");
    }

    public ConsoleEntry(
            Channel channel,
            String text,
            long time,
            String verb,
            String detail,
            double tokensPerSecond,
            long outputTokens,
            String traceOperationId,
            String toolCallId,
            String toolError
    ) {
        this(channel, text, time, verb, detail, tokensPerSecond, outputTokens, traceOperationId,
                toolCallId, toolError, Outcome.UNKNOWN, null, "");
    }

    public ConsoleEntry(Channel channel, String text, long time, String verb, String detail,
            double tokensPerSecond, long outputTokens, String traceOperationId, String toolCallId,
            String toolError, Outcome outcome, WebSources webSources, String turnStats) {
        this.channel = channel;
        this.text = text == null ? "" : text;
        this.time = time;
        this.verb = verb == null ? "" : verb;
        this.detail = detail == null ? "" : detail;
        this.traceOperationId = isTrace() && traceOperationId != null ? traceOperationId : "";
        this.toolCallId = isTrace() && toolCallId != null && !toolCallId.isBlank() ? toolCallId : "";
        this.toolError = isTrace() && toolError != null ? toolError : "";
        this.outcome = isTrace() && outcome != null ? outcome : Outcome.UNKNOWN;
        this.webSources = isTrace() && this.verb.equals("web_research") ? webSources : null;
        this.turnStats = channel == Channel.AGENT && turnStats != null && turnStats.length() <= 4096
                ? turnStats : "";
        boolean validSpeed = channel == Channel.AGENT
                && Double.isFinite(tokensPerSecond)
                && tokensPerSecond >= 0.01d
                && tokensPerSecond <= 100_000.0d
                && outputTokens > 0L
                && outputTokens <= 100_000_000L;
        this.tokensPerSecond = validSpeed ? tokensPerSecond : Double.NaN;
        this.outputTokens = validSpeed ? outputTokens : -1L;
    }

    /** A tool call as the trace feed draws it. */
    public static ConsoleEntry trace(String verb, String argument, String detail) {
        return new ConsoleEntry(
                Channel.TOOL, argument, System.currentTimeMillis(), verb, detail
        );
    }

    public boolean isTrace() {
        return channel == Channel.TOOL && !verb.isEmpty();
    }

    public static ConsoleEntry startTrace(String operationId, String toolCallId, String verb, String argument) {
        return new ConsoleEntry(Channel.TOOL, argument, System.currentTimeMillis(), verb, "",
                Double.NaN, -1L, operationId, toolCallId, "");
    }

    public boolean runningTrace(String operationId) {
        return isTrace() && detail.isBlank() && traceOperationId.equals(operationId);
    }

    /** Older calls without IDs are matched in order within the same operation and verb. */
    public static int pendingTrace(List<ConsoleEntry> entries, String operationId, String toolCallId, String verb) {
        boolean identified = toolCallId != null && !toolCallId.isBlank();
        for (int i = 0; i < entries.size(); i++) {
            ConsoleEntry entry = entries.get(i);
            if (!entry.runningTrace(operationId) || !entry.verb.equals(verb)) continue;
            if (identified ? toolCallId.equals(entry.toolCallId)
                    : entry.toolCallId.isEmpty()) return i;
        }
        return -1;
    }

    public ConsoleEntry withResult(String detail, String error) {
        return withResult(detail, error, Outcome.UNKNOWN, null);
    }

    public ConsoleEntry withResult(String detail, String error, Outcome outcome, WebSources sources) {
        return new ConsoleEntry(channel, text, time, verb, detail, tokensPerSecond, outputTokens,
                traceOperationId, toolCallId, error, outcome, sources, "");
    }

    /** Only positively identified successes are eligible to disappear behind a disclosure. */
    public boolean canCollapse() {
        if (!isTrace() || !toolError.isBlank() || detail.isBlank()
                || (webSources != null && webSources.partial())) return false;
        if (outcome != Outcome.UNKNOWN) return outcome == Outcome.DONE;
        return switch (detail.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "done", "ok", "готово", "tests passed", "тесты прошли" -> true;
            default -> false;
        };
    }

    /** Extract a short explanation without showing a structured result or a truncated JSON blob. */
    public static String toolFailure(String preview, String fallback) {
        String value = preview == null ? "" : preview.trim();
        if (value.startsWith("{")) {
            try {
                JSONObject result = new JSONObject(value);
                value = errorText(result);
                JSONArray content = result.optJSONArray("content");
                if (content != null) {
                    for (int i = 0; value.isBlank() && i < content.length(); i++) {
                        JSONObject part = content.optJSONObject(i);
                        if (part != null && part.opt("text") instanceof String text) value = text.trim();
                    }
                }
                if (value.isBlank()) value = errorText(result.optJSONObject("details"));
            } catch (JSONException ignored) {
                return fallback;
            }
        }
        if (value.isBlank() || value.startsWith("{") || value.startsWith("[") || "null".equals(value)) {
            return fallback;
        }
        value = value.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (value.isEmpty()) return fallback;
        return value.codePointCount(0, value.length()) > 240
                ? value.substring(0, value.offsetByCodePoints(0, 240)) + "…" : value;
    }

    private static String errorText(JSONObject result) {
        if (result == null) return "";
        if (result.opt("message") instanceof String message && !message.isBlank()) return message.trim();
        if (result.opt("error") instanceof String error) return error.trim();
        JSONObject nested = result.optJSONObject("error");
        if (nested != null && nested.opt("message") instanceof String message) return message.trim();
        return "";
    }

    public boolean hasExactSpeed() {
        return Double.isFinite(tokensPerSecond) && outputTokens > 0L;
    }
}
