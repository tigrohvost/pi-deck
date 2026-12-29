package dev.pideck.app.ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Locale;
import java.util.function.Function;

import dev.pideck.app.core.SessionId;
import dev.pideck.app.core.UiLanguage;

/**
 * Builds the SESSIONS screen from the runtime's listing. It holds no Android state, so grouping,
 * naming, plurals and which actions a row offers are decided here and tested on the JVM; the
 * Activity only supplies the listing and what each action does.
 */
public final class SessionsScreen {
    static final long DAY_MS = 86_400_000L;
    static final long STALE_MS = 7L * DAY_MS;

    /** What a row or the screen can ask the Activity to do. */
    public interface Actions {
        void resume(String id);

        void rename(String id, String currentTitle);

        void archive(String id);

        void archiveAll();

        void clearAll();

        void newSession();
    }

    /** Everything the screen shows, gathered by the Activity. */
    public static final class Input {
        public JSONArray sessions = new JSONArray();
        public String activeSession = "";
        public long nowMs;
        public boolean canStartNew;
        public boolean canClear;
        public Runnable onLoadMore;
        public String fault = "";
        public boolean requested;
        public int count;
        public long bytes;
        public boolean bytesPartial;
        public Function<String, String> aliases = id -> "";
        public UiLanguage language = UiLanguage.RUSSIAN;
    }

    private SessionsScreen() {
    }

    /** A refresh replaces the list. A later page can overlap if another session was added. */
    public static JSONArray mergePage(JSONArray previous, JSONObject page) {
        JSONArray result = new JSONArray();
        HashSet<String> seen = new HashSet<>();
        JSONArray rows = page.optJSONArray("sessions");
        if (page.optInt("offset", 0) > 0) appendRows(result, seen, previous);
        if (rows != null) appendRows(result, seen, rows);
        return result;
    }

