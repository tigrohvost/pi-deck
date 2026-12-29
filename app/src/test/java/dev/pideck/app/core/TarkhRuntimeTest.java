package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class TarkhRuntimeTest {
    @Rule public TemporaryFolder directory = new TemporaryFolder();
    private static final String KEY = "0123456789abcdef0123456789abcdef0123456789_";

    @Test
    public void usesNativeFlagsWithNoApiKeySlotsOrImplicitDraft() {
        File model = new File(directory.getRoot(), "Qwen4 M.tarkh");
        assertEquals("libquanta_core_i8mm.so", NativeLlamaService.serverLibraryForFlavor("tarkh", true));
        assertEquals("libquanta_core.so", NativeLlamaService.serverLibraryForFlavor("tarkh", false));
        assertEquals(CpuProfile.supportsI8mm() ? TarkhRuntime.I8MM_LIBRARY : TarkhRuntime.LIBRARY,
                NativeLlamaService.serverLibraryForFlavor("tarkh"));
        assertEquals("libpideck_llama_server.so", NativeLlamaService.serverLibraryForFlavor("stock"));
        assertThrows(IllegalArgumentException.class, () -> NativeLlamaService.serverLibraryForFlavor("tarkh2"));
        assertEquals(List.of(
                "--server", "--host", "127.0.0.1", "--port", "8080",
                "--model", model.getAbsolutePath(), "--alias", "qwen4-tarkh",
                "--ctx-size", "4096", "--threads", "5", "--ple-file", model.getAbsolutePath() + ".ple",
                "--kv-k8v4", "--moe-eq4", "--k", "6", "--no-spec", "--log-progress"
        ), TarkhRuntime.arguments(model, 4096, 5, 8080));
        assertThrows(IllegalArgumentException.class, () -> TarkhRuntime.arguments(model, 4096, 0, 8080));
    }

    @Test
    public void minimumIsaAndVariantAreSeparateDecisions() {
        for (String flavor : List.of("prism", "tarkh", "nanbeige42")) {
            assertEquals(CpuProfile.missingDotFp16(), EngineSupport.unsupportedEngine(flavor));
        }
        for (String flavor : List.of("stock", "k2horizon")) {
            assertEquals("", EngineSupport.unsupportedEngine(flavor));
        }
        String arm82 = "Features : asimddp asimdhp";
        assertTrue(CpuProfile.supportsDotFp16(arm82));
        assertEquals("libquanta_core.so", NativeLlamaService.serverLibraryForFlavor("tarkh",
                CpuProfile.supportsI8mm(arm82)));
        assertEquals("libquanta_core_i8mm.so", NativeLlamaService.serverLibraryForFlavor("tarkh",
                CpuProfile.supportsI8mm(arm82 + " i8mm")));
        assertEquals("libpideck_k2horizon_server.so", NativeLlamaService.serverLibraryForFlavor("k2horizon", false));
        assertEquals("libpideck_k2horizon_i8mm_server.so", NativeLlamaService.serverLibraryForFlavor("k2horizon", true));
    }

    @Test
    public void computeModeOverrideIsIndependentOfPhoneAndDoesNotInjectArbitraryFlags() {
        File model = new File(directory.getRoot(), TarkhFiles.MODEL);
        List<String> base = TarkhRuntime.arguments(model, 16384, 5, 8080);
        assertEquals(base, TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, "samsung", "SM-S918B", "auto"));
        assertEquals(TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, "samsung", "SM-S918B"),
                TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, "samsung", "SM-S918B", "default"));
        List<String> cpu = TarkhRuntime.argumentsForDevice(model, 4096, 3, 8080, null, null, "cpu");
        assertEquals(TarkhRuntime.arguments(model, 4096, 3, 8080), cpu.subList(0, cpu.size() - 2));
        assertEquals(List.of("--compute-mode", "cpu"), cpu.subList(cpu.size() - 2, cpu.size()));
        for (String invalid : new String[]{null, "", "vulkan", "--port 9999"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, "samsung", "SM-S918B", invalid));
        }
    }

    @Test
    public void s23CpuProfileAddsOnlyOneFlagPair() {
        File model = new File(directory.getRoot(), TarkhFiles.MODEL);
        List<String> base = TarkhRuntime.arguments(model, 16384, 5, 8080);
        assertFalse(base.contains("--compute-mode"));
        for (String vendor : List.of("samsung", "Samsung")) {
            List<String> trial = TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, vendor, "SM-S918B");
            assertEquals(base, trial.subList(0, base.size()));
            assertEquals(List.of("--compute-mode", "cpu"), trial.subList(base.size(), trial.size()));
        }
    }

    @Test
    public void s23CpuProfileLeavesOtherProfilesUnchanged() {
        File model = new File(directory.getRoot(), TarkhFiles.MODEL);
        for (int window : TarkhFiles.CONTEXTS) {
            for (int threads = 1; threads <= 8; threads++) {
                if (window >= 16384 && threads == 5) {
                    List<String> args = TarkhRuntime.argumentsForDevice(model, window, threads, 8080, "samsung", "SM-S918B");
                    assertEquals("cpu", args.get(args.indexOf("--compute-mode") + 1));
                    assertEquals(Integer.toString(window), args.get(args.indexOf("--ctx-size") + 1));
                    continue;
                }
                assertEquals(TarkhRuntime.arguments(model, window, threads, 8080),
                        TarkhRuntime.argumentsForDevice(model, window, threads, 8080, "samsung", "SM-S918B"));
            }
        }
        List<String> base = TarkhRuntime.arguments(model, 16384, 5, 8080);
        for (String device : new String[]{null, "", "SM-S918U", "SM-S918B/DS", "SM-S928B"}) {
            assertEquals(base, TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, "samsung", device));
        }
        for (String vendor : new String[]{null, "", "other"}) {
            assertEquals(base, TarkhRuntime.argumentsForDevice(model, 16384, 5, 8080, vendor, "SM-S918B"));
        }
        File other = new File(directory.getRoot(), "other.tarkh");
        assertEquals(TarkhRuntime.arguments(other, 16384, 5, 8080),
                TarkhRuntime.argumentsForDevice(other, 16384, 5, 8080, "samsung", "SM-S918B"));
    }

    @Test
    public void s23CpuProfilePreservesArgumentValidation() {
        File model = new File(directory.getRoot(), TarkhFiles.MODEL);
        assertThrows(IllegalArgumentException.class,
                () -> TarkhRuntime.argumentsForDevice(model, 16384, 5, 0, "samsung", "SM-S918B"));
        assertThrows(IllegalArgumentException.class,
                () -> TarkhRuntime.argumentsForDevice(model, 65537, 5, 8080, "samsung", "SM-S918B"));
        assertThrows(IllegalArgumentException.class,
                () -> TarkhRuntime.argumentsForDevice(model, 16384, 0, 8080, "samsung", "SM-S918B"));
    }

    @Test
    public void denseAttentionForAuthorizedSixteenAndThirtyTwoK() throws IOException {
        for (int window : TarkhFiles.CONTEXTS) {
            var auth = Map.of("operation_id", "op", "server_generation", "gen", "api_key", KEY,
                    "model_id", "qwen4-tarkh", "model_sha256", TarkhRuntime.MODEL_SHA256,
                    "context_tokens", window);
            Map<String, String> environment = new HashMap<>();
            assertThrows(IOException.class, () -> TarkhRuntime.authorize(environment, auth, "op", "stale"));
            assertTrue(environment.isEmpty());
            TarkhRuntime.authorize(environment, auth, "op", "gen");
            assertEquals(KEY, environment.get("LLAMA_API_KEY"));
            assertEquals(window == 16384 || window == 32768 ? "0" : null, environment.get("QUANTA_AUTO_BINKV"));
        }
    }

    @Test
    public void onlyCurrentGenerationCanSetAnEnvironmentKey() throws IOException {
        Map<String, String> auth = new HashMap<>(Map.of(
                "operation_id", "op", "server_generation", "gen", "api_key", KEY,
                "model_id", "qwen4-tarkh", "model_sha256", TarkhRuntime.MODEL_SHA256));
        Map<String, String> environment = new HashMap<>();
        TarkhRuntime.authorize(environment, auth, "op", "gen");
        assertEquals(Map.of("LLAMA_API_KEY", KEY), environment);
        environment.clear();
        assertThrows(IOException.class, () -> TarkhRuntime.authorize(environment, auth, "op", "old"));
        assertThrows(IOException.class, () -> TarkhRuntime.authorize(environment, auth, "old", "gen"));
        for (String field : auth.keySet()) {
            Map<String, String> stale = new HashMap<>(auth);
            stale.put(field, "");
            IOException failure = assertThrows(IOException.class,
                    () -> TarkhRuntime.authorize(environment, stale, "op", "gen"));
            assertFalse(failure.getMessage().contains(KEY));
        }
        assertTrue(environment.isEmpty());
    }

    @Test
    public void validatesBothHeadersSizesAndPinnedRuntime() throws IOException {
        File model = directory.newFile("model.tarkh");
        File ple = TarkhRuntime.pleFile(model);
        writeSparseHeader(model, "TARKH001", TarkhRuntime.MODEL_BYTES);
        assertThrows(IOException.class, () -> validate(model));
        writeSparseHeader(ple, "TARKH001", TarkhRuntime.PLE_BYTES - 1);
        assertThrows(IOException.class, () -> validate(model));
        writeSparseHeader(ple, "NOT-PLE!", TarkhRuntime.PLE_BYTES);
        assertThrows(IOException.class, () -> validate(model));
        writeSparseHeader(ple, "TARKH001", TarkhRuntime.PLE_BYTES);
        validate(model);
        assertThrows(IOException.class, () -> TarkhRuntime.validate(model, "qwen4-tarkh", "tarkh-2.4.2",
                TarkhRuntime.MODEL_SHA256, false));
        assertThrows(IOException.class, () -> TarkhRuntime.validate(model, "wrong", "tarkh-2.4.2",
                TarkhRuntime.MODEL_SHA256, true));
        assertThrows(IOException.class, () -> TarkhRuntime.validate(model, "qwen4-tarkh", "tarkh-2.3.0",
                TarkhRuntime.MODEL_SHA256, true));
        assertThrows(IOException.class, () -> TarkhRuntime.validate(model, "qwen4-tarkh", "tarkh-2.4.2",
                "unverified", true));
        writeSparseHeader(model, "GGUF0000", TarkhRuntime.MODEL_BYTES);
        assertThrows(IOException.class, () -> validate(model));
        writeSparseHeader(model, "TARKH001", TarkhRuntime.MODEL_BYTES);
        File other = new File(directory.getRoot(), "moved.ple");
        Files.move(ple.toPath(), other.toPath());
        Files.createSymbolicLink(ple.toPath(), other.toPath());
        assertThrows(IOException.class, () -> validate(model));
    }

    private static void validate(File model) throws IOException {
        TarkhRuntime.validate(model, "qwen4-tarkh", "tarkh-2.4.2", TarkhRuntime.MODEL_SHA256, true);
    }

    // Linux sparse test fixtures allocate only the first block.
    private static void writeSparseHeader(File target, String header, long length) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(target, "rw")) {
            file.writeBytes(header);
            file.setLength(length);
        }
    }
}
