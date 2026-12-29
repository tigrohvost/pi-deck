package dev.pideck.app.core;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Explicit foreground calibration. No Pi session, tool calls, user content or production port. */
public final class EngineCalibration {
    private static final String STORE = "engine_profiles_v1";
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static final int K = 1024;
    private static final int LIMIT_MS = 180_000;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Process child;
    private long deadline;
    public record Choice(int threads, String mode) {}
    public record Sample(Choice choice, long millis) {}
    public record Result(Choice winner, List<Sample> values) {}
    public static final class InterruptedRun extends IOException {
        public final boolean hot;
        InterruptedRun(boolean hot) { super("Calibration interrupted"); this.hot = hot; }
    }

    public static boolean running() { return RUNNING.get(); }

    static List<Choice> options(boolean tarkh, int threads, boolean preferCpu) {
        if (tarkh) return List.of(new Choice(threads, preferCpu ? "cpu" : "auto"),
                new Choice(threads, preferCpu ? "auto" : "cpu"));
        ArrayList<Choice> choices = new ArrayList<>();
        choices.add(new Choice(threads, "default"));
        for (int other : new int[]{4, 2}) if (other < threads) choices.add(new Choice(other, "default"));
        return choices;
    }

    // Keep the proven baseline when the difference falls within the short test's noise margin.
    static Choice best(List<Sample> values) {
        if (values.size() < 2) throw new IllegalArgumentException("No comparison");
        Sample baseline = values.get(0), winner = baseline;
        for (Sample sample : values) {
            if (sample.millis <= 0) throw new IllegalArgumentException("No measurement");
            if (sample.millis < winner.millis) winner = sample;
        }
        return winner.millis < baseline.millis * 0.95 ? winner.choice : baseline.choice;
    }

    private static String key(ModelSpec model) {
        return model.id + "." + model.recommendedContext;
    }

    private static String signature(ModelSpec model, DeviceProfile device) {
        return Build.FINGERPRINT + "|" + device.soc + "|" + device.gpu + "|" + device.driver + "|"
                + device.extensions + "|" + model.sha256 + "|" + model.nativeRuntimeBuild();
    }

    public static Choice saved(Context context, ModelSpec model) {
        DeviceProfile device = DeviceProfile.current();
        if (device == null) return null;
        SharedPreferences prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
        String k = key(model);
        if (!signature(model, device).equals(prefs.getString(k, ""))) return null;
        int threads = prefs.getInt(k + ".threads", 0);
        String mode = prefs.getString(k + ".mode", "");
        if (threads < 1 || threads > CpuProfile.MAX_DECODE_THREADS) return null;
        if (model.isTarkh() ? !("auto".equals(mode) || "cpu".equals(mode)) : !"default".equals(mode)) return null;
        return new Choice(threads, mode);
    }

    public static void reset(Context context, ModelSpec model) {
        String k = key(model);
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
                .remove(k).remove(k + ".threads").remove(k + ".mode").apply();
    }

    public void cancel() {
        cancelled.set(true);
        Process process = child;
        if (process != null) process.destroy();
    }

