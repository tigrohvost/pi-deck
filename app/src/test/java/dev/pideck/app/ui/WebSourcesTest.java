package dev.pideck.app.ui;

import static org.junit.Assert.*;

import java.net.URI;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import dev.pideck.app.core.UiLanguage;

public final class WebSourcesTest {
    private static JSONObject data() throws Exception {
        return new JSONObject().put("resultCount", 3).put("attemptedCount", 2)
                .put("expectedCount", 2).put("partial", true).put("readCount", 1)
                .put("sources", new JSONArray()
                        .put(new JSONObject().put("read", false).put("url", "https://a.example/")
                                .put("excerpt", "snippet"))
                        .put(new JSONObject().put("read", true).put("url", "https://b.example/guide")
                                .put("title", "Feature\n\u202etitle").put("excerpt", "🌎".repeat(400)))
                        .put(new JSONObject().put("read", false).put("url", "https://c.example/")));
    }

    @Test public void distinguishesPartialReadsFromUntouchedSearchHits() throws Exception {
        WebSources parsed = WebSources.parse(data());
        assertNotNull(parsed);
        assertTrue(parsed.partial());
        assertEquals("Часть 1/2", parsed.summary(UiLanguage.RUSSIAN));
        assertEquals("Part 1/2", parsed.summary(UiLanguage.ENGLISH));
        assertEquals(2, parsed.attemptedCount);
        assertEquals(3, parsed.resultCount);
        assertEquals("", parsed.sources.get(0).excerpt());
        assertEquals("Feature title", parsed.sources.get(1).title());
        assertEquals("🌎".repeat(320), parsed.sources.get(1).excerpt());
        assertEquals(parsed.sources, WebSources.parse(parsed.toJson()).sources);
        assertTrue(WebSources.parse(data().put("partial", false)).partial());
        assertFalse(ConsoleEntry.startTrace("op", "call", "web_research", "demo")
                .withResult("done", "", ConsoleEntry.Outcome.DONE, parsed).canCollapse());
    }

    @Test public void noInvalidOrSensitiveDestinationsOrFabricatedReads() throws Exception {
        for (String bad : List.of("javascript:bad", "file:///etc/hosts", "https://a.local/", "https://localhost/",
                "https://127.0.0.1/", "https://0x7f000001/", "https://[::1]/", "http://user:test@host.example",
                "https://site.example/?access_token=s", "https://site.example/?%74oken=x",
                "https://site.example:77777/", "https://evil.example\\@safe.example", "https://b.example/guide")) {
            JSONObject blob = data();
            blob.getJSONArray("sources").getJSONObject(0).put("url", bad);
            assertNull(bad, WebSources.parse(blob));
        }
        assertNull(WebSources.parse(null));
        assertNull(WebSources.parse(data().put("readCount", 2)));
        assertNull(WebSources.parse(data().put("resultCount", "3")));
        assertNull(WebSources.parse(data().put("resultCount", 6)));
        assertNull(WebSources.parse(data().put("attemptedCount", 1)));
        JSONObject blob = data();
        blob.getJSONArray("sources").getJSONObject(2).put("read", true);
        assertNull(WebSources.parse(blob.put("readCount", 2)));
    }

    @Test public void exactLinksOnlyAndNoHostOrPrefixMatches() {
        Set<URI> links = WebSources.answerLinks("См. [источник](https://B.EXAMPLE/guide#section), "
                + "https://other.example и [ещё](https://a.example/a_(b)?doc=2). fake https://b.example.evil/x");
        assertTrue(links.contains(URI.create("https://b.example/guide")));
        assertTrue(links.contains(URI.create("https://other.example/")));
        assertTrue(links.contains(URI.create("https://a.example/a_(b)?doc=2")));
        assertFalse(links.contains(URI.create("https://a.example/a_(b)")));
        assertFalse(links.contains(URI.create("https://b.example/")));
        assertFalse(links.contains(URI.create("https://b.example/x")));
        assertFalse(links.contains(URI.create("https://b.example/gui")));
        assertTrue(WebSources.answerLinks("[1] site.example").isEmpty());
    }

    @Test public void noSourceLeakAcrossTurnsAndMatchingStreamingPlaceholder() throws Exception {
        WebSources parsed = WebSources.parse(data());
        ConsoleEntry step = ConsoleEntry.startTrace("op", "c", "web_research", "q")
                .withResult("done", "", ConsoleEntry.Outcome.DONE, parsed);
        ConsoleEntry next = new ConsoleEntry(ConsoleEntry.Channel.USER, "new task");
        ConsoleEntry answer = new ConsoleEntry(ConsoleEntry.Channel.AGENT, "hello", 100);
        ConsoleEntry temporary = new ConsoleEntry(ConsoleEntry.Channel.AGENT, "…", 100);
        ConsoleEntry older = new ConsoleEntry(ConsoleEntry.Channel.AGENT, "finished", 99);
        assertEquals(List.of(parsed), WebSourcesView.forAnswer(List.of(step), answer));
        assertEquals(List.of(parsed), WebSourcesView.forAnswer(List.of(step, temporary), answer));
        assertEquals(List.of(parsed), WebSourcesView.forAnswer(List.of(step, answer, next), answer));
        assertTrue(WebSourcesView.forAnswer(List.of(step, next, temporary), answer).isEmpty());
        assertTrue(WebSourcesView.forAnswer(List.of(step, older), answer).isEmpty());
        ConsoleEntry other = ConsoleEntry.startTrace("other", "t", "read", "README");
        assertTrue(WebSourcesView.forAnswer(List.of(step, other), answer).isEmpty());
    }
}
