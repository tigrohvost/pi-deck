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

    private static final long GIB = 1L << 30;

    private static ModelSpec qwen() throws Exception {
        return ModelCatalog.parse(new String(Files.readAllBytes(Path.of("src/main/assets/models-v2.json")), java.nio.charset.StandardCharsets.UTF_8))
                .byId(TarkhFiles.ID).orElseThrow();
    }

    @Test public void autoIsOptInOnUpgradeAndPreviewDoesNotChangeLiveWindow() {
        Map<String, Object> values = new HashMap<>();
        DeckPreferences prefs = preferences(values);
        assertTrue(prefs.tarkhContextAuto());
        assertEquals(16384, prefs.suggestedTarkhContext(1L));
        assertTrue(values.isEmpty());
        values.put("qwen4_context_v1", 16384);
        assertFalse(prefs.tarkhContextAuto());
        values.put("qwen4_context_v1", 65536);
        assertFalse(prefs.tarkhContextAuto());
        prefs.setTarkhContextAuto(true);
        assertEquals(65536, preferences(values).tarkhContext());
        assertEquals(16384, prefs.suggestedTarkhContext(64L * GIB));
        assertThrows(IllegalArgumentException.class, () -> prefs.commitAutoTarkhContext(32768));
        assertThrows(IllegalArgumentException.class, () -> prefs.commitAutoTarkhContext(1));
        prefs.commitAutoTarkhContext(12288);
        assertEquals(12288, preferences(values).tarkhContext());
        assertTrue(preferences(values).tarkhContextAuto());
        prefs.setTarkhContext(12288);
        assertFalse(preferences(values).tarkhContextAuto());
        prefs.setTarkhContext(65536);
        assertEquals(65536, preferences(values).tarkhContext());
        assertFalse(preferences(values).tarkhContextAuto());
    }

    @Test public void measuredPeakIsScopedAndReclaimableMappingsDoNotForceDownshift() throws Exception {
        ModelSpec model = qwen();
        ModelMemory shape = new ModelMemory(model);
        Map<String, Object> values = new HashMap<>();
        DeckPreferences prefs = preferences(values);
        assertEquals(0L, prefs.measuredPeakBytes(model));
        prefs.recordModelMemory(shape, 9 * GIB, 8 * GIB, false, 100);
        prefs.recordModelMemory(shape, 2 * GIB, 3 * GIB, false, 200);
        assertEquals(9 * GIB, preferences(values).measuredPeakBytes(model));
        assertEquals(0L, prefs.measuredPeakBytes(model.withTarkhContext(8192)));
        assertEquals(16384, prefs.suggestedTarkhContext(8 * GIB));
        assertEquals(12288, prefs.suggestedTarkhContext(6 * GIB));
        assertEquals(16384, prefs.tarkhContext());
        prefs.recordModelMemory(new ModelMemory(model.id, model.sha256, "other", 16384),
                10 * GIB, 8 * GIB, true, 0);
        assertEquals(16384, prefs.suggestedTarkhContext(8 * GIB));
        assertEquals(9 * GIB, prefs.measuredPeakBytes(model));
        prefs.setOomRiskAcknowledged(model);
        assertTrue(preferences(values).oomRiskAcknowledged(model));
        assertFalse(preferences(values).oomRiskAcknowledged(model.withTarkhContext(32768)));
    }

    @Test public void pressureAtSmallerWindowRulesOutUntestedLargerWindows() throws Exception {
        ModelSpec model = qwen();
        DeckPreferences prefs = preferences(new HashMap<>());
        prefs.recordModelMemory(new ModelMemory(model.withTarkhContext(12288)), 0, 0, true, -1);
        assertEquals(8192, prefs.suggestedTarkhContext(10 * GIB));
        prefs.recordModelMemory(new ModelMemory(model.withTarkhContext(8192)), 4 * GIB, 8 * GIB, false, 8000);
        assertEquals(8192, prefs.suggestedTarkhContext(10 * GIB));
        prefs.recordModelMemory(new ModelMemory(model.withTarkhContext(12288)), 7 * GIB, 8 * GIB, false, 11000);
        assertEquals(16384, prefs.suggestedTarkhContext(10 * GIB));
    }

    @Test public void confirmedPressureSurvivesShortRunsAndDoesNotRewriteManualChoice() throws Exception {
        ModelSpec model = qwen();
        Map<String, Object> values = new HashMap<>();
        DeckPreferences prefs = preferences(values);
        prefs.setTarkhContext(16384);
        for (int window : new int[]{16384, 12288, 8192, 4096}) {
            prefs.recordModelMemory(new ModelMemory(model.withTarkhContext(window)), 0, 0, true, -1);
            assertEquals(Math.max(4096, window - 4096), preferences(values).suggestedTarkhContext(16 * GIB));
            assertEquals(16384, prefs.tarkhContext());
            assertFalse(prefs.tarkhContextAuto());
        }
        prefs.recordModelMemory(new ModelMemory(model), GIB, 12 * GIB, false, 1024);
        assertEquals(4096, prefs.suggestedTarkhContext(16 * GIB));
        prefs.recordModelMemory(new ModelMemory(model), 2 * GIB, 12 * GIB, false, 13_000);
        assertEquals(16384, prefs.suggestedTarkhContext(16 * GIB));
    }

    private static DeckPreferences preferences(Map<String, Object> values) {
        ClassLoader loader = QwenWindowTest.class.getClassLoader();
        Map<String, Object> pending = new HashMap<>();
        var editor = Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "putInt", "putBoolean", "putLong", "putString" -> { pending.put((String) args[0], args[1]); yield proxy; }
                    case "remove" -> { values.remove((String) args[0]); yield proxy; }
                    case "apply" -> { values.putAll(pending); pending.clear(); yield null; }
                    default -> throw new AssertionError(method.getName());
                });
        var prefs = (SharedPreferences) Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAll" -> Map.copyOf(values);
                    case "getLong", "getString" -> values.getOrDefault(args[0], args[1]);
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