    private void check() throws IOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new InterruptedRun(false);
        if (System.nanoTime() >= deadline) throw new IOException("Timeout");
    }

    private static void checkResources(Context app) throws IOException {
        PowerManager pm = app.getSystemService(PowerManager.class);
        if (Build.VERSION.SDK_INT >= 29 && pm != null
                && pm.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE) {
            throw new InterruptedRun(true);
        }
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        app.getSystemService(ActivityManager.class).getMemoryInfo(memory);
        if (memory.lowMemory || NativeLlamaService.snapshot(app).isStartingOrReady()) {
            throw new IOException("Core busy or low memory");
        }
    }

    public Result run(Context context, ModelSpec model, NativeModelStore store,
                      Consumer<Choice> progress) throws IOException {
        if (!RUNNING.compareAndSet(false, true)) throw new IOException("Already running");
        Context app = context.getApplicationContext();
        try {
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_MS);
            if (!EngineSupport.unsupportedEngine(model.serverFlavor).isEmpty() || !store.isInstalled(model)) {
                throw new IOException("Incompatible or missing model");
            }
            File weights = store.fileFor(model);
            if (!weights.getCanonicalFile().equals(weights.getAbsoluteFile())) throw new IOException("Invalid path");
            if (model.isTarkh()) TarkhRuntime.validate(weights, model.id, model.nativeRuntimeBuild(),
                    model.sha256, CpuProfile.supportsDotFp16());
            DeviceProfile device = DeviceProfile.inspect(app);
            CpuProfile cpu = CpuProfile.detect().forModel(model);
            boolean preferCpu = model.isTarkh() && TarkhRuntime.argumentsForDevice(weights,
                    model.recommendedContext, cpu.decodeThreads, 8080, Build.MANUFACTURER, Build.MODEL)
                    .contains("--compute-mode");
            List<Choice> choices = options(model.isTarkh(), cpu.decodeThreads, preferCpu);
            if (choices.size() < 2) throw new IOException("Insufficient cores");
            ArrayList<Sample> samples = new ArrayList<>();
            File libraries = new File(app.getApplicationInfo().nativeLibraryDir);
            File executable = new File(libraries, NativeLlamaService.serverLibraryForFlavor(model.serverFlavor));
            for (Choice choice : choices) {
                check();
                checkResources(app);
                progress.accept(choice);
                samples.add(measure(executable, app.getCacheDir(), weights, model,
                        cpu.withDecodeThreads(choice.threads), choice, () -> checkResources(app)));
            }
            checkResources(app);
            check();
            Choice winner = best(samples);
            String k = key(model);
            app.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
                    .putString(k, signature(model, device)).putInt(k + ".threads", winner.threads)
                    .putString(k + ".mode", winner.mode).apply();
            return new Result(winner, samples);
        } finally {
            RUNNING.set(false);
        }
    }

    interface Guard { void check() throws IOException; }

    Sample measure(File executable, File cache, File weights, ModelSpec model,
                   CpuProfile cpu, Choice choice, Guard guard) throws IOException {
        if (deadline == 0L) deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_MS);
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        String token = NativeLlamaController.newApiKey();
        List<String> args = new ArrayList<>();
        args.add(executable.getAbsolutePath());
        if (model.isTarkh()) args.addAll(TarkhRuntime.argumentsForDevice(weights, model.recommendedContext,
                cpu.decodeThreads, port, Build.MANUFACTURER, Build.MODEL, choice.mode));
        else args.addAll(model.nativeLlamaServerArguments(weights.getAbsolutePath(), cpu, port, token));
        File dir = executable.getParentFile();
        ProcessBuilder builder = new ProcessBuilder(args).directory(dir).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null")));
        builder.environment().put("LD_LIBRARY_PATH", dir.getAbsolutePath());
        builder.environment().put("TMPDIR", cache.getAbsolutePath());
        if (model.isTarkh()) {
            builder.environment().put("LLAMA_API_KEY", token);
            if (model.recommendedContext == 16384 || model.recommendedContext == 32768)
                builder.environment().put("QUANTA_AUTO_BINKV", "0");
        }
        check();
        Process process = builder.start();
        child = process;
        try {
            long waitUntil = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(55));
            while (true) {
                check();
                if (!process.isAlive() || System.nanoTime() >= waitUntil) throw new IOException("Engine failed to load");
                JSONObject health = null;
                try { health = request(port, "/health", model.isTarkh() ? null : token, null); }
                catch (IOException loading) { /* not listening or not ready yet */ }
                if (health != null && "ok".equals(health.optString("status"))) {
                    if (model.isTarkh() && (health.optInt("max_ctx") != model.recommendedContext
                            || health.optInt("kv_max") != model.recommendedContext)) throw new IOException("Context mismatch");
                    break;
                }
                guard.check();
                Thread.sleep(350);
            }
            guard.check();
            generate(port, token, model.id, "Write the word ready.", 2);
            long sum = 0;
            for (int i = 0; i < 2; i++) {
                check();
                guard.check();
                if (!process.isAlive()) throw new IOException("Engine exited");
                String prompt = (i == 0 ? "Count from 1 to 100" : "Count from 51 to 150")
                        + " in digits, separated by spaces. Output only the sequence, no explanations.";
                long start = System.nanoTime();
                int tokens = generate(port, token, model.id, prompt, 16);
                if (tokens != 16) throw new IOException("Incomplete calibration sample");
                sum += System.nanoTime() - start;
            }
            check();
            return new Sample(choice, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(sum / 2)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedRun(false);
        } finally {
            child = null;
            process.destroy();
            try {
                if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("Engine failed to stop");
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new InterruptedRun(false);
            }
        }
    }

    private int generate(int port, String token, String model, String prompt, int limit) throws IOException {
        try {
            JSONObject input = new JSONObject().put("model", model).put("stream", false)
                    .put("temperature", 0).put("max_tokens", limit)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)));
            JSONObject output = request(port, "/v1/chat/completions", token, input);
            JSONObject usage = output.optJSONObject("usage");
            if (usage == null || usage.optInt("completion_tokens", 0) < 1) throw new IOException("No usage");
            return usage.optInt("completion_tokens");
        } catch (JSONException e) {
            throw new IOException("Invalid calibration request", e);
        }
    }

    private JSONObject request(int port, String path, String token, JSONObject body) throws IOException {
        check();
        HttpURLConnection http = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection(Proxy.NO_PROXY);
        try {
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setConnectTimeout(700);
            http.setReadTimeout((int) Math.max(1, Math.min(body == null ? 1200 : 25000,
                    TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
            if (token != null) http.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                http.setRequestProperty("Content-Type", "application/json");
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(data.length);
                try (OutputStream output = http.getOutputStream()) { output.write(data); }
            }
            if (http.getResponseCode() != 200) throw new IOException("Engine not ready");
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            try (InputStream in = http.getInputStream()) {
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) != -1;) {
                    check();
                    if (response.size() + n > 128 * K) throw new IOException("Response too large");
                    response.write(buf, 0, n);
                }
            }
            return new JSONObject(new String(response.toByteArray(), StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("Invalid engine response", e);
        } finally {
            http.disconnect();
        }
    }
}