    private static void appendRows(JSONArray result, HashSet<String> seen, JSONArray rows) {
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("id", "");
            if (id.isEmpty() || seen.add(id)) result.put(row);
        }
    }

    public static long totalBytes(JSONArray sessions) {
        long total = 0;
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject row = sessions.optJSONObject(i);
            if (row != null) total += row.optLong("bytes", 0L);
        }
        return total;
    }

    private static String lastQuestion(JSONObject row) {
        if (row.has("lastQuestion")) return row.optString("lastQuestion", "");
        JSONArray recent = row.optJSONArray("recent");
        if (recent != null) {
            for (int i = recent.length() - 1; i >= 0; i--) {
                JSONObject item = recent.optJSONObject(i);
                if (item != null && "user".equals(item.optString("role"))) {
                    return item.optString("text", "");
                }
            }
        }
        return row.optString("title", "");
    }

    static String checkLabel(String status, UiLanguage language) {
        return switch (status) {
            case "passed" -> language.pick("Тесты прошли", "Tests passed");
            case "failed" -> language.pick("Тесты не прошли", "Tests failed");
            case "no_tests" -> language.pick("Тесты не найдены", "No tests found");
            case "unsupported" -> language.pick("Проверка не поддерживается", "Check unsupported");
            case "timed_out" -> language.pick("Время проверки истекло", "Check timed out");
            case "cancelled" -> language.pick("Проверка отменена", "Check cancelled");
            case "output_limit" -> language.pick("Превышен лимит вывода", "Output limit reached");
            case "infra_error" -> language.pick("Ошибка проверки", "Check error");
            default -> "";
        };
    }

    public static SessionsRootView.State build(Input in, Actions actions) {
        UiLanguage language = in.language;
        SessionsRootView.State state = new SessionsRootView.State();
        state.onLoadMore = in.onLoadMore;
        int loaded = in.sessions.length();
        state.searchScope = language.pick("Только названия · загружено " + loaded + " из " + in.count,
                "Titles only · " + loaded + " of " + in.count + " loaded");
        state.onNewSession = in.canStartNew ? actions::newSession : null;
        state.onClear = in.canClear ? actions::clearAll : null;

        SessionsRootView.Group today = new SessionsRootView.Group(language.pick("Сегодня", "Today"));
        SessionsRootView.Group earlier = new SessionsRootView.Group(language.pick("Раньше", "Earlier"));
        ZoneId zone = ZoneId.systemDefault();
        long midnight = Instant.ofEpochMilli(in.nowMs).atZone(zone).toLocalDate()
                .atStartOfDay(zone).toInstant().toEpochMilli();
        for (int index = 0; index < in.sessions.length(); index++) {
            JSONObject value = in.sessions.optJSONObject(index);
            if (value == null) continue;
            String id = value.optString("id", "");
            long updated = value.optLong("updatedAtEpochMs", 0L);
            long age = in.nowMs - updated;
            boolean current = !id.isEmpty() && id.equals(in.activeSession);
            String alias = id.isEmpty() ? "" : in.aliases.apply(id);
            String title = alias != null && !alias.isBlank() ? alias : value.optString("title", "");
            if (title.isBlank()) title = language.pick("Сессия ", "Session ") + shortId(id, language);
            String rowTitle = title;
            String question = lastQuestion(value).strip();
            if (question.equals(title)) question = "";
            String check = value.optString("lastCheck", "");
            String meta = (value.optBoolean("messagesTruncated", false) ? "≥" : "")
                    + messagesLabel(value.optInt("messages", 0), language)
                    + " · " + humanBytes(value.optLong("bytes", 0L))
                    + (updated <= 0 ? "" : " · " + (updated >= midnight ? ""
                    : calendarDate(updated, language) + " ") + clockTime(updated, language));
            boolean resumable = !current && isResumable(id);
            SessionsRootView.SessionRow row = new SessionsRootView.SessionRow(
                    id,
                    title,
                    question,
                    check,
                    meta,
                    current,
                    age > STALE_MS,
                    resumable ? () -> actions.resume(id) : null,
                    id.isBlank() ? null : () -> actions.rename(id, rowTitle),
                    resumable ? () -> actions.archive(id) : null
            );
            (updated >= midnight ? today : earlier).rows.add(row);
        }
        if (!today.rows.isEmpty()) state.groups.add(today);
        if (!earlier.rows.isEmpty()) state.groups.add(earlier);

        if (!in.fault.isBlank()) {
            state.emptyNote = in.fault.contains("UNKNOWN_COMMAND")
                    && in.fault.contains("list-sessions")
                    ? language.pick(
                            "Установленный Pi runtime нужно обновить. Откройте Ядро → "
                                    + "Обновить Pi, затем вернитесь в Сессии.",
                            "The installed Pi runtime needs an update. Open Core → "
                                    + "Update Pi, then return to Sessions."
                    )
                    : language.pick(
                            "Список сессий прочитать не удалось: ",
                            "Could not read the session list: "
                    ) + in.fault;
        } else if (state.groups.isEmpty()) {
            state.emptyNote = in.requested
                    ? language.pick(
                            "Здесь появятся ваши диалоги после первого сообщения.",
                            "Your conversations will appear here after your first message."
                    )
                    : language.pick(
                            "Загружаем сессии из Termux…",
                            "Sessions are being loaded from Termux…"
                    );
        }

        state.footer = in.count + " " + sessionsLabel(in.count, language)
                + " · " + (in.bytesPartial ? "≥" : "") + humanBytes(in.bytes);
        if (in.count > 0) {
            state.archiveLabel = language.pick("Архивировать все", "Archive all");
            state.onArchive = actions::archiveAll;
        }
        return state;
    }

    /** The bridge keys a session by a UUID; only such names can be resumed. */
    public static boolean isResumable(String id) {
        if (id == null || id.isBlank()) return false;
        try {
            SessionId.parse(id);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static String shortId(String id, UiLanguage language) {
        if (id == null || id.isEmpty()) return language.pick("без имени", "unnamed");
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    public static String messagesLabel(int count, UiLanguage language) {
        if (language == UiLanguage.ENGLISH) return count + (count == 1 ? " message" : " messages");
        return count + " " + plural(count, "сообщение", "сообщения", "сообщений");
    }

    public static String sessionsLabel(int count, UiLanguage language) {
        if (language == UiLanguage.ENGLISH) return count == 1 ? "session" : "sessions";
        return plural(count, "сессия", "сессии", "сессий");
    }

    static String plural(int count, String one, String few, String many) {
        int mod100 = count % 100;
        if (mod100 >= 11 && mod100 <= 14) return many;
        return switch (count % 10) {
            case 1 -> one;
            case 2, 3, 4 -> few;
            default -> many;
        };
    }

    public static String humanBytes(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1_048_576) return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        double gib = bytes / 1_073_741_824.0;
        if (gib >= 1.0) return String.format(Locale.US, "%.1f GB", gib);
        return String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0);
    }

    static String clockTime(long epochMs, UiLanguage language) {
        return new SimpleDateFormat("HH:mm", language.locale).format(new Date(epochMs));
    }

    static String calendarDate(long epochMs, UiLanguage language) {
        return new SimpleDateFormat("d MMM", language.locale).format(new Date(epochMs));
    }
}
