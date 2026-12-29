package dev.pideck.app.ui;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.pideck.app.core.UiLanguage;

/** An immutable, bounded receipt for one managed web_research call. Never parse the result preview. */
public final class WebSources {
    private static final Pattern LINK = Pattern.compile("(?i)(?<![\\w/])https?://[^\\s<>\"«»“”\\x60]+");
    private static final Pattern PRIVATE_QUERY = Pattern.compile(
            "(?i)(^|&)(?:[^&=]*(?:token|signature|secret|password|api[_-]?key)[^&=]*|sig)(?:=|&|$)");
    private static final Pattern CONTROLS = Pattern.compile("[\\p{C}\\s]+");

    public record Source(URI url, String title, boolean read, String excerpt) { }

    final List<Source> sources;
    final int resultCount;
    final int attemptedCount;
    final int expectedCount;
    final int readCount;
    final boolean cached;
    private final boolean partial;

    private WebSources(List<Source> sources, int resultCount, int attemptedCount, int expectedCount,
                       int readCount, boolean partial, boolean cached) {
        this.sources = List.copyOf(sources);
        this.resultCount = resultCount;
        this.attemptedCount = attemptedCount;
        this.expectedCount = expectedCount;
        this.readCount = readCount;
        this.partial = partial || readCount < expectedCount;
        this.cached = cached;
    }

    public boolean partial() {
        return partial;
    }

    public String summary(UiLanguage language) {
        return (partial ? language.pick("Часть ", "Part ") : language.pick("Чтение ", "Read "))
                + readCount + "/" + expectedCount;
    }

    private static int count(JSONObject data, String field) {
        return data.opt(field) instanceof Integer n ? n : -1;
    }

    /** No browser navigation from answer text. Only literal http(s) destinations from tool data. */
    private static URI address(String text) {
        if (text == null || text.length() > 2_000 || CONTROLS.matcher(text).find()) return null;
        try {
            URI uri = URI.create(text);
            String host = uri.getHost();
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || host == null || uri.getRawUserInfo() != null || uri.getPort() == 0
                    || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) return null;
            host = host.toLowerCase(Locale.ROOT);
            // Allow public DNS names only, never local hosts or an IP literal. No DNS lookup on UI.
            if (!host.matches("[a-z0-9.-]+\\.[a-z][a-z0-9-]*")
                    || host.matches(".*\\.(?:localhost|local|internal|lan|home|arpa|corp|localdomain|onion)")) {
                return null;
            }
            String query = uri.getQuery();
            if (query != null && PRIVATE_QUERY.matcher(query).find()) return null;
            String path = uri.getRawPath();
            return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + host
                    + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
                    + (path.isEmpty() ? "/" : path)
                    + (query == null ? "" : "?" + uri.getRawQuery()));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String plain(Object value, int limit) {
        if (!(value instanceof String text)) return "";
        int end = text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length())));
        return CONTROLS.matcher(text.substring(0, end)).replaceAll(" ").trim();
    }

    /** Tolerate legacy transcripts. An inconsistent receipt never turns into a success badge. */
    public static WebSources parse(JSONObject data) {
        if (data == null) return null;
        JSONArray items = data.optJSONArray("sources");
        int total = count(data, "resultCount");
        int attempts = count(data, "attemptedCount");
        int expected = data.has("expectedCount") ? count(data, "expectedCount") : attempts;
        if (items == null || attempts < 1 || attempts > expected || expected > 2
                || attempts > items.length() || items.length() > total || total > 5
                || !(data.opt("partial") instanceof Boolean partial)) return null;
        List<Source> sources = new ArrayList<>();
        Set<URI> seen = new HashSet<>();
        int readCount = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !(item.opt("url") instanceof String raw)
                    || !(item.opt("read") instanceof Boolean read) || (read && i >= attempts)) return null;
            URI url = address(raw);
            if (url == null || !seen.add(url)) return null;
            if (read) readCount++;
            sources.add(new Source(url, plain(item.opt("title"), 160), read,
                    read ? plain(item.opt("excerpt"), 320) : ""));
        }
        if (readCount != count(data, "readCount")) return null;
        return new WebSources(sources, total, attempts, expected, readCount, partial,
                Boolean.TRUE.equals(data.opt("cached")));
    }

    public JSONObject toJson() throws JSONException {
        JSONArray pages = new JSONArray();
        for (Source source : sources) {
            pages.put(new JSONObject().put("url", source.url.toString()).put("title", source.title)
                    .put("read", source.read).put("excerpt", source.excerpt));
        }
        return new JSONObject().put("sources", pages).put("readCount", readCount)
                .put("resultCount", resultCount).put("attemptedCount", attemptedCount)
                .put("expectedCount", expectedCount).put("partial", partial).put("cached", cached);
    }

    /** A URL present in the answer is a citation, not proof that the model relied on that source. */
    static Set<URI> answerLinks(String answer) {
        Set<URI> links = new HashSet<>();
        Matcher matches = LINK.matcher(answer);
        while (matches.find() && links.size() < 100) {
            String token = matches.group();
            if (token.length() > 2_010) continue;
            // Remove a Markdown link's delimiter, preserving parentheses inside the URL.
            int end = token.length();
            while (end > 0 && ".,!;:…".indexOf(token.charAt(end - 1)) >= 0) end--;
            if (end > 0 && token.charAt(end - 1) == ')'
                    && token.chars().filter(c -> c == ')').count()
                    > token.chars().filter(c -> c == '(').count()) end--;
            URI url = address(token.substring(0, end));
            if (url != null) links.add(url);
        }
        return links;
    }
}
