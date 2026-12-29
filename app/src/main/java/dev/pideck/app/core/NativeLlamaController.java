package dev.pideck.app.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Coordinates native server readiness with the durable Termux-side Pi provider contract. */
public final class NativeLlamaController {
    private static final String PREFS = "native_llama_controller";
    private static final int PORT = 8080;
    private static final ScheduledExecutorService PROBES = Executors.newScheduledThreadPool(2);
    private static final ScheduledExecutorService CONTROL = Executors.newScheduledThreadPool(2);
    private static final Map<String, NativeStartupMonitor> ACTIVE = new ConcurrentHashMap<>();
    private static final Map<String, NativeStartupMonitor> ACTIVE_BY_GENERATION = new ConcurrentHashMap<>();
    public static final String LOAD_CANCELLED = "Загрузка модели отменена · Model load cancelled";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Optional bridge config allowing zero-Intent HTTP reconfigure or combined adopt+bridge boot. */
    public record BridgeLaunchSpec(
            String token,
            String accessProfile,
            long autonomousUntilMs,
            String agentMode,
            String sessionId,
            String systemPromptMode,
            String systemPrompt
    ) {
        JSONObject toBridgePayload(OperationId operationId, String modelId) throws JSONException {
            JSONObject value = new JSONObject();
            value.put("schemaVersion", 1);
            value.put("operationId", operationId.toString());
            value.put("token", token);
            value.put("modelId", modelId);
            value.put("accessProfile", accessProfile);
            value.put("autonomousUntilMs", autonomousUntilMs);
            value.put("agentMode", agentMode);
            if (sessionId != null && !sessionId.isBlank()) value.put("sessionId", sessionId);
            value.put("port", RpcBridgeClient.DEFAULT_PORT);
            value.put("systemPromptMode", systemPromptMode);
            value.put("systemPrompt", systemPrompt == null ? "" : systemPrompt);
            return value;
        }
    }

    private NativeLlamaController() {
    }

    /** Wakes the active startup monitor immediately when llama-server logs its listening socket. */
    public static void notifyServerListening(String generation) {
        if (generation == null || generation.isBlank()) return;
        NativeStartupMonitor monitor = ACTIVE_BY_GENERATION.get(generation);
        if (monitor != null) monitor.wakeNow();
    }

    public static void start(
            Context context,
            OperationId operationId,
            ModelSpec model,
            NativeModelStore store
    ) {
        start(context, operationId, model, store, null);
    }

    public static void start(
            Context context,
            OperationId operationId,
            ModelSpec model,
            NativeModelStore store,
            BridgeLaunchSpec bridgeSpec
    ) {
        Context app = context.getApplicationContext();
        if (EngineCalibration.running()) {
            publishFailure(app, operationId, "Calibration still running");
            return;
        }
        EngineCalibration.Choice tuning = EngineCalibration.saved(app, model);
        CpuProfile detected = CpuProfile.detect().forModel(model);
        CpuProfile profile = tuning == null ? detected : detected.withDecodeThreads(tuning.threads());
        String apiKey = newApiKey();
        String generation = UUID.randomUUID().toString();
        File modelFile = store.fileFor(model);
        ACTIVE.values().forEach(NativeStartupMonitor::cancel);
        ACTIVE.clear();
        ACTIVE_BY_GENERATION.clear();
        remember(app, operationId, model, apiKey, profile, generation);
        NativeLlamaService.start(
                app,
                operationId,
                generation,
                model,
                modelFile,
                profile,
                model.isTarkh()
                        ? TarkhRuntime.argumentsForDevice(modelFile, model.recommendedContext,
                                profile.decodeThreads, PORT, Build.MANUFACTURER, Build.MODEL,
                                tuning == null ? "default" : tuning.mode())
                        : model.nativeLlamaServerArguments(
                                modelFile.getAbsolutePath(), profile, PORT, apiKey, slotDirectory(app, model))
        );
        monitorAndAdopt(app, operationId, model, apiKey, profile, generation, bridgeSpec);
    }

    private static String slotDirectory(Context app, ModelSpec model) {
        if (!model.supportsSlotSnapshots()) return null;
        File directory = SlotSnapshotDirectory.prepare(app.getCacheDir(), model.id);
        return directory == null ? null : directory.getAbsolutePath();
    }

    public static boolean matchesLaunch(Context context, ModelSpec model, NativeLlamaService.Snapshot state) {
        if (!model.id.equals(state.modelId)) return false;
        if (!model.isTarkh()) return true;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return !state.serverGeneration.isBlank()
                && state.serverGeneration.equals(prefs.getString("server_generation", ""))
                && model.recommendedContext == prefs.getInt("context_tokens", -1);
    }

