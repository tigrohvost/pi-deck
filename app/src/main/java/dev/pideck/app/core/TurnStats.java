package dev.pideck.app.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded, content-free measurements attached to one answer. The time axis is relative to
 * submission. Sampled throughput and the terminal provider result are deliberately separate.
 */
public record TurnStats(String model, long elapsedMs, long firstFragmentMs, long firstVisibleMs,
                        int toolCalls, long toolMs, GenerationSpeed result, List<Point> points,
                        Point lastPrefill, Point lastDecode) {
    public static final long WINDOW_MS = 120_000L;
    public static final int MAX_POINTS = 61;
    private static final int MAX_LENGTH = 4096;

    public enum Kind { GAP, PREFILL, DECODE, ESTIMATE, TOOL }
    public record Point(long offsetMs, Kind kind, double rate) {
        public static Point at(long offset, RuntimeTelemetry.Sample sample) {
            double rate = sample.speed();
            if (!Double.isFinite(rate) || rate < 0.01 || rate > 100_000) {
                return new Point(offset, Kind.GAP, 0);
            }
            return new Point(offset, sample.prompt() ? Kind.PREFILL
                    : sample.estimated() ? Kind.ESTIMATE : Kind.DECODE, rate);
        }
        private JSONArray encode() {
            return new JSONArray().put(offsetMs).put(kind.name()).put(Math.round(rate * 100d));
        }
        private static Point parse(JSONArray row, long minimum, long elapsed) throws JSONException {
            long time = row.getLong(0);
            Kind kind = Kind.valueOf(row.getString(1));
            long rate = row.getLong(2);
            if (time < minimum || time > elapsed || rate < 0 || rate > 10_000_000
                    || ((kind == Kind.GAP || kind == Kind.TOOL) != (rate == 0))) {
                throw new JSONException("Invalid telemetry point");
            }
            return new Point(time, kind, rate / 100d);
        }
        public boolean matches(boolean prompt) {
            return prompt ? kind == Kind.PREFILL : kind == Kind.DECODE || kind == Kind.ESTIMATE;
        }
    }

    /** Main-thread collector. No prompts, arguments, raw log strings or tool outputs are retained. */
    static final class Recorder {
        final String operation;
        private final String model;
        private final TurnClock clock;
        private final long start;
        private final ArrayDeque<Point> points = new ArrayDeque<>();
        private final Set<String> running = new HashSet<>();
        private int anonymous, calls;
        private long toolStart, toolDuration;
        // Keep the last rate even if a long answer pushes its prefill outside the chart.
        private Point prefill, decode;

        Recorder(String operation, String model, TurnClock clock) {
            this.operation = operation;
            this.model = shortName(model);
            this.clock = clock;
            this.start = clock.startedAtMs();
        }

        private boolean inTool() { return anonymous > 0 || !running.isEmpty(); }

        void tool(String callId, boolean started, long now) {
            if (now < start) return;
            boolean wasRunning = inTool();
            // Older events have no call ID. Count those calls rather than collapsing them all.
            if (callId == null || callId.isBlank()) {
                if (started) anonymous++;
                else if (anonymous > 0) anonymous--;
                else return;
            } else if (started ? !running.add(callId) : !running.remove(callId)) {
                return;
            }
            if (started) calls++;
            if (!wasRunning && inTool()) {
                toolStart = now;
                // Even a tool shorter than the 2-second sample cadence must break the curve.
                add(new Point(now - start, Kind.TOOL, 0));
            } else if (wasRunning && !inTool()) {
                toolDuration += Math.max(0, now - toolStart);
            }
        }

        void sample(RuntimeTelemetry.Sample sample) {
            if (sample.timeMs() < start || inTool()) return;
            Point point = Point.at(sample.timeMs() - start, sample);
            if (point.matches(true)) prefill = point;
            if (point.matches(false)) decode = point;
            add(point);
        }

        private void add(Point point) {
            if (points.size() == MAX_POINTS) points.removeFirst();
            points.addLast(point);
        }

        TurnStats snapshot(long now, GenerationSpeed result) {
            if (!clock.running() || clock.startedAtMs() != start || now < start) return null;
            while (!points.isEmpty() && now - start - points.getFirst().offsetMs > WINDOW_MS) {
                points.removeFirst();
            }
            long tools = toolDuration + (inTool() ? Math.max(0, now - toolStart) : 0);
            return new TurnStats(model, now - start, clock.firstFragmentMs(), clock.firstVisibleMs(),
                    calls, tools, result, List.copyOf(points), prefill, decode);
        }
    }

    private static String shortName(String name) {
        return name == null ? "" : name.substring(0, Math.min(96, name.length())).trim();
    }

    /** At most 61 [time, phase, hundredths-of-a-token/s] tuples and a few scalar readings. */
    String encode() {
        try {
            JSONArray samples = new JSONArray();
            for (Point point : points) {
                samples.put(point.encode());
            }
            JSONObject object = new JSONObject().put("v", 1).put("model", model)
                    .put("elapsed", elapsedMs).put("fragment", firstFragmentMs)
                    .put("visible", firstVisibleMs).put("calls", toolCalls).put("tools", toolMs)
                    .put("points", samples);
            if (lastPrefill != null) object.put("read", lastPrefill.encode());
            if (lastDecode != null) object.put("decode", lastDecode.encode());
            if (result != null) {
                object.put("tokensPerSecond", result.tokensPerSecond)
                        .put("outputTokens", result.outputTokens).put("speedEstimated", result.estimated);
            }
            String encoded = object.toString();
            return encoded.length() <= MAX_LENGTH ? encoded : "";
        } catch (JSONException invalid) {
            return "";
        }
    }

    public static String modelName(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.length() > MAX_LENGTH) return "";
        try {
            return shortName(new JSONObject(encoded).optString("model", ""));
        } catch (JSONException invalid) {
            return "";
        }
    }

    public static TurnStats parse(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.length() > MAX_LENGTH) return null;
        try {
            JSONObject obj = new JSONObject(encoded);
            if (obj.getInt("v") != 1) return null;
            long elapsed = obj.getLong("elapsed"), fragment = obj.getLong("fragment");
            long visible = obj.getLong("visible"), tools = obj.getLong("tools");
            int calls = obj.getInt("calls");
            if (elapsed < 0 || tools < 0 || tools > elapsed || calls < 0
                    || fragment < -1 || fragment > elapsed || visible < -1 || visible > elapsed
                    || (visible >= 0 && (fragment < 0 || visible < fragment))) return null;
            JSONArray samples = obj.getJSONArray("points");
            if (samples.length() > MAX_POINTS) return null;
            List<Point> points = new ArrayList<>(samples.length());
            long previous = Math.max(0, elapsed - WINDOW_MS);
            for (int i = 0; i < samples.length(); i++) {
                Point point = Point.parse(samples.getJSONArray(i), previous, elapsed);
                points.add(point);
                previous = point.offsetMs;
            }
            Point prefill = obj.has("read") ? Point.parse(obj.getJSONArray("read"), 0, elapsed) : null;
            Point decode = obj.has("decode") ? Point.parse(obj.getJSONArray("decode"), 0, elapsed) : null;
            if ((prefill != null && !prefill.matches(true))
                    || (decode != null && !decode.matches(false))) return null;
            return new TurnStats(shortName(obj.getString("model")), elapsed, fragment, visible,
                    calls, tools, GenerationSpeed.fromTerminal(obj), List.copyOf(points), prefill, decode);
        } catch (JSONException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
