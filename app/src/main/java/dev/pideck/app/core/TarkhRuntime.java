package dev.pideck.app.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The single admitted Tarkh model uses two private files and a separate Android executable. */
final class TarkhRuntime {
    static final String FLAVOR = "tarkh";
    static final String MODEL_ID = TarkhFiles.ID;
    static final String VERSION = "2.4.2";
    static final String BUILD = "tarkh-" + VERSION;
    static final String LIBRARY = "libquanta_core.so";
    static final String I8MM_LIBRARY = "libquanta_core_i8mm.so";
    static final String MODEL_SHA256 = TarkhFiles.MODEL_SHA;
    static final long MODEL_BYTES = TarkhFiles.WEIGHTS;
    static final long PLE_BYTES = TarkhFiles.PLE;

    private TarkhRuntime() {}

    static File pleFile(File model) {
        return TarkhFiles.sidecar(model);
    }

    // The importer verifies both digests. Check the pair again immediately before exec without
    // re-reading 13 GiB, and never follow a replacement symlink out of the private directory.
    static void validate(File model, String id, String build, String sha256, boolean dotFp16)
            throws IOException {
        if (!MODEL_ID.equals(id) || !BUILD.equals(build)
                || !MODEL_SHA256.equals(sha256)) {
            throw new IOException("Unexpected Tarkh runtime or model");
        }
        if (!dotFp16) throw new IOException("Tarkh requires ARM DotProd and FP16");
        checkFile(model, MODEL_BYTES, "model");
        checkFile(pleFile(model), PLE_BYTES, "PLE");
    }

    private static void checkFile(File file, long bytes, String label) throws IOException {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile() || file.length() != bytes) {
            throw new IOException("Missing or incomplete Tarkh " + label);
        }
        try (FileInputStream input = new FileInputStream(file)) {
            for (int i = 0; i < 8; i++) {
                if (input.read() != "TARKH001".charAt(i)) {
                    throw new IOException("Invalid Tarkh " + label + " header");
                }
            }
        }
    }

    static List<String> arguments(File model, int contextTokens, int threads, int port) {
        if (!TarkhFiles.supportsContext(contextTokens) || threads < 1 || threads > 8 || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid Tarkh server settings");
        }
        // Explicitly suppress automatic drafter discovery. Only the model and PLE were imported.
        return List.of(
                "--server", "--host", "127.0.0.1", "--port", Integer.toString(port),
                "--model", model.getAbsolutePath(), "--alias", MODEL_ID,
                "--ctx-size", Integer.toString(contextTokens), "--threads", Integer.toString(threads),
                "--ple-file", pleFile(model).getAbsolutePath(),
                "--kv-k8v4", "--moe-eq4", "--k", "6", "--no-spec", "--log-progress"
        );
    }

    // Avoid slow automatic Vulkan prefill on this Galaxy S23 Ultra profile.
    static List<String> argumentsForDevice(File model, int contextTokens, int threads, int port,
                                           String manufacturer, String deviceModel) {
        return argumentsForDevice(model, contextTokens, threads, port, manufacturer, deviceModel, "default");
    }

    static List<String> argumentsForDevice(File model, int contextTokens, int threads, int port,
                                           String manufacturer, String deviceModel, String mode) {
        List<String> base = arguments(model, contextTokens, threads, port);
        if (mode == null) throw new IllegalArgumentException("Invalid Tarkh compute mode");
        boolean forceCpu = switch (mode) {
            case "default" -> TarkhFiles.MODEL.equals(model.getName())
                    && contextTokens >= TarkhFiles.DEFAULT_CONTEXT && threads == 5
                    && "samsung".equalsIgnoreCase(manufacturer) && "SM-S918B".equals(deviceModel);
            case "auto" -> false;
            case "cpu" -> true;
            default -> throw new IllegalArgumentException("Invalid Tarkh compute mode");
        };
        if (!forceCpu) return base;
        List<String> cpu = new ArrayList<>(base);
        cpu.add("--compute-mode");
        cpu.add("cpu");
        return cpu;
    }

    /** Bind the secret to the pending generation. An empty LLAMA_API_KEY disables authentication. */
    static void authorize(Map<String, String> environment, Map<String, ?> launch,
                          String operation, String generation) throws IOException {
        Object key = launch.get("api_key");
        if (!operation.equals(launch.get("operation_id"))
                || !generation.equals(launch.get("server_generation"))
                || !MODEL_ID.equals(launch.get("model_id"))
                || !MODEL_SHA256.equals(launch.get("model_sha256"))
                || !(key instanceof String token) || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new IOException("Tarkh launch credentials unavailable or stale");
        }
        environment.put("LLAMA_API_KEY", token);
        // Keep full attention through 32K. At 64K allow Tarkh 2.4.2 to select
        // BinKV-Q4 and, where appropriate, temporary MFlashKV in the app cache.
        Object window = launch.get("context_tokens");
        if (Integer.valueOf(TarkhFiles.DEFAULT_CONTEXT).equals(window) || Integer.valueOf(32768).equals(window)) {
            environment.put("QUANTA_AUTO_BINKV", "0");
        }
    }
}
