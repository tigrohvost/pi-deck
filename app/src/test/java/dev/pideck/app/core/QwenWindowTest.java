package dev.pideck.app.core;

import android.content.SharedPreferences;

import org.json.JSONObject;
import org.junit.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.File;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class QwenWindowTest {
    @Test public void profileIsScopedAndImmutable() throws Exception {
        ModelCatalog catalog = ModelCatalog.parse(new String(Files.readAllBytes(Path.of("src/main/assets/models-v2.json")), java.nio.charset.StandardCharsets.UTF_8));
        ModelSpec stock = catalog.byId(TarkhFiles.ID).orElseThrow();
        assertEquals(16384, stock.recommendedContext);
        assertEquals(65536, stock.maximumTestedContext);
        assertEquals(List.of(4096, 8192, 12288, 16384, 32768, 65536), TarkhFiles.CONTEXTS);
        for (int tokens : TarkhFiles.CONTEXTS) {
            ModelCatalog active = catalog.withTarkhContext(tokens);
            ModelSpec model = active.byId(TarkhFiles.ID).orElseThrow();
            assertEquals(tokens, model.recommendedContext);
            assertEquals(stock.sha256, model.sha256);
            for (ModelSpec other : catalog.all()) {
                if (!other.isTarkh()) assertSame(other, active.byId(other.id).orElseThrow());
            }
            JSONObject state = new JSONObject().put("modelId", model.id);
            assertFalse(model.matchesRuntime(state));
            assertTrue(model.matchesRuntime(state.put("tarkhContext", tokens)));
            assertFalse(model.matchesRuntime(state.put("tarkhContext", tokens == 4096 ? 8192 : 4096)));
            assertFalse(model.matchesRuntime(state.put("tarkhContext", tokens).put("modelId","other")));
            List<String> argv = TarkhRuntime.arguments(new File("/tmp/model"), tokens, 5, 8080);
            assertEquals(Integer.toString(tokens), argv.get(argv.indexOf("--ctx-size")+1));
            assertEquals(16384, stock.recommendedContext);
            assertEquals(tokens, active.withTarkhContext(8192).withTarkhContext(tokens)
                    .byId(TarkhFiles.ID).orElseThrow().recommendedContext);
        }
        for (int bad : new int[]{-1,0,2048,8191,8193,16383,16385,24576,32767,32769,65535,65537,131072,Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> catalog.withTarkhContext(bad));
            assertThrows(IllegalArgumentException.class, () -> TarkhRuntime.arguments(new File("/tmp/m"), bad, 5, 8080));
        }
    }

    @Test public void defaultUpgradePreservesOtherWindowChoicesAndPreferences() {
        Map<String, Object> values = new HashMap<>();
        values.put("selected_model", "lfm3-1.7b-qad");
        values.put("access_profile_v1", "read_only");
        assertEquals(16384, preferences(values).tarkhContext());
        for (int legacy : new int[]{4096, 8192, 12288}) {
            values.put("qwen4_context_v1", legacy);
            var original = Map.copyOf(values);
            assertEquals(legacy, preferences(values).tarkhContext());
            assertEquals(original, values);
        }
        for (Object bad : List.of(0, 8193, "4096", 12288L, true)) {
            values.put("qwen4_context_v1", bad);
            assertEquals(16384, preferences(values).tarkhContext());
        }
    }

    @Test public void explicitSelectionSurvivesReopenIncludingEightK() {
        Map<String, Object> values = new HashMap<>();
        values.put("selected_model", TarkhFiles.ID);
        values.put("access_profile_v1", "read_only");
        values.put("qwen4_context_v1", 12288);
        for (int choice : new int[]{16384, 8192, 4096, 12288, 16384, 32768, 65536, 8192}) {
            preferences(values).setTarkhContext(choice);
            assertEquals(choice, preferences(values).tarkhContext());
            assertEquals(Map.of("qwen4_context_v1", choice,
                    "selected_model", TarkhFiles.ID, "access_profile_v1", "read_only"), values);
        }
        assertThrows(IllegalArgumentException.class, () -> preferences(values).setTarkhContext(65537));
        assertEquals(8192, preferences(values).tarkhContext());
        for (Object bad : List.of(0, 8193, "4096", 12288L, true)) {
            values.put("qwen4_context_v1", bad);
            assertEquals(16384, preferences(values).tarkhContext());
        }
    }

    private static DeckPreferences preferences(Map<String, Object> values) {
        ClassLoader loader = QwenWindowTest.class.getClassLoader();
        Map<String, Object> pending = new HashMap<>();
        var editor = Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "putInt" -> { pending.put((String) args[0], args[1]); yield proxy; }
                    case "apply" -> { values.putAll(pending); pending.clear(); yield null; }
                    default -> throw new AssertionError(method.getName());
                });
        var prefs = (SharedPreferences) Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAll" -> Map.copyOf(values);
                    case "edit" -> editor;
                    default -> throw new AssertionError(method.getName());
                });
        return new DeckPreferences(prefs, prefs);
    }

    @Test public void extendedWindowProgressIsBoundedByTheActualWindow() throws Exception {
        JSONObject data = new JSONObject().put("processed", 49152).put("total", 65536);
        JSONObject frame = new JSONObject().put("prefill", data);
        assertEquals("Читаю 49152/65536 · 75%", PrefillStatus.label(frame, 65536, UiLanguage.RUSSIAN));
        assertNull(PrefillStatus.label(frame, 32768, UiLanguage.ENGLISH));
        data.put("total", 65537);
        assertNull(PrefillStatus.label(frame, 65536, UiLanguage.ENGLISH));
    }

    @Test public void progressAcceptsSixteenKOnlyAtTheMatchingWindow() throws Exception {
        JSONObject data = new JSONObject().put("processed", 12288).put("total", 16384);
        JSONObject frame = new JSONObject().put("prefill", data);
        assertEquals("Читаю 12288/16384 · 75%", PrefillStatus.label(frame, 16384, UiLanguage.RUSSIAN));
        assertNull(PrefillStatus.label(frame, 12288, UiLanguage.ENGLISH));
        data.put("total", 16385);
        assertNull(PrefillStatus.label(frame, 16384, UiLanguage.ENGLISH));
    }

    @Test public void localizedProgressIsBounded() throws Exception {
        JSONObject data = new JSONObject().put("processed", 512).put("total",4193);
        JSONObject frame = new JSONObject().put("prefill",data);
        assertEquals("Читаю 512/4193 · 12%",PrefillStatus.label(frame,8192,UiLanguage.RUSSIAN));
        assertNull(PrefillStatus.label(frame,4096,UiLanguage.ENGLISH));
        data.put("processed",4193);
        assertEquals("Reading 4193/4193 · 100%",PrefillStatus.label(frame,12288,UiLanguage.ENGLISH));
        for (Object bad : new Object[]{0, -1, 4194, 4294967297L, true, "512", 17.2, JSONObject.NULL}) {
            data.put("processed",bad);
            assertNull(PrefillStatus.label(frame,8192,UiLanguage.RUSSIAN));
        }
        assertNull(PrefillStatus.label(new JSONObject(),8192,UiLanguage.RUSSIAN));
    }
}
