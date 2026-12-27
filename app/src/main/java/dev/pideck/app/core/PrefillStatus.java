package dev.pideck.app.core;

import org.json.JSONObject;

/** Only the validated, bounded counters appear in the UI. Never display SSE text. */
public final class PrefillStatus {
    private PrefillStatus() {}

    public static String label(JSONObject payload, int context, UiLanguage language) {
        JSONObject progress = payload.optJSONObject("prefill");
        if (progress == null || !TarkhFiles.supportsContext(context)) return null;
        Object p = progress.opt("processed"), t = progress.opt("total");
        if (!(p instanceof Integer || p instanceof Long) || !(t instanceof Integer || t instanceof Long)) {
            return null;
        }
        long done = ((Number) p).longValue(), total = ((Number) t).longValue();
        if (done <= 0 || done > total || total > context) return null;
        return language.pick("Читаю ", "Reading ") + done + "/" + total + " · " + done * 100 / total + "%";
    }
}