    /** Reattaches the durable operation after an Activity recreation in the same app process. */
    public static void resume(
            Context context,
            OperationId operationId,
            ModelSpec model
    ) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!operationId.toString().equals(prefs.getString("operation_id", ""))
                || !model.id.equals(prefs.getString("model_id", ""))
                || (model.isTarkh() && model.recommendedContext != prefs.getInt("context_tokens", -1))) {
            publishFailure(app, operationId, "Native server recovery metadata is missing");
            return;
        }
        String apiKey = prefs.getString("api_key", "");
        CpuProfile profile = CpuProfile.detect().forModel(model)
                .withDecodeThreads(prefs.getInt("decode_threads", CpuProfile.MAX_DECODE_THREADS));
        if (apiKey.isBlank()) {
            publishFailure(app, operationId, "Native server API key is missing");
            return;
        }
        String generation = prefs.getString("server_generation", "");
        if (generation.isBlank()) {
            publishFailure(app, operationId, "Native server generation is missing");
            return;
        }
        monitorAndAdopt(app, operationId, model, apiKey, profile, generation, null);
    }

    /**
     * Abandons a model load the user no longer wants. The service stops the half-loaded server at
     * once; the monitor then reports the operation as cancelled instead of waiting out its 240 s
     * startup deadline against a process that is gone.
     */
    public static void cancelStart(Context context, OperationId operationId) {
        NativeStartupMonitor monitor = ACTIVE.remove(operationId.toString());
        if (monitor == null) return;
        monitor.cancel();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!operationId.toString().equals(prefs.getString("operation_id", ""))) return;
        String generation = prefs.getString("server_generation", "");
        ACTIVE_BY_GENERATION.remove(generation, monitor);
        NativeLlamaService.stopIfGeneration(context, generation);
        CONTROL.execute(() -> publishFailure(context.getApplicationContext(), operationId, LOAD_CANCELLED));
    }

    public static void stopThen(Context context, OperationId operationId, Runnable continuation) {
        Context app = context.getApplicationContext();
        ACTIVE.values().forEach(NativeStartupMonitor::cancel);
        ACTIVE.clear();
        ACTIVE_BY_GENERATION.clear();
        String generation = NativeLlamaService.currentGeneration(app);
        NativeLlamaService.stopIfGeneration(app, generation);
        new NativeStopMonitor((task, delay) -> {
            var future = CONTROL.schedule(task, delay, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        }, () -> System.nanoTime() / 1_000_000L, () -> {
            NativeLlamaService.Snapshot current = NativeLlamaService.snapshot(app);
            return new NativeStopMonitor.Observation(
                    generation.equals(NativeLlamaService.currentGeneration(app)), current.processAlive, current.persistedState);
        }, result -> {
            if (result == NativeStopMonitor.Result.STOPPED) {
                MAIN.post(() -> {
                    NativeLlamaService.Snapshot current = NativeLlamaService.snapshot(app);
                    if (generation.equals(NativeLlamaService.currentGeneration(app)) && !current.processAlive
                            && "STOPPED".equals(current.persistedState)) continuation.run();
                    else publishFailure(app, operationId, OperationKind.STOP_SERVER, "Native server generation changed after stop");
                });
            } else publishFailure(app, operationId, OperationKind.STOP_SERVER,
                    "Native server stop failed or generation changed within the 5 second deadline");
        }, 5_000L).start();
    }

    private static void monitorAndAdopt(
            Context context,
            OperationId operationId,
            ModelSpec model,
            String apiKey,
            CpuProfile profile,
            String generation,
            BridgeLaunchSpec bridgeSpec
    ) {
        String key = operationId.toString();
        long started = System.nanoTime();
        NativeStartupMonitor[] holder = new NativeStartupMonitor[1];
        NativeStartupMonitor monitor = new NativeStartupMonitor((task, delay) -> {
            var future = PROBES.schedule(task, delay, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        }, () -> System.nanoTime() / 1_000_000L, new NativeStartupMonitor.Driver() {
            private volatile HttpURLConnection connection;
            @Override public boolean current() {
                SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                return ACTIVE.get(key) == holder[0] && key.equals(prefs.getString("operation_id", ""))
                        && generation.equals(prefs.getString("server_generation", ""));
            }
            @Override public String state() {
                NativeLlamaService.Snapshot service = NativeLlamaService.snapshot(context);
                if (!generation.equals(service.serverGeneration)) {
                    return (System.nanoTime() - started) < 10_000_000_000L ? "WAITING" : "FAILED";
                }
                return NativeLlamaService.generationRunning(generation) ? service.persistedState : "STOPPED";
            }
            @Override public boolean health() throws IOException {
                NativeLlamaService.Snapshot service = NativeLlamaService.snapshot(context);
                if (!generation.equals(service.serverGeneration) || !service.processAlive) return false;
                strictHealth(model, apiKey, value -> connection = value);
                return current() && NativeLlamaService.generationRunning(generation);
            }
            @Override public void adopt() {
                if (!current() || !NativeLlamaService.markReady(context, key, generation)) {
                    throw new IllegalStateException("Native generation is no longer ready for adoption");
                }
                NativeLlamaService.recordLoadMillis(context, model.id, (System.nanoTime() - started) / 1_000_000L);
                dispatchAdoption(
                        context, operationId, model, apiKey, profile,
                        NativeLlamaService.snapshot(context).pid, bridgeSpec
                );
                ACTIVE.remove(key, holder[0]);
                ACTIVE_BY_GENERATION.remove(generation, holder[0]);
            }
            @Override public void failed(String message) {
                if (!current()) return;
                NativeLlamaService.stopIfGeneration(context, generation);
                ACTIVE.remove(key, holder[0]);
                ACTIVE_BY_GENERATION.remove(generation, holder[0]);
                publishFailure(context, operationId, message);
            }
            @Override public void cancelIo() {
                HttpURLConnection active = connection;
                if (active != null) CONTROL.execute(active::disconnect);
            }
        }, 240_000L);
        holder[0] = monitor;
        if (ACTIVE.putIfAbsent(key, monitor) == null) {
            ACTIVE_BY_GENERATION.put(generation, monitor);
            monitor.start();
        }
    }

    private static void dispatchAdoption(
            Context context,
            OperationId operationId,
            ModelSpec model,
            String apiKey,
            CpuProfile profile,
            long pid,
            BridgeLaunchSpec bridgeSpec
    ) {
        try {
            JSONObject serverRequest = new JSONObject();
            serverRequest.put("schemaVersion", 1);
            serverRequest.put("operationId", operationId.toString());
            serverRequest.put("modelId", model.id);
            serverRequest.put("modelSha256", model.sha256);
            serverRequest.put("port", PORT);
            serverRequest.put("apiKey", apiKey);
            serverRequest.put("owner", "android-native");
            serverRequest.put("runtimeBuild", model.nativeRuntimeBuild());
            serverRequest.put("pid", pid);
            serverRequest.put("decodeThreads", profile.decodeThreads);
            // quanta_core uses one shared worker pool for prefill and decoding.
            boolean tarkh = model.isTarkh();
            if (tarkh) serverRequest.put("tarkhContext", model.recommendedContext);
            serverRequest.put("batchThreads", tarkh ? profile.decodeThreads : profile.batchThreads);
            serverRequest.put("decodeCpuSet", profile.decodeCpuSet);
            serverRequest.put("batchCpuSet", tarkh ? profile.decodeCpuSet : profile.batchCpuSet);

            if (bridgeSpec != null) {
                JSONObject bridgePayload = bridgeSpec.toBridgePayload(operationId, model.id);
                if (tarkh) bridgePayload.put("tarkhContext", model.recommendedContext);
                // Zero-Intent fast path: if the Termux bridge is already alive, adopt the new
                // native server and swap Pi's model/config over loopback HTTP in ~15 ms.
                if (tryFastBridgeReconfigure(context, operationId, serverRequest, bridgePayload, bridgeSpec.token())) {
                    return;
                }
                // Cold-boot single-Intent path: adopt server + start bridge in one Python process.
                JSONObject combined = new JSONObject();
                combined.put("server", serverRequest);
                combined.put("bridge", bridgePayload);
                new TermuxBridge(context).runRuntime(
                        operationId,
                        OperationKind.START_SERVER,
                        "server-adopt-and-bridge",
                        combined.toString()
                );
                return;
            }
            new TermuxBridge(context).runRuntime(
                    operationId,
                    OperationKind.START_SERVER,
                    "server-adopt",
                    serverRequest.toString()
            );
        } catch (JSONException | RuntimeException error) {
            throw new IllegalStateException("Could not register native server", error);
        }
    }

    private static boolean tryFastBridgeReconfigure(
            Context context,
            OperationId operationId,
            JSONObject serverRequest,
            JSONObject bridgePayload,
            String token
    ) {
        if (token == null || token.length() != 43) return false;
        try (RpcBridgeClient client = new RpcBridgeClient(token)) {
            JSONObject body = new JSONObject(bridgePayload.toString());
            body.remove("token");
            body.remove("port");
            body.put("server", serverRequest);
            JSONObject response = client.reconfigure(body);
            if (body.has("tarkhContext") && body.getInt("tarkhContext") != response.optInt("tarkhContext", -1)) {
                return false;
            }
            response.put("bridgeReady", true);
            CommandResult result = new CommandResult(
                    operationId,
                    OperationKind.START_SERVER,
                    response.toString(),
                    "",
                    0,
                    0,
                    ""
            );
            new OperationStore(context).recordResult(result);
            CommandEvents.publish(result);
            return true;
        } catch (IOException | JSONException | IllegalArgumentException ignored) {
            // Bridge is not running yet (cold boot) or busy; fall back to Termux Intent cleanly.
            return false;
        }
    }

    static void authorizeTarkh(Context app, Map<String, String> environment,
                               String operation, String generation) throws IOException {
        TarkhRuntime.authorize(environment,
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getAll(), operation, generation);
    }

    private static void strictHealth(ModelSpec model, String apiKey, java.util.function.Consumer<HttpURLConnection> active) throws IOException {
        boolean tarkh = model.isTarkh();
        JSONObject health = request("/health", tarkh ? null : apiKey, active);
        if (!"ok".equals(health.optString("status"))) {
            throw new IOException("Native health is not ready");
        }
        if (tarkh) {
            if (!TarkhRuntime.VERSION.equals(health.optString("engine_version"))) {
                throw new IOException("Unexpected Tarkh engine version");
            }
            Integer requested = model.recommendedContext;
            if (!requested.equals(health.opt("max_ctx")) || !requested.equals(health.opt("kv_max"))) {
                throw new IOException("Tarkh could not provide the requested context (" + requested + ")");
            }
            // Tarkh deliberately exposes /health even when the key is missing. Probe a
            // protected endpoint before passing a credential to this generation.
            HttpURLConnection probe = openLocal("/v1/models", active);
            try {
                if (probe.getResponseCode() != HttpURLConnection.HTTP_UNAUTHORIZED) {
                    throw new IOException("Tarkh authentication is not active");
                }
            } finally {
                probe.disconnect();
                active.accept(null);
            }
        }
        JSONObject models = request("/v1/models", apiKey, active);
        JSONArray data = models.optJSONArray("data");
        int exact = 0;
        for (int index = 0; data != null && index < data.length(); index++) {
            JSONObject item = data.optJSONObject(index);
            if (item != null && model.id.equals(item.optString("id"))) exact++;
        }
        if (exact != 1) throw new IOException("Native server exposed the wrong model");
    }

    private static HttpURLConnection openLocal(String path, java.util.function.Consumer<HttpURLConnection> active) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + PORT + path
        ).openConnection();
        active.accept(connection);
        connection.setConnectTimeout(750);
        connection.setReadTimeout(1_500);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/json");
        return connection;
    }

    private static JSONObject request(String path, String apiKey, java.util.function.Consumer<HttpURLConnection> active) throws IOException {
        HttpURLConnection connection = openLocal(path, active);
        if (apiKey != null) connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + " from native server");
            }
            byte[] raw;
            try (InputStream input = connection.getInputStream()) {
                raw = readBounded(input, 256 * 1024);
            }
            try {
                return new JSONObject(new String(raw, StandardCharsets.UTF_8));
            } catch (JSONException error) {
                throw new IOException("Native health returned malformed JSON", error);
            }
        } finally {
            connection.disconnect();
            active.accept(null);
        }
    }

    private static byte[] readBounded(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8 * 1024];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            if (count == 0) continue;
            if (output.size() + count > maximum) {
                throw new IOException("Native health response is oversized");
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static void remember(
            Context context,
            OperationId operationId,
            ModelSpec model,
            String apiKey,
            CpuProfile profile,
            String generation
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString("operation_id", operationId.toString())
                .putString("server_generation", generation)
                .putString("model_id", model.id)
                .putInt("context_tokens", model.recommendedContext)
                .putString("model_sha256", model.sha256)
                .putString("api_key", apiKey)
                .putInt("decode_threads", profile.decodeThreads)
                .putString("profile", profile.toString())
                .apply();
    }

    static String newApiKey() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static void publishFailure(
            Context context,
            OperationId operationId,
            String message
    ) {
        publishFailure(context, operationId, OperationKind.START_SERVER, message);
    }

    private static void publishFailure(Context context, OperationId operationId, OperationKind kind, String message) {
        String output;
        try {
            output = new JSONObject()
                    .put("schemaVersion", 1)
                    .put("ok", false)
                    .put("error", new JSONObject()
                            .put("code", "NATIVE_SERVER_FAILED")
                            .put("message", message))
                    .toString();
        } catch (JSONException impossible) {
            output = "";
        }
        CommandResult result = new CommandResult(
                operationId,
                kind,
                output,
                "",
                2,
                0,
                message
        );
        new OperationStore(context).recordResult(result);
        CommandEvents.publish(result);
    }

}
