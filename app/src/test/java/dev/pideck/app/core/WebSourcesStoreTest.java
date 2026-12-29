package dev.pideck.app.core;

import static org.junit.Assert.*;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import dev.pideck.app.ui.ConsoleEntry;
import dev.pideck.app.ui.WebSources;

public final class WebSourcesStoreTest {
    @Test public void restoresBoundedWebEvidenceAndIgnoresMalformedLegacyReceipts() throws Exception {
        JSONObject page = new JSONObject().put("url", "https://site.example/help")
                .put("title", "Guide").put("read", true).put("excerpt", "Introduction");
        WebSources card = WebSources.parse(new JSONObject().put("sources", new JSONArray().put(page))
                .put("resultCount", 1).put("attemptedCount", 1).put("expectedCount", 2)
                .put("readCount", 1).put("partial", true));
        assertNotNull(card);
        ConsoleEntry call = ConsoleEntry.startTrace("op", "id", "web_research", "help")
                .withResult("1/2", "", ConsoleEntry.Outcome.DONE, card);
        String saved = TranscriptStore.encode(List.of(call));
        ConsoleEntry restored = TranscriptStore.decode(saved).get(0);
        assertNotNull(restored.webSources);
        assertTrue(restored.webSources.partial());
        assertEquals("Introduction", restored.webSources.toJson()
                .getJSONArray("sources").getJSONObject(0).getString("excerpt"));
        JSONArray malformed = new JSONArray(saved);
        malformed.getJSONObject(0).put("webSources", new JSONObject());
        assertNull(TranscriptStore.decode(malformed.toString()).get(0).webSources);
    }
}
