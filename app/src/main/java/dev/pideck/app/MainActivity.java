package dev.pideck.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import dev.pideck.app.core.AccessProfile;
import dev.pideck.app.core.AgentMode;
import dev.pideck.app.core.AndroidPing;
import dev.pideck.app.core.AutonomousGrant;
import dev.pideck.app.core.BridgeEvent;
import dev.pideck.app.core.BridgeFaultPolicy;
import dev.pideck.app.core.BridgeTokenStore;
import dev.pideck.app.core.CommandEvents;
import dev.pideck.app.core.CommandResult;
import dev.pideck.app.core.DeckPreferences;
import dev.pideck.app.core.DeviceProfile;
import dev.pideck.app.core.EngineCalibration;
import dev.pideck.app.core.EngineSupport;
import dev.pideck.app.core.CpuProfile;
import dev.pideck.app.core.DiagnosticReport;
import dev.pideck.app.core.GenerationSpeed;
import dev.pideck.app.core.RuntimeTelemetry;
import dev.pideck.app.core.IdleShutdown;
import dev.pideck.app.core.InferenceDisplayPolicy;
import dev.pideck.app.core.ServerProgress;
import dev.pideck.app.core.ThermalHeadroom;
import dev.pideck.app.core.TranscriptStore;
import dev.pideck.app.core.TurnClock;
import dev.pideck.app.core.TurnPhase;
import dev.pideck.app.core.ModelCatalog;
import dev.pideck.app.core.ModelDownloadManager;
import dev.pideck.app.core.ModelLifecycle;
import dev.pideck.app.core.ModelMeasurements;
import dev.pideck.app.core.ModelSpec;
import dev.pideck.app.core.MemoryPressurePolicy;
import dev.pideck.app.core.NativeLlamaController;
import dev.pideck.app.core.NativeLlamaService;
import dev.pideck.app.core.NativeModelStore;
import dev.pideck.app.core.OperationCoordinator;
import dev.pideck.app.core.OperationId;
import dev.pideck.app.core.OperationKind;
import dev.pideck.app.core.OperationRecord;
import dev.pideck.app.core.OperationState;
import dev.pideck.app.core.PendingPromptDispatch;
import dev.pideck.app.core.PlanLedger;
import dev.pideck.app.core.OperationStore;
import dev.pideck.app.core.PiJsonOutput;
import dev.pideck.app.core.RpcBridgeClient;
import dev.pideck.app.core.RuntimeAssetBundle;
import dev.pideck.app.core.RuntimeScripts;
import dev.pideck.app.core.SessionContract;
import dev.pideck.app.core.SessionId;
import dev.pideck.app.core.IdleCompaction;
import dev.pideck.app.core.SessionContextUsage;
import dev.pideck.app.core.TarkhFiles;
import dev.pideck.app.core.PrefillStatus;
import dev.pideck.app.core.StallWatchdog;
import dev.pideck.app.core.StartupPolicy;
import dev.pideck.app.core.SystemPromptSettings;
import dev.pideck.app.core.TermuxBridge;
import dev.pideck.app.core.TermuxEnvironment;
import dev.pideck.app.core.UiLanguage;
import dev.pideck.app.ui.ConsoleEntry;
import dev.pideck.app.ui.WebSources;
import dev.pideck.app.ui.FileResults;
import dev.pideck.app.ui.CoreRootView;
import dev.pideck.app.ui.DeckDialogs;
import dev.pideck.app.ui.DeckStyle;
import dev.pideck.app.ui.DeckView;
import dev.pideck.app.ui.DecisionCardView;
import dev.pideck.app.ui.FailureCardView;
import dev.pideck.app.ui.ModelDialogs;
import dev.pideck.app.ui.Palette;
import dev.pideck.app.ui.PlanDecisionCardView;
import dev.pideck.app.ui.SessionsRootView;
import dev.pideck.app.ui.SessionsScreen;
import dev.pideck.app.ui.TabBarView;

public final class MainActivity extends Activity implements DeckView.Listener, CommandEvents.Listener {
    private static final int REQUEST_RUN_COMMAND = 41;
    private static final int REQUEST_MODEL_DOCUMENT = 42;
    private static final int REQUEST_DIAGNOSTIC_DOCUMENT = 43;
    private static final int REQUEST_TARKH_PAIR = 44;
    private static final String HANDSHAKE_COMMAND =
            "mkdir -p ~/.termux && " +
            "(grep -q '^allow-external-apps=true$' ~/.termux/termux.properties 2>/dev/null || " +
            "printf '\\nallow-external-apps=true\\n' >> ~/.termux/termux.properties) && " +
            "termux-reload-settings && " +
            "([ -d \"$HOME/storage/downloads\" ] || termux-setup-storage)";
    private static final Pattern ANSI = Pattern.compile(
            "(?:\\u001B\\][^\\u0007]*(?:\\u0007|\\u001B\\\\))|(?:\\u001B\\[[0-?]*[ -/]*[@-~])"
    );
    /** Warming takes two steps, server then bridge. Beyond that a queued prompt is being lied to. */
    private static final int MAX_QUEUED_WARM_ATTEMPTS = 3;
    /** Ignore accidental one-frame edits while still hiding the 19-30 second model load. */
    private static final long COMPOSER_WARM_DELAY_MS = 900L;
    /** Avoid a SharedPreferences write per keystroke while keeping a foreground draft durable. */
    private static final long COMPOSER_DRAFT_SAVE_DELAY_MS = 350L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Future<?> pendingPing;
    private EngineCalibration calibration;
    private AlertDialog calibrationDialog;

    private DeckView deck;
    private Palette palette;
    private DeckPreferences prefs;
    private TranscriptStore transcript;
    /** The running turn's single phase; null when no inference is active. */
    private TurnPhase turnPhase;
    private OperationStore operationStore;
    private OperationCoordinator operations;
    private TermuxBridge termux;
    private TermuxEnvironment termuxEnvironment;
    private ModelDownloadManager modelDownloads;
    private NativeModelStore nativeModels;
    private ModelCatalog modelCatalog;
    private BridgeTokenStore bridgeTokenStore;
    private RpcBridgeClient rpc;
    private AccessProfile accessProfile;
    private AgentMode agentMode;
    private UiLanguage uiLanguage;
    private ModelSpec selectedModel;
    private long totalRam;
    private long availableRam;
    private long freeStorage;
    private int cpuThreads;
    private boolean lowMemory;
    private boolean modelSelectionRequired;
    private boolean activityStarted;
    private boolean composerHasText;
    private boolean composerWarmAttempted;
    private String runtimeFingerprint;
    private boolean runtimeUpdateAttempted;
    private boolean runtimeUpdateAvailable;
    private boolean focusComposerOnWindowFocus;
    private boolean warmAfterRuntimeUpdate;
    private String pendingComposerDraft = "";

    private boolean linkConfirmed;
    private boolean serverReady;
    private boolean bridgeReady;
    private boolean bridgeConnected;
    private String bridgeFault = "";
    private int bridgeDisconnectFailures;
    private long bridgeDisconnectedSinceMs;
    private boolean bridgeDisconnectSurfaced;
    private boolean busy;
    private String busyPhase = "";
    private boolean verifying;
    private String verifyingModelId;
    private int verificationPercent;
    private int installationPercent;
    private String verificationFault = "";
    private float textScale;
    /** A prompt typed while a turn was running, or at a cold core; dispatched once the deck can. */
    private String queuedPrompt;
    private boolean queuedPromptPlanRequested;
    private int queuedWarmAttempts;
    /** The heat warning is worth one line per turn, not one per event. */
    private boolean thermalWarned;
    /** A dispatch delayed by the cooldown wait; new prompts queue instead of racing it. */
    private boolean pacingWait;
    /** POST_NOTIFICATIONS is asked at most once per process; the system remembers denials. */
    private boolean notificationPermissionRequested;
    /** Last listing of ~/.pideck/sessions, as the Termux runtime reported it. */
    private JSONArray sessions = new JSONArray();
    private int sessionCount;
    private int nextSessionOffset = -1;
    private int archivedSessionCount = -1;
    private String detectedPiVersion = "";
    private long sessionBytes;
    private boolean sessionBytesPartial;
    private boolean sessionsRequested;
    private String sessionsFault = "";
    private Runnable watchdog;
    private StallWatchdog stallState;
    private int heartbeatTick;
    private int startupProbeAttempts;
    private boolean startupProbeInFlight;
    private final Runnable startupProbeRetry = this::probeRuntimeOnLaunch;
    private boolean accessGrantRestartPending;
    private boolean memoryPressureWarned;
    private AlertDialog approvalDialog;
    private AlertDialog recoveryDialog;
    private boolean recoveryProbeInFlight;
    private String currentApprovalId;
    private String observedBridgeInstance;
    private String clearedHistoryBridgeInstance;
    private boolean clearingSessionHistory;
    private String pendingModelDocumentId;
    private String pendingDiagnosticReport;
    private SessionContextUsage contextUsage;
    private boolean contextCompacting;
    private String smartCompactionAttemptSession;
    private long smartCompactionAttemptTokens = -1L;
    private boolean inferenceActive;
    /** Start, first output and streamed size of the running turn. */
    private final TurnClock turnClock = new TurnClock();
    private String inferencePhase = "";
    private long modelPhaseStartedAt;
    private String pendingPromptAfterCompaction;
    private boolean pendingPlanAfterCompaction;
    private String pendingPromptAfterNewSession;
    private boolean pendingPlanAfterNewSession;
    private final PendingPromptDispatch pendingRpcPrompt = new PendingPromptDispatch();
    private AlertDialog contextWarningDialog;
    private PlanLedger planLedger = PlanLedger.empty();

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            // Capacity probing hits StatFs and ActivityManager, so it does not need every tick.
            consumeMemoryStop();
            if (heartbeatTick % 4 == 0) updateCapacity();
            heartbeatTick++;
            reconcileExpiredAccessGrant();
            refreshUi();
            main.postDelayed(this, heartbeatDelay());
        }
    };

    private final RuntimeTelemetry.Listener telemetryObserver = sample ->
            deck.addTelemetrySample(sample.timeMs(), sample.speed(), sample.estimated(),
                    sample.usedRam(), sample.totalRam(), sample.batteryCelsius(), sample.prompt());

    private final Runnable inferenceProgressTicker = new Runnable() {
        @Override
        public void run() {
            if (!inferenceActive || !turnClock.awaitingFirstOutput()) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            // Phase, elapsed time and Stop share one pinned row. A delayed prefill sample
            // must not override a tool, a pending approval, or actual generated output.
            String label = inferencePhase;
            if (turnPhase == TurnPhase.THINKING || turnPhase == TurnPhase.PREPARING) {
                ServerProgress sample = ServerProgress.latestSince(
                        Math.max(modelPhaseStartedAt, now - 12_000L));
                if (turnClock.hasHiddenOutput()) {
                    label = turnClock.hiddenPhase(uiLanguage);
                } else if (sample != null && sample.kind == ServerProgress.Kind.PROMPT
                        && !sample.promptComplete()) {
                    label = t("Читаю запрос · ", "Reading input · ")
                            + (int) Math.floor(sample.fraction * 100) + "%";
                } else if (sample != null) {
                    label = t("Генерация ответа", "Generating answer");
                }
            }
            deck.setGenerationProgress(label);
            main.postDelayed(this, 1_000L);
        }
    };

    private final IdleCompaction idleCompaction = new IdleCompaction(
            main::postDelayed, main::removeCallbacks,
            this::eligibleForIdleCompaction, this::maybeSmartCompactSession);
    private final Runnable composerWarmup = this::maybeWarmCoreForComposerIntent;
    private final Runnable persistComposerDraft = () ->
            prefs.setComposerDraft(pendingComposerDraft);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new DeckPreferences(this);
        transcript = new TranscriptStore(
                new java.io.File(getFilesDir(), "transcript-v1.json"),
                prefs::takeLegacyTranscript
        );
        runtimeFingerprint = RuntimeAssetBundle.fingerprint(this);
        operationStore = new OperationStore(this);
        operations = new OperationCoordinator(operationStore);
        try {
            long packageUpdatedAt = getPackageManager()
                    .getPackageInfo(getPackageName(), 0)
                    .lastUpdateTime;
            operations.failRuntimeInstallStartedBefore(packageUpdatedAt);
            operations.failNativeStartStartedBefore(packageUpdatedAt);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        palette = Palette.forId(prefs.colorScheme());
        accessProfile = prefs.accessProfile();
        agentMode = prefs.agentMode();
        uiLanguage = prefs.uiLanguage();
        UiLanguage.setActive(uiLanguage);
        bridgeTokenStore = new BridgeTokenStore(this);
        rpc = new RpcBridgeClient(bridgeTokenStore.getOrCreate());
        observedBridgeInstance = prefs.bridgeInstanceId();
        OperationRecord restoredOperation = operations.active();
        clearingSessionHistory = restoredOperation != null
                && restoredOperation.kind == OperationKind.CLEAR_SESSIONS;
        if (clearingSessionHistory) clearedHistoryBridgeInstance = observedBridgeInstance;

        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        );
        getWindow().setStatusBarColor(palette.panel);
        getWindow().setNavigationBarColor(palette.background);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }

        io.execute(() -> {
            DeviceProfile.inspect(getApplicationContext());
            main.post(() -> { if (activityStarted && !isDestroyed()) refreshUi(); });
        });
        termux = new TermuxBridge(this);
        termuxEnvironment = termux.inspectEnvironment();
        modelDownloads = new ModelDownloadManager(this, prefs);
        nativeModels = new NativeModelStore(this, prefs);
        modelCatalog = ModelCatalog.initialize(this).withTarkhContext(prefs.tarkhContext());
        modelDownloads.releaseStaleGrants(modelCatalog.all());
        updateCapacity();
        String savedModel = prefs.selectedModelId();
        selectedModel = modelCatalog.byId(savedModel).orElseGet(
                () -> modelCatalog.recommend(availableRam, lowMemory, freeStorage)
        );
        contextUsage = SessionContextUsage.unknown(selectedModel.recommendedContext);
        modelSelectionRequired = savedModel == null || modelCatalog.byId(savedModel).isEmpty();
        if (savedModel != null && modelSelectionRequired) prefs.clearSelectedModelId();
        linkConfirmed = prefs.isTermuxLinkConfirmed();
        // The foreground service outlives the Activity, and its state is app-private: reading it
        // here means a surviving core is known before Termux has been asked anything at all.
        NativeLlamaService.Snapshot bootSnapshot = NativeLlamaService.snapshot(this);
        serverReady = "READY".equals(bootSnapshot.state)
                && NativeLlamaController.matchesLaunch(this, selectedModel, bootSnapshot);
        OperationRecord restored = operations.active();
        busy = restored != null && !restored.state.isTerminal();
        String durableQueue = prefs.queuedPrompt();
        queuedPrompt = durableQueue.isBlank() ? null : durableQueue;
        queuedPromptPlanRequested = queuedPrompt != null && prefs.queuedPromptPlanRequested();
        planLedger = prefs.planLedger();

        textScale = DeckStyle.normalizeScale(prefs.textScale());
        deck = new DeckView(this, this, palette, textScale, uiLanguage);
        deck.setModelPicker(this::showQuickModels);
        setContentView(deck);
        deck.setEntries(transcript.load());
        deck.setWorkspacePath(workspaceLabel());
        pendingComposerDraft = queuedPrompt == null ? prefs.composerDraft() : "";
        deck.restorePrompt(pendingComposerDraft);
        deck.setActiveTab(StartupPolicy.initialTab(
                prefs.activeTab(),
                busy || queuedPrompt != null || !pendingComposerDraft.isBlank()
        ));
        if (savedInstanceState != null) {
            deck.setActiveTab(savedInstanceState.getInt("visible_tab", 0));
        } else if (prefs.consentGranted() && queuedPrompt == null && !busy) {
            // The window may acquire focus after a cold Termux/app startup. Asking
            // the IME earlier is ignored because the editor is not served yet.
            focusComposerOnWindowFocus = true;
        }
        refreshUi();
        if (restored != null && !restored.state.isTerminal()) {
            OperationRecord active = operations.active();
            if (active != null) {
                main.post(() -> armRestoredWatchdog(active));
                NativeLlamaService.Snapshot nativeState = NativeLlamaService.snapshot(this);
                if (active.kind == OperationKind.START_SERVER
                        && active.operationId.toString().equals(nativeState.operationId)
                        && nativeState.isStartingOrReady()) {
                    main.post(() -> NativeLlamaController.resume(
                            this,
                            active.operationId,
                            selectedModel
                    ));
                } else if (active.kind == OperationKind.AGENT_TURN
                        || active.kind == OperationKind.COMPACT_SESSION) {
                    turnPhase = TurnPhase.RESUMED;
                    setInferenceActive(true, TurnPhase.RESUMED.progressLabel(uiLanguage, null));
                }
            }
        }
        if (savedInstanceState == null) focusFromNotification(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        focusFromNotification(intent);
    }

    // The foreground service has a single notification for the current session. An intent
    // can select the console, but can never grant access, choose a session or replay a prompt.
    private void focusFromNotification(Intent intent) {
        if (intent == null || !NativeLlamaService.ACTION_OPEN_TASK.equals(intent.getAction())
                || !prefs.consentGranted()) return;
        String task = intent.getStringExtra(NativeLlamaService.EXTRA_TASK_ID);
        OperationId active = operations.activeOperationId();
        if (task != null && !task.isBlank() && (active == null || !task.equals(active.toString()))) return;
        focusComposerOnWindowFocus = false;
        onTabSelected(TabBarView.TAB_CONSOLE);
        deck.focusCurrentEvent();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putInt("visible_tab", deck.activeTab());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        idleCompaction.refresh();
        NativeLlamaService.backgroundHint(this, false);
        CommandEvents.addListener(this);
        main.post(heartbeat);
        deck.clearTelemetryHistory();
        RuntimeTelemetry.get(this).observe(telemetryObserver);
        main.post(startupProbeRetry);
        scheduleComposerWarmup();
        startRpcPolling();
    }

    @Override
    protected void onResume() {
        super.onResume();
        termuxEnvironment = termux.inspectEnvironment();
        for (OperationRecord record : operations.unconsumedResults()) {
            if (record.result != null) handleCommandResult(record.result, true);
        }
        android.content.SharedPreferences nativeState =
                getSharedPreferences("native_llama_service", MODE_PRIVATE);
        if (nativeState.getBoolean("idle_stop", false)) {
            nativeState.edit().remove("idle_stop").apply();
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Ядро остановлено из-за простоя. Таймер можно изменить в разделе «Ядро».",
                    "The core stopped on the idle timeout (configured in CORE)."
            ));
        }
        consumeMemoryStop();
        refreshUi();
    }

    private void consumeMemoryStop() {
        android.content.SharedPreferences nativeState = getSharedPreferences("native_llama_service", MODE_PRIVATE);
        if (nativeState.getBoolean("memory_stop", false)) {
            nativeState.edit().remove("memory_stop").apply();
            serverReady = false;
            bridgeReady = false;
            bridgeConnected = false;
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Из-за нехватки памяти остановлено неактивное ядро. Сессия сохранена.",
                    "Low memory stopped the idle core. Your session was saved."
            ));
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        MemoryPressurePolicy.Action action = MemoryPressurePolicy.decide(
                level, serverReady, inferenceActive
        );
        if (action == MemoryPressurePolicy.Action.NONE || memoryPressureWarned) return;
        memoryPressureWarned = true;
        lowMemory = true;
        if (action == MemoryPressurePolicy.Action.STOP_IDLE_CORE) {
            serverReady = false;
            bridgeReady = false;
            bridgeConnected = false;
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Критическая нехватка памяти: останавливаю бездействующее LLM-ядро; сессия остаётся на диске.",
                    "Critical memory pressure: stopping the idle LLM core; the session remains on disk."
            ));
        } else {
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Android сообщил критическую нехватку памяти. Текущая задача не прерывается; следующий запуск будет повторно проверен.",
                    "Android reported critical memory pressure. The current task is not interrupted; the next start will be checked again."
            ));
        }
        refreshUi();
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        if (calibration != null) calibration.cancel();
        if (calibrationDialog != null) calibrationDialog.dismiss();
        idleCompaction.cancel();
        NativeLlamaService.backgroundHint(this, true);
        CommandEvents.removeListener(this);
        main.removeCallbacks(heartbeat);
        RuntimeTelemetry.get(this).removeObserver(telemetryObserver);
        main.removeCallbacks(composerWarmup);
        main.removeCallbacks(persistComposerDraft);
        main.removeCallbacks(startupProbeRetry);
        // A tapped Send is already owned by the transcript and operation journal. Persisting the
        // same text as a draft during the brief acknowledgement window could offer a duplicate
        // after process restoration. A definitive rejection releases ownership and saves it.
        pendingComposerDraft = pendingRpcPrompt.isPending() ? "" : deck.prompt();
        prefs.setComposerDraft(pendingComposerDraft);
        transcript.save(deck.entries());
        transcript.flush();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        idleCompaction.interacted();
    }

    @Override
    protected void onDestroy() {
        idleCompaction.cancel();
        if (approvalDialog != null) approvalDialog.dismiss();
        if (recoveryDialog != null) recoveryDialog.dismiss();
        if (contextWarningDialog != null) contextWarningDialog.dismiss();
        cancelWatchdog(null);
        main.removeCallbacks(persistComposerDraft);
        if (rpc != null) rpc.close();
        if (transcript != null) transcript.close();
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_RUN_COMMAND) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            toast(t("Транспорт Termux разрешён", "Termux transport allowed"));
            refreshUi();
        } else {
            FailureCardView.Failure failure = new FailureCardView.Failure(
                    t("Разрешение отозвано", "Permission revoked"),
                    t("Termux больше не пускает", "Termux no longer lets the deck in"),
                    t(
                            "Android не выдал RUN_COMMAND, без которого дека не может запустить ни одной "
                                    + "команды в Termux. Разрешение выдаётся в сведениях о приложении, "
                                    + "в разделе дополнительных разрешений.",
                            "Android did not grant RUN_COMMAND, so the deck cannot run any "
                                    + "command in Termux. The permission is in the app info screen, "
                                    + "under additional permissions."
                    ),
                    true
            );
            failure.recovered(
                    t("сессия и весь диалог сохранены", "session and full conversation saved"),
                    t("файлы в рабочей папке не тронуты", "files in the working folder untouched")
            );
            failure.primary(
                    t("Повторить настройку", "Retry setup"),
                    () -> termux.requestRunPermission(this, REQUEST_RUN_COMMAND)
            );
            failure.secondary(
                    t("Открыть настройки приложения", "Open app settings"),
                    termux::openAppSettings
            );
            deck.addFailure(failure);
            transcript.save(deck.entries());
            refreshUi();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_DIAGNOSTIC_DOCUMENT) {
            writeDiagnosticReport(resultCode, data);
            return;
        }
        if (requestCode == REQUEST_TARKH_PAIR) {
            if (resultCode != RESULT_OK || data == null) return;
            ClipData pair = data.getClipData();
            if (pair == null || pair.getItemCount() != 2) {
                toast(t("Выберите вместе веса M-Compact и qwen4_ple.tarkh",
                        "Select both M-Compact weights and qwen4_ple.tarkh"));
                return;
            }
            ModelSpec candidate = modelCatalog.byId(TarkhFiles.ID).orElse(null);
            if (candidate != null && candidate.isTarkh() && !nativeModels.isInstalled(candidate)) {
                importTarkh(candidate, pair.getItemAt(0).getUri(), pair.getItemAt(1).getUri());
            }
            return;
        }
        if (requestCode != REQUEST_MODEL_DOCUMENT) return;

        String modelId = pendingModelDocumentId;
        pendingModelDocumentId = null;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            toast(t("Выбор GGUF отменён", "GGUF selection cancelled"));
            return;
        }
        ModelSpec model = modelCatalog.byId(modelId).orElse(selectedModel);
        Uri uri = data.getData();
        ModelDownloadManager.AttachResult attached;
        try {
            getContentResolver().takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            );
            attached = modelDownloads.attachExternalDocument(model, uri);
        } catch (RuntimeException error) {
            reportModelAccessFailure(model, safeException(error));
            return;
        }
        if (!attached.attached() && !heldByAnotherModel(uri)) {
            // A refused pick must not leave a standing read capability on a file the deck will
            // never open.
            modelDownloads.releaseDocument(uri);
        }
        switch (attached.failure) {
            case NONE -> {
                append(ConsoleEntry.Channel.SYSTEM,
                        model.title + t(" · доступ к существующему GGUF восстановлен. "
                                        + "Проверяю размер и SHA‑256.",
                                " · access to the existing GGUF restored. "
                                        + "Checking size and SHA‑256."));
                verifyModel(model);
            }
            case SIZE_MISMATCH -> reportModelSizeMismatch(model, attached.actualBytes);
            case UNREADABLE -> reportModelAccessFailure(
                    model, t(
                            "Android не сообщил размер выбранного файла",
                            "Android did not report the selected file's size"
                    )
            );
            case NOT_A_DOCUMENT -> reportModelAccessFailure(
                    model, t("Android не выдал document URI", "Android did not return a document URI")
            );
        }
    }

    @Override
    public void onSend(String prompt, boolean planRequested) {
        if (prompt.getBytes(StandardCharsets.UTF_8).length > 64 * 1024) {
            toast(t("Промпт больше лимита 64 KiB", "Prompt exceeds the 64 KiB limit"));
            return;
        }
        if (planRequested && !canRequestPlan()) {
            toast(t(
                    "План доступен только в режиме Агент с правом на изменения",
                    "Plan is available only in Agent mode with a writable profile"
            ));
            return;
        }
        if (!canRunAgent()) {
            // A prompt typed at a cold core is the clearest possible request to start it.
            if (StartupPolicy.queuesUntilReady(false, canWarmCore(), queuedPrompt != null)) {
                if (!prefs.setQueuedPrompt(prompt, planRequested)) {
                    toast(t(
                            "Не удалось надёжно сохранить запрос",
                            "Could not safely save the prompt"
                    ));
                    return;
                }
                queuedPrompt = prompt;
                queuedPromptPlanRequested = planRequested;
                queuedWarmAttempts = 0;
                deck.acknowledgePrompt(prompt);
                pendingComposerDraft = "";
                prefs.setComposerDraft("");
                deck.setQueueCount(1);
                append(ConsoleEntry.Channel.USER, displayedPrompt(prompt, planRequested));
                append(ConsoleEntry.Channel.SYSTEM, t(
                        "Прогреваю ядро и отправлю запрос, как только Pi ответит.",
                        "Warming the core; the prompt goes out as soon as Pi answers."
                ));
                warmCore();
                refreshUi();
                return;
            }
            refreshUi();
            toast(canWarmCore()
                    ? t("В очереди уже есть промпт", "A prompt is already queued")
                    : t(
                            "Сначала завершите boot sequence",
                            "Complete the boot sequence first"
                    ));
            return;
        }
        if (busy || pacingWait) {
            // The field stays live during a turn, so a second prompt waits rather than bouncing.
            if (queuedPrompt != null) {
                toast(t(
                        "В очереди уже есть промпт",
                        "A prompt is already queued"
                ));
                return;
            }
            if (!prefs.setQueuedPrompt(prompt, planRequested)) {
                toast(t(
                        "Не удалось надёжно сохранить запрос",
                        "Could not safely save the prompt"
                ));
                return;
            }
            queuedPrompt = prompt;
            queuedPromptPlanRequested = planRequested;
            queuedWarmAttempts = 0;
            deck.acknowledgePrompt(prompt);
            pendingComposerDraft = "";
            prefs.setComposerDraft("");
            deck.setQueueCount(1);
            append(ConsoleEntry.Channel.USER, displayedPrompt(prompt, planRequested));
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Отправлю, как только текущая задача закончится.",
                    "I will send it as soon as the current task finishes."
            ));
            return;
        }

        if (needsLargeContextChoice()) {
            showLargeContextChoice(prompt, planRequested);
            return;
        }
        sendPromptNow(prompt, planRequested);
    }

    private void sendPromptNow(String prompt, boolean planRequested) {
        append(ConsoleEntry.Channel.USER, displayedPrompt(prompt, planRequested));
        warnIfHot();
        paceThermalThenRun(() -> dispatchRpcTurn(prompt, planRequested));
    }

    private boolean canRequestPlan() {
        return agentMode == AgentMode.AGENT && accessProfile != AccessProfile.READ_ONLY;
    }

    private String displayedPrompt(String prompt, boolean planRequested) {
        return planRequested ? "PLAN // " + prompt : prompt;
    }

    /**
     * The core's whole honesty surface (READY, idle stop, «фон: медленно») lives in its
     * foreground notification, which Android 13+ hides until the user grants
     * POST_NOTIFICATIONS. Asked once per process, at the moment the user starts the core —
     * the same moment the notification first matters.
     */
    private void requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < 33 || notificationPermissionRequested) return;
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        notificationPermissionRequested = true;
        requestPermissions(
                new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 8202
        );
    }

    /**
     * When pacing is on and the clock is measurably cut, wait up to 60 s in 5 s
     * steps for recovery to >=95% before running the dispatch. The wait is
     * visible in the console and always bounded; any read failure dispatches now.
     */
    private void paceThermalThenRun(Runnable dispatch) {
        Float now = ThermalHeadroom.read();
        if (!ThermalHeadroom.shouldPace(now, prefs.thermalPacing(), currentThermalStatus())) {
            dispatch.run();
            return;
        }
        pacingWait = true;
        append(ConsoleEntry.Channel.SYSTEM, t(
                "Передышка: жду восстановления частоты (сейчас "
                        + Math.round(now * 100) + "%), максимум 60 с…",
                "Cooldown wait: letting the clock recover (now "
                        + Math.round(now * 100) + "%), up to 60 s…"
        ));
        paceThermalPoll(dispatch, android.os.SystemClock.uptimeMillis() + 60_000L);
    }

    private void paceThermalPoll(Runnable dispatch, long deadlineUptimeMs) {
        Float headroom = ThermalHeadroom.read();
        boolean recovered = ThermalHeadroom.recovered(headroom, currentThermalStatus());
        if (recovered || android.os.SystemClock.uptimeMillis() >= deadlineUptimeMs) {
            pacingWait = false;
            dispatch.run();
            return;
        }
        main.postDelayed(() -> paceThermalPoll(dispatch, deadlineUptimeMs), 5_000L);
    }

    private void showLargeContextChoice(String prompt, boolean planRequested) {
        if (contextWarningDialog != null) contextWarningDialog.dismiss();
        contextWarningDialog = new AlertDialog.Builder(this)
                .setTitle(t("Большая сессия · ", "Large session · ")
                        + contextUsage.percent + "%")
                .setMessage(t("Подготовка истории займёт ", "Preparing the history will take ")
                        + contextDelayHint()
                        + t(
                                ". Можно сначала сжать историю или начать чистую сессию. "
                                        + "Ваш текст останется в поле до подтверждения отправки.",
                                ". You can compact the history first or start a clean session. "
                                        + "Your text will remain in the field until you confirm sending."
                        ))
                .setPositiveButton(t(
                        "Сжать сначала", "Compact first"
                ), (dialog, which) -> {
                    pendingPromptAfterCompaction = prompt;
                    pendingPlanAfterCompaction = planRequested;
                    deck.setComposerDispatchPending(true);
                    compactSession();
                })
                .setNeutralButton(t("Новая сессия", "New session"), (dialog, which) -> {
                    pendingPromptAfterNewSession = prompt;
                    pendingPlanAfterNewSession = planRequested;
                    deck.setComposerDispatchPending(true);
                    newSession();
                })
                .setNegativeButton(t("Продолжить", "Continue"),
                        (dialog, which) -> sendPromptNow(prompt, planRequested))
                .create();
        contextWarningDialog.setOnDismissListener(dialog -> contextWarningDialog = null);
        contextWarningDialog.show();
        DeckDialogs.apply(contextWarningDialog, deck.style());
    }

    /**
     * A queued prompt is already visible in the transcript and no longer lives in the composer.
     * Keep it in the queue while the user chooses how much history to replay, then let the normal
     * completion path drain it after a compaction or a new session. Continuing consumes it exactly
     * once without appending a duplicate user entry.
     */
    private void showQueuedLargeContextChoice() {
        if (contextWarningDialog != null) return;
        String usageLabel = contextUsage != null && contextUsage.known()
                ? contextUsage.percent + "%"
                : t("размер неизвестен", "size unknown");
        contextWarningDialog = new AlertDialog.Builder(this)
                .setTitle(t("Большая сессия в очереди · ", "Large queued session · ")
                        + usageLabel)
                .setMessage(t(
                        "Ядро готово, но подготовка истории займёт ",
                        "The core is ready, but preparing the history will take "
                ) + contextDelayHint() + t(
                        ". Запрос уже сохранён в очереди: можно сначала сжать историю, "
                                + "начать чистую сессию или отправить его с полной историей.",
                        ". The prompt is already safe in the queue: you can compact the history, "
                                + "start a clean session, or send it with the full history."
                ))
                .setPositiveButton(t("Сжать сначала", "Compact first"), (dialog, which) -> {
                    compactSession();
                    retryQueuedPromptIfIdle();
                })
                .setNeutralButton(t(
                        "Новая сессия · быстрее всего", "New session · fastest"
                ), (dialog, which) -> {
                    newSession();
                    retryQueuedPromptIfIdle();
                })
                .setNegativeButton(t("Продолжить", "Continue"),
                        (dialog, which) -> dispatchQueuedPromptNow())
                // Cancelling would strand text that has already left the composer.
                .setCancelable(false)
                .create();
        contextWarningDialog.setOnDismissListener(dialog -> contextWarningDialog = null);
        contextWarningDialog.show();
        DeckDialogs.apply(contextWarningDialog, deck.style());
    }

    private boolean needsLargeContextChoice() {
        return contextUsage != null && contextUsage.shouldCompactSoon();
    }

    private boolean needsQueuedContextChoice() {
        return StartupPolicy.asksQueuedContextChoice(prefs.hasSession(), contextUsage);
    }

    private void retryQueuedPromptIfIdle() {
        if (!busy) main.post(this::dispatchQueuedPrompt);
    }

    @Override
    public void onCompactSession() {
        compactSession();
    }

    @Override
    public void onNewSessionRequested() {
        newSession();
    }

    @Override
    public void onAgentModeChosen(AgentMode mode) {
        changeAgentMode(mode);
    }

    @Override
    public void onMaximumSpeedChanged(boolean enabled) {
        prefs.setMaximumSpeed(enabled);
        applyScreenSpeedPolicy();
        refreshUi();
    }

    @Override
    public void onAutostartCoreChanged(boolean enabled) {
        prefs.setAutostartCore(enabled);
        append(ConsoleEntry.Channel.SYSTEM, enabled
                ? t(
                        "Ядро будет грузиться при открытии деки.",
                        "The core will load when the deck opens."
                )
                : t(
                        "Ядро будет грузиться по первому запросу или по кнопке.",
                        "The core will load on the first prompt or on demand."
                ));
        // Turning it on while looking at a cold deck means it should be warm now, not next launch.
        if (enabled) warmCore();
        refreshUi();
    }

    @Override
    public void onThermalPacingChanged(boolean enabled) {
        prefs.setThermalPacing(enabled);
        append(ConsoleEntry.Channel.SYSTEM, enabled
                ? t(
                        "Перед отправкой на перегретом телефоне дека подождёт восстановления частоты (до 60 с).",
                        "On a hot phone the deck will wait for the clock to recover (up to 60 s) before dispatching."
                )
                : t(
                        "Запросы уходят сразу, даже на троттлинге.",
                        "Prompts dispatch immediately, even while throttled."
                ));
        refreshUi();
    }

    @Override
    public void onCoreIdleTimeoutChanged(long minutes) {
        prefs.setCoreIdleTimeoutMinutes(minutes);
        append(ConsoleEntry.Channel.SYSTEM, minutes == IdleShutdown.ADAPTIVE
                ? t(
                        "Умный таймаут: 10 мин для малого контекста, 30 мин после заполнения 40%.",
                        "Smart timeout: 10 min for a small context, 30 min after it reaches 40%."
                )
                : minutes == IdleShutdown.NEVER
                ? t(
                        "Ядро будет жить до ручной остановки.",
                        "The core will live until stopped by hand."
                )
                : t(
                        "Ядро будет останавливаться после " + minutes + " мин без запросов.",
                        "The core will stop after " + minutes + " min of idleness."
                ));
        NativeLlamaService.rearmIdleTimer(this);
        refreshUi();
    }

    @Override
    public void onTarkhContextChanged(int tokens) {
        if (!selectedModel.isTarkh() || (tokens != 0 && !TarkhFiles.supportsContext(tokens))) return;
        if (busy || verifying || inferenceActive || contextCompacting || queuedPrompt != null
                || pendingPromptAfterCompaction != null || pendingRpcPrompt.isPending()) {
            toast(t("Дождитесь завершения задачи", "Wait for the current task to finish"));
            return;
        }
        if (tokens == 0 || tokens == selectedModel.recommendedContext) {
            if (tokens == 0) prefs.setTarkhContextAuto(true);
            else prefs.setTarkhContext(tokens);
            refreshUi();
            return;
        }
        NativeLlamaService.Snapshot core = NativeLlamaService.snapshot(this);
        boolean restart = serverReady || (core.isStartingOrReady() && selectedModel.id.equals(core.modelId));
        prefs.setTarkhContext(tokens);
        modelCatalog = modelCatalog.withTarkhContext(tokens);
        selectedModel = modelCatalog.byId(TarkhFiles.ID).orElseThrow();
        serverReady = false;
        bridgeReady = false;
        contextUsage = SessionContextUsage.unknown(tokens);
        smartCompactionAttemptSession = null;
        smartCompactionAttemptTokens = -1L;
        idleCompaction.cancel();
        appendStatus(t("Контекст Qwen4 · ", "Qwen4 context · ") + tokens);
        refreshUi();
        if (restart) startServer();
    }

    @Override
    public void onSmartCompactionChanged(boolean enabled) {
        prefs.setSmartCompaction(enabled);
        append(ConsoleEntry.Channel.SYSTEM, enabled
                ? t(
                        "Умное сжатие будет создавать checkpoint в простое около 55% контекста.",
                        "Smart compaction will create an idle checkpoint near 55% context."
                )
                : t(
                        "Автоматическое сжатие отключено; ручная кнопка остаётся доступна.",
                        "Automatic compaction is off; the manual action remains available."
                ));
        idleCompaction.refresh();
        refreshUi();
    }

    @Override
    public void onComposerIntentChanged(boolean hasText) {
        composerHasText = hasText;
        idleCompaction.refresh();
        main.removeCallbacks(composerWarmup);
        if (!hasText) {
            composerWarmAttempted = false;
            return;
        }
        scheduleComposerWarmup();
    }

    @Override
    public void onComposerDraftChanged(String draft) {
        pendingComposerDraft = draft == null ? "" : draft;
        main.removeCallbacks(persistComposerDraft);
        main.postDelayed(persistComposerDraft, COMPOSER_DRAFT_SAVE_DELAY_MS);
    }

    @Override
    public void onLanguageChosen(UiLanguage language) {
        UiLanguage target = language == null ? UiLanguage.RUSSIAN : language;
        if (target == uiLanguage) return;
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей команды",
                    "Wait for the current command to finish"
            ));
            return;
        }
        transcript.save(deck.entries());
        prefs.setUiLanguage(target);
        uiLanguage = target;
        UiLanguage.setActive(target);
        recreate();
    }

    /** A clock ceiling alone can also reflect battery saver. Report heat only when confirmed. */
    private void warnIfHot() {
        if (thermalWarned) return;
        Float headroom = ThermalHeadroom.read();
        int status = currentThermalStatus();
        if (!ThermalHeadroom.shouldPace(headroom, true, status)) return;
        thermalWarned = true;
        boolean hot = Build.VERSION.SDK_INT >= 29 && status >= PowerManager.THERMAL_STATUS_MODERATE;
        String clock = headroom == null ? "" : t(
                " Лимит частоты одного из кластеров · " + Math.round(headroom * 100) + "%.",
                " One CPU cluster is capped at " + Math.round(headroom * 100) + "%."
        );
        String text = hot
                ? t("Телефон нагрелся. Ответ может занять больше времени.",
                    "The phone is hot. The response may take longer.")
                : t("Android ограничил частоту CPU. Ответ может занять больше времени.",
                    "Android has capped the CPU clock. The response may take longer.");
        deck.addThermalNotice(text + clock);
        transcript.save(deck.entries());
    }

    /** Back from CORE or SESSIONS returns to the conversation instead of closing the deck. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (deck != null && deck.activeTab() != TabBarView.TAB_CONSOLE) {
            onTabSelected(TabBarView.TAB_CONSOLE);
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onStopTurn() {
        abortAgent();
    }

    @Override
    public void onQueuedPromptCancelled() {
        if (queuedPrompt == null || contextWarningDialog != null) return;
        String text = queuedPrompt;
        boolean plan = queuedPromptPlanRequested;
        queuedPrompt = null;
        queuedPromptPlanRequested = false;
        queuedWarmAttempts = 0;
        prefs.clearQueuedPrompt();
        deck.setQueueCount(0);
        // The text goes back to the composer for editing; nothing is sent until Send.
        deck.setPrompt(plan ? "/plan " + text : text);
        toast(t("Запрос убран из очереди", "Removed from the queue"));
        refreshUi();
    }

    /** Work that the Stop control can actually stop. */
    private static boolean isStoppable(OperationRecord active) {
        return active != null && !active.state.isTerminal()
                && (active.kind == OperationKind.AGENT_TURN
                || active.kind == OperationKind.COMPACT_SESSION
                || active.kind == OperationKind.START_SERVER);
    }

    /**
     * The deck has no file viewer, and the file lives inside Termux's private tree, so the honest
     * hand-off is the path on the clipboard and Termux in the foreground.
     */
    @Override
    public void onOpenFile(String path) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("PI//DECK path", path));
        toast(t("Путь скопирован — открываю Termux", "Path copied — opening Termux"));
        openTermux();
    }

    @Override
    public void onTabSelected(int tab) {
        deck.setActiveTab(tab);
        prefs.setActiveTab(tab);
        if (tab == TabBarView.TAB_SESSIONS) listSessions(false);
        refreshUi();
    }

    @Override
    public void onSchemeChosen(String schemeId) {
        switchColorScheme(schemeId);
    }

    @Override
    public void onTextScaleChosen(float scale) {
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей команды",
                    "Wait for the current command to finish"
            ));
            return;
        }
        prefs.setTextScale(DeckStyle.normalizeScale(scale));
        transcript.save(deck.entries());
        recreate();
    }

    @Override
    public void onConsentGranted(boolean askBeforeOverwrite) {
        prefs.setConsentGranted(true);
        prefs.setAskBeforeOverwrite(askBeforeOverwrite);
        append(ConsoleEntry.Channel.SYSTEM, askBeforeOverwrite
                ? t(
                        "Доступ выдан. Спрошу перед изменением файлов, которые агент не создавал сам.",
                        "Access granted. I will ask before changing files the agent did not create."
                )
                : t(
                        "Доступ выдан. Файлы в рабочей папке агент меняет без отдельного вопроса.",
                        "Access granted. The agent may change files in the workspace without another prompt."
                ));
        refreshUi();
    }

    @Override
    public void onAskBeforeOverwriteChanged(boolean askBeforeOverwrite) {
        prefs.setAskBeforeOverwrite(askBeforeOverwrite);
        refreshUi();
    }

    private void editSystemPrompt() {
        if (busy) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return;
        }

        DeckStyle dialogStyle = new DeckStyle(this, palette, textScale);
        int padding = dialogStyle.dp(20);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padding, dialogStyle.dp(6), padding, 0);

        TextView explanation = dialogStyle.bodySecondary(t(
                "«Дополнить» сохраняет встроенные инструкции и инструменты Pi. "
                        + "«Заменить полностью» убирает встроенный системный промпт.",
                "“Append” keeps Pi's built-in instructions and tools. "
                        + "“Replace entirely” removes the built-in system prompt."
        ));
        content.addView(explanation);

        RadioGroup modes = new RadioGroup(this);
        modes.setOrientation(RadioGroup.VERTICAL);
        RadioButton appendMode = new RadioButton(this);
        appendMode.setText(t("Дополнить · рекомендуется", "Append · recommended"));
        appendMode.setTextColor(palette.text);
        RadioButton replaceMode = new RadioButton(this);
        replaceMode.setText(t(
                "Заменить полностью · расширенный режим",
                "Replace entirely · advanced mode"
        ));
        replaceMode.setTextColor(palette.warn);
        modes.addView(appendMode);
        modes.addView(replaceMode);
        LinearLayout.LayoutParams modesLayout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        modesLayout.topMargin = dialogStyle.dp(12);
        content.addView(modes, modesLayout);

        SystemPromptSettings.Mode savedMode = prefs.systemPromptMode();
        (savedMode == SystemPromptSettings.Mode.REPLACE ? replaceMode : appendMode)
                .setChecked(true);

        EditText editor = new EditText(this);
        editor.setText(prefs.systemPrompt());
        editor.setSelection(editor.length());
        editor.setHint(t(
                "Например: отвечай по-русски, сначала проверяй факты…",
                "For example: answer in English, check facts first…"
        ));
        editor.setHintTextColor(palette.muted);
        editor.setTextColor(palette.text);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setSingleLine(false);
        editor.setMinLines(8);
        editor.setMaxLines(16);
        editor.setInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        );
        editor.setPadding(
                dialogStyle.dp(12),
                dialogStyle.dp(11),
                dialogStyle.dp(12),
                dialogStyle.dp(11)
        );
        editor.setBackground(dialogStyle.outlined(
                palette.cardFill, palette.stroke, 7
        ));
        LinearLayout.LayoutParams editorLayout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dialogStyle.dp(220)
        );
        editorLayout.topMargin = dialogStyle.dp(12);
        content.addView(editor, editorLayout);

        TextView counter = dialogStyle.monoTrace("", palette.muted);
        counter.setGravity(Gravity.END);
        LinearLayout.LayoutParams counterLayout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        counterLayout.topMargin = dialogStyle.dp(6);
        content.addView(counter, counterLayout);
        updateSystemPromptCounter(counter, editor.getText().toString());
        editor.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence value, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence value, int start, int before, int count) {
                updateSystemPromptCounter(counter, value.toString());
            }

            @Override
            public void afterTextChanged(Editable value) {
            }
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(t("Системный промпт агента", "Agent system prompt"))
                .setView(content)
                .setNegativeButton(t("Отмена", "Cancel"), null)
                .setNeutralButton(t("По умолчанию", "Default"), null)
                .setPositiveButton(t("Сохранить", "Save"), null)
                .create();
        dialog.setOnShowListener(ignored -> {
            DeckDialogs.apply(dialog, dialogStyle);
            if (dialog.getWindow() != null) {
                dialog.getWindow().setSoftInputMode(
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                );
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                appendMode.setChecked(true);
                editor.setText("");
                editor.requestFocus();
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String normalized;
                try {
                    normalized = SystemPromptSettings.normalize(editor.getText().toString());
                } catch (IllegalArgumentException invalid) {
                    editor.setError(invalid.getMessage());
                    return;
                }
                SystemPromptSettings.Mode mode = replaceMode.isChecked()
                        ? SystemPromptSettings.Mode.REPLACE
                        : SystemPromptSettings.Mode.APPEND;
                String previous = prefs.systemPrompt();
                SystemPromptSettings.Mode previousMode = prefs.systemPromptMode();
                if (previous.equals(normalized)
                        && (normalized.isEmpty() || previousMode == mode)) {
                    dialog.dismiss();
                    toast(t("Системный промпт не изменился", "System prompt unchanged"));
                    return;
                }
                prefs.setSystemPrompt(mode, normalized);
                dialog.dismiss();
                bridgeReady = false;
                bridgeConnected = false;
                bridgeFault = "";
                append(
                        ConsoleEntry.Channel.SYSTEM,
                        normalized.isEmpty()
                                ? t("Восстановлен встроенный системный промпт Pi.",
                                        "Pi's built-in system prompt restored.")
                                : mode == SystemPromptSettings.Mode.APPEND
                                ? t("Дополнение к системному промпту сохранено.",
                                        "System prompt addition saved.")
                                : t("Включена полная замена системного промпта.",
                                        "Full system prompt replacement enabled.")
                );
                refreshUi();
                if (serverReady) main.post(MainActivity.this::startBridge);
            });
        });
        dialog.show();
    }

    private void updateSystemPromptCounter(TextView counter, String value) {
        int bytes = SystemPromptSettings.byteCount(value);
        counter.setText(bytes + " / " + SystemPromptSettings.MAX_BYTES + t(" байт", " bytes"));
        counter.setTextColor(bytes > SystemPromptSettings.MAX_BYTES
                ? palette.errorText
                : palette.muted);
    }

    private void openTermux() {
        if (termux.isInstalled()) termux.openTermux();
        else termux.openTermuxPage();
    }

    /**
     * Routine progress of the core itself (link up, model loaded, bridge ready). It is shown as
     * one replaceable status line, not stored, and never pushes conversation out of the
     * 60-entry transcript.
     */
    private void appendStatus(String text) {
        deck.setStatusNote(text);
    }

    private void clearConsole() {
        deck.clearEntries();
        transcript.save(deck.entries());
    }

    @Override
    public void onCommandResult(CommandResult result) {
        runOnUiThread(() -> handleCommandResult(result, false));
    }

    private void handleCommandResult(CommandResult result, boolean recovered) {
        boolean ownsUi = operations.onResult(result);
        OperationId activeId = operations.activeOperationId();
        boolean control = result.kind == OperationKind.ABORT_AGENT
                || result.kind == OperationKind.RECONCILE;
        if (!ownsUi && !control && !(recovered && activeId == null)) {
            operations.markConsumed(result.operationId);
            return;
        }
        cancelWatchdog(result.operationId);
        switch (result.kind) {
            case PROBE_RUNTIME -> {
                OperationRecord record = operationStore.load(result.operationId);
                boolean startup = record != null && record.request.optBoolean("startup", false);
                int startupAttempt = record == null ? 0 : record.request.optInt("attempt", 0);
                if (result.isSuccess() && RuntimeScripts.isLinkProbeOutput(result.stdout)) {
                    setLinkConfirmed(true);
                    startupProbeInFlight = false;
                    if (startup) {
                        startupProbeAttempts = StartupPolicy.MAX_STARTUP_LINK_PROBES;
                    }
                    boolean wasCoreReady = prefs.isCoreReady();
                    boolean runtimeFound = RuntimeScripts.isReadyProbeOutput(result.stdout);
                    runtimeUpdateAvailable = RuntimeScripts.canUpdateRuntimeFromProbe(result.stdout);
                    prefs.setCoreReady(runtimeFound);
                    JSONObject probe = RuntimeScripts.finalJsonObject(result.stdout);
                    if (probe != null) {
                        rememberRuntimeVersions(probe);
                        JSONObject server = probe.optJSONObject("server");
                        serverReady = server != null
                                && "READY".equals(server.optString("state"))
                                && selectedModel.matchesRuntime(server);
                    }
                    if (!startup) {
                        appendStatus(t("Termux на связи.", "Termux link online."));
                    } else if (wasCoreReady && !runtimeFound && !runtimeUpdateAvailable) {
                        append(ConsoleEntry.Channel.ERROR,
                                t(
                                        "Pi runtime в Termux неполон. Нажмите INSTALL CORE; "
                                                + "загружать GGUF повторно не нужно.",
                                        "The Pi runtime in Termux is incomplete. Tap INSTALL CORE; "
                                                + "the GGUF does not need to be downloaded again."
                                ));
                    }
                    // The probe is the last thing that has to answer before the deck may start
                    // anything by itself, so the launch warm-up hangs off its success.
                    if (startup && (runtimeFound || runtimeUpdateAvailable)) {
                        main.post(this::warmCoreOnLaunch);
                    }
                } else if (startup
                        && StartupPolicy.retriesStartupLinkProbe(startupAttempt)
                        && activityStarted) {
                    // A cold Termux receiver can miss the first IPC round trip. Keep the last
                    // known link fact and the neutral CHECKING card until one bounded retry ends.
                    startupProbeInFlight = true;
                    main.postDelayed(startupProbeRetry, 750L);
                } else {
                    setLinkConfirmed(false);
                    startupProbeInFlight = false;
                    if (startup) {
                        startupProbeAttempts = StartupPolicy.MAX_STARTUP_LINK_PROBES;
                    }
                    if (!startup) {
                        append(ConsoleEntry.Channel.ERROR,
                                t(
                                        "Termux пока не принимает команды.\n",
                                        "Termux is not accepting commands yet.\n"
                                ) + result.usefulError()
                                        + t(
                                                "\n\nВыполните строку из шага LINK вручную в Termux.",
                                                "\n\nRun the command from the LINK step manually in Termux."
                                        ));
                    }
                }
                // warmCoreOnLaunch must enter the queue before a queued prompt retries warming;
                // otherwise both callbacks can start the same multi-step core transition.
                setBusy(false, null);
            }
            case INSTALL_RUNTIME -> {
                setBusy(false, null);
                if (result.isSuccess() && RuntimeScripts.isReadyProbeOutput(result.stdout)) {
                    prefs.setCoreReady(true);
                    rememberInstalledRuntime(result);
                    setLinkConfirmed(true);
                    append(ConsoleEntry.Channel.SYSTEM, t(
                            "Pi runtime развёрнут и проверен.",
                            "The Pi runtime was deployed and verified."
                    ));
                } else {
                    prefs.setCoreReady(false);
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "Установка ядра не завершилась.\n",
                                    "Core installation did not finish.\n"
                            ) + result.usefulError()
                                    + t(
                                            "\n\nМожно повторить: пакетный менеджер Termux продолжит с места остановки.",
                                            "\n\nYou can retry; the Termux package manager will continue where it stopped."
                                    ));
                }
            }
            case INSTALL_MODEL -> {
                setBusy(false, null);
                ModelSpec operationModel = modelForOperation(result.operationId);
                if (runtimeState(result, "READY")) {
                    if (operationModel != null) {
                        prefs.setPrivateModelInstalled(operationModel, true);
                    }
                    if (operationModel != null && operationModel.isTarkh()) {
                        if (nativeModels.isInstalled(operationModel)
                                && operationModel.id.equals(prefs.selectedModelId())) {
                            bridgeReady = false;
                            chooseModel(operationModel);
                            append(ConsoleEntry.Channel.SYSTEM, t(
                                    "Оба файла проверены. Qwen4 выбрана по умолчанию.",
                                    "Both files verified. Qwen4 is now the selected default."));
                        }
                    } else append(ConsoleEntry.Channel.SYSTEM,
                            (operationModel == null ? "GGUF" : operationModel.title)
                                    + t(
                                            " установлена в приватное хранилище PiDeck. "
                                                    + "Shared incoming-файл теперь можно удалить отдельно.",
                                            " was installed in PiDeck's private storage. "
                                                    + "The shared incoming file can now be deleted separately."
                                    ));
                } else {
                    if (operationModel != null) {
                        prefs.setPrivateModelInstalled(operationModel, false);
                    }
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "Не удалось установить модель в приватное хранилище.\n",
                                    "Private model installation did not finish.\n"
                            ) + runtimeError(result));
                }
            }
            case START_SERVER -> {
                ModelSpec operationModel = modelForOperation(result.operationId);
                if (runtimeState(result, "READY")) {
                    serverReady = operationModel != null
                            && operationModel.id.equals(selectedModel.id);
                    appendStatus((operationModel == null ? "GGUF" : operationModel.title)
                            + t(" загружена.", " is loaded."));
                    JSONObject payload = RuntimeScripts.finalJsonObject(result.stdout);
                    boolean alreadyBridged = payload != null
                            && (payload.optBoolean("reconfigured", false)
                                || payload.optBoolean("bridgeReady", false)
                                || payload.has("server"));
                    if (serverReady && alreadyBridged) {
                        bridgeReady = true;
                        bridgeConnected = true;
                        bridgeFault = "";
                        appendStatus(t("Pi готов · ", "Pi is ready · ") + accessProfile.label);
                    } else if (serverReady) {
                        main.post(this::startBridge);
                    }
                } else if (runtimeError(result).contains(NativeLlamaController.LOAD_CANCELLED)) {
                    serverReady = false;
                    append(ConsoleEntry.Channel.SYSTEM, t(
                            "Загрузка модели отменена.", "The model load was cancelled."
                    ));
                    // A queued prompt would otherwise re-ignite the load the user just stopped.
                    onQueuedPromptCancelled();
                } else {
                    serverReady = false;
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "LLM-ядро не запустилось.\n",
                                    "The LLM core did not start.\n"
                            ) + runtimeError(result));
                }
                // The bridge continuation owns the next step. Queue draining is posted by
                // setBusy(false), so enqueue the continuation first to prevent a second ignite.
                setBusy(false, null);
            }
            case START_BRIDGE -> {
                if (runtimeState(result, "READY")) {
                    bridgeReady = true;
                    bridgeConnected = true;
                    bridgeFault = "";
                    appendStatus(t("Pi готов · ", "Pi is ready · ") + accessProfile.label);
                } else {
                    bridgeReady = false;
                    bridgeConnected = false;
                    bridgeFault = runtimeError(result);
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "Pi RPC bridge не запустился.\n",
                                    "The Pi RPC bridge did not start.\n"
                            ) + bridgeFault);
                }
                setBusy(false, null);
            }
            case STOP_BRIDGE -> {
                bridgeReady = false;
                bridgeConnected = false;
                OperationRecord record = operationStore.load(result.operationId);
                boolean stopServerAfter = record != null
                        && record.request.optBoolean("stopServerAfter", false);
                boolean startBridgeAfter = record != null
                        && record.request.optBoolean("startBridgeAfter", false);
                boolean startNativeAfter = record != null
                        && record.request.optBoolean("startNativeAfter", false);
                if (!result.isSuccess()) {
                    append(ConsoleEntry.Channel.ERROR, runtimeError(result));
                } else {
                    bridgeFault = "";
                    if (stopServerAfter) {
                        main.post(this::stopServerRuntime);
                    } else if (startNativeAfter) {
                        main.post(() -> stopServerRuntime(true));
                    } else if (startBridgeAfter) {
                        main.post(this::startBridge);
                    }
                }
                setBusy(false, null);
            }
            case STOP_SERVER -> {
                OperationRecord record = operationStore.load(result.operationId);
                boolean startNativeAfter = record != null
                        && record.request.optBoolean("startNativeAfter", false);
                serverReady = false;
                if (result.isSuccess()) bridgeFault = "";
                append(result.isSuccess() ? ConsoleEntry.Channel.SYSTEM : ConsoleEntry.Channel.ERROR,
                        result.isSuccess()
                                ? t(
                                        "Локальное LLM-ядро остановлено.",
                                        "The local LLM core stopped."
                                )
                                : result.usefulError());
                if (result.isSuccess() && startNativeAfter) {
                    main.post(this::launchNativeServer);
                }
                setBusy(false, null);
            }
            case UPDATE_RUNTIME -> {
                setBusy(false, null);
                boolean runtimeReady = result.isSuccess() && RuntimeScripts.isReadyProbeOutput(result.stdout);
                prefs.setCoreReady(runtimeReady);
                if (runtimeReady) {
                    rememberInstalledRuntime(result);
                    setLinkConfirmed(true);
                }
                append(runtimeReady ? ConsoleEntry.Channel.SYSTEM : ConsoleEntry.Channel.ERROR,
                        runtimeReady
                                ? t(
                                        "Закреплённый Pi/runtime восстановлен и проверен.",
                                        "The pinned Pi/runtime was restored and verified."
                                )
                                : t(
                                        "Обновление Pi не завершилось.\n",
                                        "The Pi update did not finish.\n"
                                ) + runtimeError(result));
                if (runtimeReady) {
                    if (serverReady) main.post(this::startBridge);
                    else if (warmAfterRuntimeUpdate || prefs.autostartCore() || composerHasText || queuedPrompt != null) {
                        main.post(this::warmCore);
                    }
                }
                warmAfterRuntimeUpdate = false;
            }
            case NEW_SESSION -> {
                setBusy(false, null);
                if (result.isSuccess()) {
                    prefs.setHasSession(false);
                    showNewSession();
                } else {
                    append(ConsoleEntry.Channel.ERROR, result.usefulError());
                }
            }
            case LIST_SESSIONS -> {
                setBusy(false, null);
                JSONObject value = RuntimeScripts.finalJsonObject(result.stdout);
                if (runtimeState(result, "READY") && value != null) {
                    sessions = SessionsScreen.mergePage(sessions, value);
                    nextSessionOffset = value.optInt("nextOffset", -1);
                    sessionCount = value.optInt("count", sessions.length());
                    archivedSessionCount = value.optInt("archivedCount", -1);
                    sessionBytes = SessionsScreen.totalBytes(sessions);
                    sessionBytesPartial = sessions.length() < sessionCount;
                    sessionsFault = "";
                } else {
                    sessionsFault = runtimeError(result);
                }
            }
            case ARCHIVE_SESSIONS -> {
                setBusy(false, null);
                JSONObject value = RuntimeScripts.finalJsonObject(result.stdout);
                if (runtimeState(result, "READY") && value != null) {
                    int moved = value.optInt("archivedEntries", 0);
                    append(ConsoleEntry.Channel.SYSTEM, moved == 0
                            ? t("Архивировать нечего: ~/.pideck/sessions пуст.",
                                    "Nothing to archive: ~/.pideck/sessions is empty.")
                            : t("Перенесено в ~/.pideck/session-archive: ",
                                    "Moved to ~/.pideck/session-archive: ")
                            + moved + " " + sessionsLabel(moved) + ".");
                    main.post(() -> listSessions(true));
                } else {
                    append(ConsoleEntry.Channel.ERROR,
                            t("Архивация сессий не завершилась.\n", "Session archiving did not finish.\n")
                                    + runtimeError(result));
                }
            }
            case ARCHIVE_SESSION -> {
                setBusy(false, null);
                if (runtimeState(result, "READY")) {
                    appendStatus(t("Сессия перенесена в ~/.pideck/session-archive.",
                            "The session was moved to ~/.pideck/session-archive."));
                    main.post(() -> listSessions(true));
                } else {
                    append(ConsoleEntry.Channel.ERROR, t(
                            "Сессию не удалось архивировать.\n", "Could not archive the session.\n"
                    ) + runtimeError(result));
                }
            }
            case CLEAR_SESSIONS -> {
                clearingSessionHistory = false;
                if (runtimeState(result, "READY")) {
                    bridgeReady = false;
                    bridgeConnected = false;
                    bridgeFault = "";
                    prefs.clearSessionHistory();
                    planLedger = PlanLedger.empty();
                    deck.setPlanLedger(planLedger);
                    contextUsage = SessionContextUsage.empty(selectedModel.recommendedContext);
                    smartCompactionAttemptSession = null;
                    smartCompactionAttemptTokens = -1L;
                    deck.setGenerationSpeed(null);
                    clearConsole();
                    transcript.flush();
                    sessions = new JSONArray();
                    nextSessionOffset = -1;
                    sessionCount = 0;
                    archivedSessionCount = 0;
                    sessionBytes = 0L;
                    sessionBytesPartial = false;
                    sessionsFault = "";
                    sessionsRequested = true;
                    try {
                        operationStore.clearCompletedHistory(result.operationId);
                        appendStatus(t("История сессий удалена.", "Session history deleted."));
                    } catch (RuntimeException error) {
                        append(ConsoleEntry.Channel.ERROR, t(
                                "Сессии удалены, но журнал операций очистить не удалось: ",
                                "Sessions deleted, but the operation history could not be cleared: "
                        ) + readableException(error));
                    }
                    if (serverReady) main.post(this::startBridge);
                } else {
                    clearedHistoryBridgeInstance = null;
                    append(ConsoleEntry.Channel.ERROR, t(
                            "Очистка не завершилась. Часть истории могла остаться.\n",
                            "Clearing did not finish. Some history may remain.\n"
                    ) + runtimeError(result));
                }
                setBusy(false, null);
            }
            case ABORT_AGENT -> {
                if (result.isSuccess()) {
                    appendStatus(t("Остановка принята.", "Stop accepted."));
                } else {
                    append(ConsoleEntry.Channel.ERROR, runtimeError(result));
                }
            }
            case AGENT_TURN -> handleAgentResult(result);
            default -> {
                setBusy(false, null);
                if (!result.isSuccess()) append(ConsoleEntry.Channel.ERROR, result.usefulError());
            }
        }
        operations.markConsumed(result.operationId);
        refreshUi();
    }

    private void handleAgentResult(CommandResult result) {
        if (!result.isSuccess() && missingPiExecutable(result)) {
            setBusy(false, null);
            prefs.setCoreReady(false);
            setLinkConfirmed(true);
            serverReady = false;
            append(ConsoleEntry.Channel.ERROR,
                    t("Pi CLI отсутствует в Termux. Нажмите INSTALL CORE; "
                                    + "модель уже загружена и повторно скачиваться не будет.",
                            "Pi CLI is missing in Termux. Tap INSTALL CORE; "
                                    + "the model is already downloaded and will not be fetched again."));
            return;
        }

        setBusy(false, null);
        if (result.isSuccess()) {
            prefs.setHasSession(true);
            PiJsonOutput.Parsed parsed = PiJsonOutput.parse(result.stdout);
            for (PiJsonOutput.Trace trace : parsed.traces) {
                if (trace.verb.isEmpty()) {
                    append(
                            trace.error ? ConsoleEntry.Channel.ERROR : ConsoleEntry.Channel.TOOL,
                            trace.text
                    );
                    continue;
                }
                deck.addTrace(
                        traceVerb(trace.verb),
                        traceArgument(trace.argument),
                        trace.error ? t("ошибка", "error") : t("готово", "done")
                );
            }
            transcript.save(deck.entries());
            String answer = parsed.answer;
            if (answer.isBlank() && !parsed.recognized) answer = clean(result.stdout).trim();
            if (answer.isBlank()) answer = clean(result.stderr).trim();
            if (answer.isBlank()) answer = t(
                    "Задача завершена без текстового ответа.",
                    "The task finished without a text answer."
            );
            append(ConsoleEntry.Channel.AGENT, answer);
        } else {
            append(ConsoleEntry.Channel.ERROR,
                    t("Pi прервал задачу.\n", "Pi stopped the task.\n") + clean(result.usefulError()));
        }
    }

    /**
     * The single fact the header carries. Order matters: a turn in flight outranks a healthy
     * core, and a question to the user outranks the turn that asked it.
     */
    private DeckView.CoreStatus coreStatus() {
        if (currentApprovalId != null) return DeckView.CoreStatus.AWAITING_USER;
        if (busy) return DeckView.CoreStatus.BUSY;
        if (serverReady && bridgeReady && bridgeConnected) return DeckView.CoreStatus.READY;
        if (verifying || modelDownloads.state(selectedModel).isActive()) {
            return DeckView.CoreStatus.STARTING;
        }
        if (!bridgeFault.isBlank() || !verificationFault.isBlank()) {
            return DeckView.CoreStatus.FAILED;
        }
        return DeckView.CoreStatus.SLEEPING;
    }

    private void refreshUi() {
        boolean installed = termuxEnvironment.installed;
        boolean permission = termux.hasRunPermission();
        boolean core = prefs.isCoreReady();
        boolean privateReady = nativeModels.isInstalled(selectedModel);
        // The incoming download only shapes the setup card until the private copy exists. Once it
        // does, skipping it keeps DownloadManager IPC and file stats off every heartbeat that runs
        // during inference; the CORE tab still renders full download state for every model.
        ModelDownloadManager.State modelState = privateReady
                ? null : modelDownloads.state(selectedModel);
        boolean incomingAvailable = modelState != null
                && ModelDownloadManager.isDownloaded(modelState);
        boolean verified = prefs.isModelVerified(selectedModel);

        deck.setModelLabel(selectedModel.title, agentMode.label(uiLanguage));
        DeckView.CoreStatus status = coreStatus();
        deck.setCoreStatus(
                status,
                status == DeckView.CoreStatus.READY
                        ? t("Готово отвечать", "Ready")
                        : status == DeckView.CoreStatus.BUSY ? busyPhase : null
        );
        deck.setQueueCount(queuedPrompt == null ? 0 : 1);
        boolean canRunNow = canRunAgent();
        boolean canWarmNow = canWarmCore();
        deck.setComposerAvailability(
                canRunNow || canWarmNow,
                !canRunNow && canWarmNow
        );
        deck.setPlanAvailable(canRequestPlan());
        deck.setPlanLedger(planLedger);
        deck.setContextUsage(
                contextUsage,
                bridgeReady && !busy && prefs.hasSession(),
                contextCompacting
        );
        if (deck.activeTab() == TabBarView.TAB_CORE) renderCoreRoot();
        if (deck.activeTab() == TabBarView.TAB_SESSIONS) renderSessionsRoot();

        // Consent sits between a working Termux link and the first run, and it never covers a
        // boot step the user still has to fix — if the link breaks, the boot panel wins.
        deck.setConsentVisible(
                termuxEnvironment.canRunCommands()
                        && permission
                        && linkConfirmed
                        && !prefs.consentGranted()
        );

        if (!supportsArm64()) {
            deck.setBootState(
                    t("Проверка устройства", "Device check"),
                    t("Нужен телефон с ARM64", "ARM64 phone required"),
                    t(
                            "Встроенный llama.cpp b13159 содержит проверенные Arm CPU-варианты. "
                                    + "На устройстве без arm64-v8a локальная GGUF-модель не запускается.",
                            "The bundled llama.cpp b13159 contains verified Arm CPU variants. "
                                    + "A local GGUF model cannot run without arm64-v8a."
                    ),
                    null, null,
                    null, null
            );
            return;
        }
        if (!installed) {
            deck.setBootState(
                    t("Настройка · этап 1", "Setup · step 1"),
                    t("Установите Termux", "Install Termux"),
                    t(
                            "Нужна версия из F-Droid. Она станет защищённым runtime-контуром для настоящего Pi, Python и shell.",
                            "Install the F-Droid build. It provides the runtime environment "
                                    + "for real Pi, Python, and shell commands."
                    ),
                    t("Открыть F-Droid", "Open F-Droid"), termux::openTermuxPage,
                    null, null
            );
            return;
        }
        if (!termuxEnvironment.versionSupported) {
            deck.setBootState(
                    t("Проверка устройства", "Device check"),
                    t("Обновите Termux", "Update Termux"),
                    t("Обнаружена версия ", "Detected version ")
                            + termuxEnvironment.version
                            + t(
                                    "; требуется 0.118.0 или новее из F-Droid.",
                                    "; version 0.118.0 or newer from F-Droid is required."
                            ),
                    t("Открыть F-Droid", "Open F-Droid"), termux::openTermuxPage,
                    null, null
            );
            return;
        }
        if (termuxEnvironment.source == TermuxEnvironment.Source.UNKNOWN) {
            String signer = termuxEnvironment.signerSha256;
            String prefix = signer.isBlank()
                    ? t("не читается", "unavailable")
                    : signer.substring(0, 12) + "…";
            deck.setBootState(
                    t("Проверка устройства", "Device check"),
                    t("Неизвестная подпись", "Unknown signature"),
                    t(
                            "PI//DECK не передаст RUN_COMMAND неизвестной сборке Termux. ",
                            "PI//DECK will not send RUN_COMMAND to an unknown Termux build. "
                    ) + "SHA-256 signer: " + prefix
                            + t(
                                    ". Установите совместимую F-Droid-сборку.",
                                    ". Install a compatible F-Droid build."
                            ),
                    t("Открыть F-Droid", "Open F-Droid"), termux::openTermuxPage,
                    null, null
            );
            return;
        }
        if (!permission) {
            deck.setBootState(
                    t("Настройка · этап 2", "Setup · step 2"),
                    t("Разрешите канал управления", "Allow control channel"),
                    t(
                            "PI//DECK просит только специальное разрешение Termux RUN_COMMAND. Оно позволяет запускать команды внутри Termux, не давая APK root-доступ.",
                            "PI//DECK requests only Termux's dedicated RUN_COMMAND permission. "
                                    + "It can run commands inside Termux without granting root to the APK."
                    ),
                    t("Разрешить", "Grant link"),
                    () -> termux.requestRunPermission(this, REQUEST_RUN_COMMAND),
                    t("Настройки", "App settings"), termux::openAppSettings
            );
            return;
        }
        if (!linkConfirmed && startupProbeInFlight) {
            deck.setBootState(
                    t("Настройка · этап 3", "Setup · step 3"),
                    t("Проверяю связь с Termux", "Checking Termux link"),
                    t(
                            "Проверяю RUN_COMMAND и состояние Pi runtime. Обычно это занимает несколько секунд; никаких данных или настроек сейчас не меняется.",
                            "Checking RUN_COMMAND and the Pi runtime state. This normally takes a few seconds; no data or settings are changed."
                    ),
                    null, null,
                    null, null
            );
            return;
        }
        if (!linkConfirmed) {
            deck.setBootState(
                    t("Настройка · этап 3", "Setup · step 3"),
                    t("Подключите Termux", "Connect Termux"),
                    t(
                            "Нажмите COPY + OPEN, вставьте строку в Termux и выполните её. Появится системный запрос доступа к файлам. Затем вернитесь и нажмите TEST LINK.",
                            "Tap COPY + OPEN, paste the command into Termux, and run it. "
                                    + "Accept the system storage request, return here, and tap TEST LINK."
                    ),
                    t("Копировать и открыть", "Copy + open"), this::copyHandshakeAndOpen,
                    t("Проверить", "Test link"), this::probeTermux
            );
            return;
        }
        // Boot does not continue past the access decision.
        if (!prefs.consentGranted()) return;
        if (!core) {
            deck.setBootState(
                    t("Настройка · этап 4", "Setup · step 4"),
                    t("Установить Pi Core", "Install Pi Core"),
                    t(
                            "Один раз установим Node.js, Python, git и официальный Pi coding agent. Встроенный llama.cpp уже находится внутри APK.",
                            "This one-time step installs Node.js, Python, git, and the official "
                                    + "Pi coding agent. The bundled llama.cpp is already inside the APK."
                    ),
                    t("Установить", "Install core"), this::installCore,
                    t("Проверить связь", "Test link"), this::probeTermux
            );
            return;
        }
        if (modelSelectionRequired) {
            ModelSpec suggestion = modelCatalog.fittingRecommendation(availableRam, lowMemory, freeStorage).orElse(null);
            deck.setBootState(
                    t("Настройка · этап 5", "Setup · step 5"),
                    t("Выберите профиль модели", "Select a model profile"),
                    suggestion == null
                            ? t("Для новой установки сейчас мало свободной ОЗУ или места на устройстве.",
                                "Too little memory or storage for a fresh installation right now.")
                            : t("По памяти и месту подходит ", "Fits current memory and storage · ") + suggestion.title,
                    t("Выбрать модель", "Choose model"), this::openCoreRoot,
                    null, null
            );
            return;
        }
        if (!engineWarning(selectedModel).isEmpty()) {
            deck.setBootState(t("Совместимость", "Compatibility"), selectedModel.title,
                    engineWarning(selectedModel), t("Выбрать модель", "Choose model"),
                    this::openCoreRoot, null, null);
            return;
        }
        if (!privateReady && !incomingAvailable) {
            String body;
            String primaryLabel;
            Runnable primary;
            if (modelState.isActive()) {
                body = selectedModel.title + " · " + selectedModel.humanSize()
                        + "\nHugging Face download: " + modelState.percent() + "%"
                        + " (" + humanBytes(modelState.downloadedBytes) + " / "
                        + humanBytes(modelState.totalBytes) + ")";
                primaryLabel = t("Модели", "Models");
                primary = this::openCoreRoot;
            } else if (modelState.phase == ModelDownloadManager.Phase.FAILED) {
                body = t("Загрузка остановилась: ", "Download stopped: ")
                        + downloadFailureLabel(modelState.reason)
                        + t(
                                ". Неполный файл можно безопасно заменить.",
                                ". The incomplete file can be replaced safely."
                        );
                primaryLabel = t("Повторить", "Retry");
                primary = () -> confirmDownload(selectedModel);
            } else {
                body = t("Для этого телефона выбран ", "Selected for this phone: ")
                        + selectedModel.title + " " + selectedModel.humanSize() + ". "
                        + modelNote(selectedModel)
                        + t(
                                "\nWi‑Fi рекомендован; модель загружается напрямую с Hugging Face.",
                                "\nWi-Fi is recommended; the model downloads directly from Hugging Face."
                        );
                primaryLabel = t("Скачать ", "Download ") + selectedModel.tier;
                primary = () -> confirmDownload(selectedModel);
            }
            deck.setBootState(
                    t("Настройка · этап 5", "Setup · step 5"),
                    t("Загрузить модель", "Download local model"),
                    body,
                    primaryLabel, primary,
                    t("Выбрать", "Choose"), this::openCoreRoot
            );
            return;
        }
        if (!privateReady && !verified) {
            if (!verifying && verificationFault.isBlank()) verifyModel(selectedModel);
            String body = verificationFault.isBlank()
                    ? t(
                            "Сверяем SHA‑256 большого GGUF-файла: ",
                            "Checking the large GGUF file's SHA-256: "
                    ) + verificationPercent
                    + t(
                            "%. Это защищает от обрыва или подмены загрузки.",
                            "%. This detects interrupted or substituted downloads."
                    )
                    : t("Проверка не пройдена: ", "Verification failed: ")
                    + verificationFault
                    + t(
                            "\nФайл можно безопасно загрузить заново.",
                            "\nThe file can be downloaded again safely."
                    );
            deck.setBootState(
                    t("Настройка · этап 6", "Setup · step 6"),
                    t("Проверка целостности", "Integrity check"),
                    body,
                    verificationFault.isBlank()
                            ? t("Проверяю…", "Verifying…")
                            : t("Скачать заново", "Re-download"),
                    verificationFault.isBlank()
                            ? this::openCoreRoot
                            : () -> confirmDownload(selectedModel),
                    verificationFault.isBlank() ? null : t("Модели", "Models"),
                    verificationFault.isBlank() ? null : this::openCoreRoot
            );
            return;
        }
        if (!privateReady) {
            deck.setBootState(
                    t("Настройка · этап 7", "Setup · step 7"),
                    t("Установить локальную GGUF", "Install private GGUF"),
                    t(
                            "Android SHA-256 пройден. PiDeck повторно проверит hash во время копирования, "
                                    + "выполнит fsync и atomic rename в приватный model store.",
                            "Android SHA-256 passed. PiDeck will verify the hash again while copying, "
                                    + "then fsync and atomically rename it into the private model store."
                    ),
                    busy
                            ? t("Устанавливаю…", "Installing…")
                            : t("Установить", "Install private"),
                    busy ? this::openCoreRoot : () -> installPrivateModel(selectedModel),
                    t("Модели", "Models"), this::openCoreRoot
            );
            return;
        }
        if (!bridgeFault.isBlank() && !busy) {
            deck.setBootState(
                    t("Подключение", "Connection"),
                    t("Восстановить связь", "Restore connection"),
                    bridgeFault,
                    t("Повторить", "Retry"), this::warmCore,
                    t("Настройки", "Settings"), this::openCoreRoot
            );
            return;
        }
        deck.hideBootPanel();
    }

    private long heartbeatDelay() {
        // Nothing but the health probe changes once the core is live, so back the polling off.
        return busy || verifying || !serverReady ? 1_250L : 3_500L;
    }

    /**
     * Termux can be killed by Android, or refuse the intent silently, and then no result ever
     * arrives. Without this the deck stays in its busy state forever with the input disabled.
     */
    private void armWatchdog(OperationId operationId, OperationKind kind) {
        stallState = new StallWatchdog(operationId, kind, System.currentTimeMillis());
        scheduleWatchdogCheck();
    }

    private void armRestoredWatchdog(OperationRecord operation) {
        stallState = new StallWatchdog(
                operation.operationId,
                operation.kind,
                operation.createdAtMs,
                System.currentTimeMillis()
        );
        scheduleWatchdogCheck();
    }

    private void scheduleWatchdogCheck() {
        if (watchdog != null) main.removeCallbacks(watchdog);
        watchdog = null;
        if (stallState == null) return;
        StallWatchdog armed = stallState;
        watchdog = () -> {
            watchdog = null;
            if (stallState != armed) return;
            OperationId operationId = armed.operationId();
            if (!busy || !operationId.equals(operations.activeOperationId())) {
                if (stallState == armed) stallState = null;
                return;
            }
            long now = System.currentTimeMillis();
            StallWatchdog.Verdict verdict = armed.verdict(now);
            if (verdict == StallWatchdog.Verdict.WAIT) {
                scheduleWatchdogCheck();
                return;
            }
            long silent = armed.silentForMs(now);
            stallState = null;
            operations.timeout(operationId);
            setBusy(true, t("Ответа нет", "No response"));
            reportWatchdog(operationId, armed.kind(), silent, verdict);
            if (armed.kind() == OperationKind.AGENT_TURN
                    || armed.kind() == OperationKind.NEW_SESSION
                    || armed.kind() == OperationKind.COMPACT_SESSION) {
                io.execute(() -> {
                    try {
                        JSONObject state = rpc.state();
                        runOnUiThread(() -> handleBridgeState(state));
                    } catch (Exception error) {
                        runOnUiThread(() -> bridgeFault = safeException(error));
                    }
                });
            }
        };
        // Verdicts are timestamped with System.currentTimeMillis(), but postDelayed runs on the
        // uptime clock, so a process freeze can make this fire early or late relative to the
        // deadline. WAIT reschedules against the wall clock; a spurious early fire just re-checks
        // the verdict, so drift only ever reconciles fail-closed.
        main.postDelayed(
                watchdog,
                Math.max(1_000L, armed.nextCheckDelayMs(System.currentTimeMillis()))
        );
    }

    /**
     * A silent Termux is the deck's most common failure, and the honest report is that the result
     * is unknown — so the card offers both readings: wait longer, or stop and take the loss.
     */
    private void reportWatchdog(
            OperationId operationId,
            OperationKind kind,
            long waited,
            StallWatchdog.Verdict verdict
    ) {
        String description = verdict == StallWatchdog.Verdict.EXPIRED
                ? t("Операция идёт дольше общего предела ",
                        "The operation has run past the overall limit of ")
                        + (kind.timeoutMs() / 60_000L)
                        + t(" мин. "
                                + "Так бывает, когда Android выгружает Termux ради экономии батареи. Часть "
                                + "изменений могла быть уже применена — проверьте рабочую папку перед повтором.",
                        " min. "
                                + "This happens when Android unloads Termux to save battery. Some "
                                + "changes may already be applied — check the working folder before retrying.")
                : t("Событий не было ", "No events for ")
                        + Math.max(1L, waited / 60_000L)
                        + t(" мин. Так бывает, когда Android "
                                + "выгружает его ради экономии батареи. Часть изменений могла быть уже "
                                + "применена — проверьте рабочую папку перед повтором.",
                        " min. This happens when Android "
                                + "unloads Termux to save battery. Some changes may already be "
                                + "applied — check the working folder before retrying.");
        FailureCardView.Failure failure = new FailureCardView.Failure(
                t("Связь потеряна", "Connection lost"),
                t("Команда идёт слишком долго", "The command is taking too long"),
                description,
                false
        );
        failure.recovered(
                t("вывод, который уже пришёл, сохранён", "output received so far saved"),
                t("сессия и весь диалог сохранены", "session and full conversation saved"),
                t("запрос не повторялся автоматически", "request not retried automatically")
        );
        failure.primary(t("Ждать ещё", "Keep waiting"), () -> {
            appendStatus(t("Жду ещё; операция ", "Still waiting; operation ") + operationId + ".");
            armWatchdog(operationId, kind);
        });
        if (kind == OperationKind.AGENT_TURN) {
            failure.secondary(t("Прервать задачу", "Abort task"), this::abortAgent);
        }
        deck.addFailure(failure);
        transcript.save(deck.entries());
    }

    private void cancelWatchdog(OperationId completedOperationId) {
        if (completedOperationId != null
                && stallState != null
                && !completedOperationId.equals(stallState.operationId())) {
            return;
        }
        if (watchdog != null) main.removeCallbacks(watchdog);
        watchdog = null;
        stallState = null;
    }

    private boolean canRunAgent() {
        return termuxEnvironment.canRunCommands()
                && termux.hasRunPermission()
                && linkConfirmed
                && prefs.isCoreReady()
                && nativeModels.isInstalled(selectedModel)
                && serverReady
                && bridgeReady
                && bridgeConnected
                && runtimeAssetsCurrent();
    }

    private void probeTermux() {
        if (busy) return;
        dispatchOperation(
                OperationKind.PROBE_RUNTIME,
                new JSONObject(),
                t("Проверяю связь с Termux", "Checking Termux connection"),
                operationId -> termux.runBash(
                        operationId, OperationKind.PROBE_RUNTIME, RuntimeScripts.probe()
                )
        );
    }

    private void probeRuntimeOnLaunch() {
        if (busy) {
            if (activityStarted && startupProbeAttempts < StartupPolicy.MAX_STARTUP_LINK_PROBES) {
                main.postDelayed(startupProbeRetry, 750L);
            }
            return;
        }
        if (!StartupPolicy.probesTermuxOnLaunch(
                startupProbeAttempts,
                false,
                termux.isInstalled(),
                termux.hasRunPermission()
        )) return;
        if (startupProbeAttempts == 0 && StartupPolicy.warmsBeforeLinkProbe(
                prefs.autostartCore(),
                canWarmCore(),
                runtimeAssetsCurrent(),
                NativeLlamaService.snapshot(this).state,
                serverReady,
                bridgeReady || bridgeConnected,
                busy,
                lowMemory
        )) {
            // The model load is the long pole of a cold launch; start it now. Server adoption and
            // bridge start re-verify the Termux link before Pi receives anything.
            startupProbeAttempts = StartupPolicy.MAX_STARTUP_LINK_PROBES;
            warmCoreOnLaunch();
            return;
        }
        startupProbeAttempts++;
        startupProbeInFlight = true;
        refreshUi();
        dispatchOperation(
                OperationKind.PROBE_RUNTIME,
                json("startup", true, "attempt", startupProbeAttempts),
                t("Проверяю среду Pi", "Checking Pi runtime"),
                operationId -> termux.runBash(
                        operationId, OperationKind.PROBE_RUNTIME, RuntimeScripts.probe()
                )
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && focusComposerOnWindowFocus && deck != null) {
            focusComposerOnWindowFocus = false;
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
            main.post(deck::focusComposer);
        }
    }

    private void setLinkConfirmed(boolean confirmed) {
        linkConfirmed = confirmed;
        prefs.setTermuxLinkConfirmed(confirmed);
    }

    /**
     * Everything the deck needs before it may load a model on its own: a Termux it is allowed to
     * drive, a runtime that answered, an access decision the user made, and a private GGUF. None of
     * it can be inferred, so all of it is checked before anything is started without a tap.
     */
    private boolean canWarmCore() {
        return termuxEnvironment.canRunCommands()
                && termux.hasRunPermission()
                && linkConfirmed
                && prefs.isCoreReady()
                && prefs.consentGranted()
                && !modelSelectionRequired
                && nativeModels.isInstalled(selectedModel);
    }

    /** The ignite ladder without the tap: load the model if it is down, otherwise raise the bridge. */
    private void warmCore() {
        if (busy || !canWarmCore()) return;
        if (!ensureBundledRuntime(true)) return;
        if (!serverReady) {
            startServer();
        } else if (!bridgeReady) {
            startBridge();
        }
    }

    private void warmCoreOnLaunch() {
        if (runtimeUpdateAvailable && prefs.consentGranted() && linkConfirmed && !busy
                && !runtimeAssetsCurrent() && !runtimeUpdateAttempted) {
            ensureBundledRuntime(false);
            return;
        }
        if (!StartupPolicy.warmsOnLaunch(
                prefs.autostartCore(),
                canWarmCore(),
                serverReady,
                bridgeReady,
                busy,
                lowMemory
        )) {
            return;
        }
        appendStatus(serverReady
                ? t("Сервер уже работает; поднимаю Pi RPC bridge.",
                        "The server is already running; raising the Pi RPC bridge.")
                : t("Автозапуск: гружу " + selectedModel.title + ".",
                        "Autostart: loading " + selectedModel.title + "."));
        warmCore();
    }

    private void scheduleComposerWarmup() {
        main.removeCallbacks(composerWarmup);
        if (!activityStarted || !composerHasText || composerWarmAttempted) return;
        main.postDelayed(composerWarmup, COMPOSER_WARM_DELAY_MS);
    }

    private void maybeWarmCoreForComposerIntent() {
        if (!activityStarted || composerWarmAttempted) return;
        if (!StartupPolicy.warmsOnComposerIntent(
                composerHasText,
                canWarmCore(),
                serverReady,
                bridgeReady,
                busy,
                lowMemory
        )) {
            return;
        }
        composerWarmAttempted = true;
        warmCore();
    }

    private void installCore() {
        if (busy) return;
        append(ConsoleEntry.Channel.SYSTEM,
                t(
                        "Разворачиваю runtime внутри Termux. Не закрывайте Termux во время пакетной установки.",
                        "Deploying the runtime inside Termux. Keep Termux open during package installation."
                ));
        String installScript;
        try {
            installScript = RuntimeAssetBundle.installCore(this);
        } catch (RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, readableException(error));
            return;
        }
        dispatchOperation(
                OperationKind.INSTALL_RUNTIME,
                json("runtimeFingerprint", runtimeFingerprint),
                t("Устанавливаю ядро Pi", "Installing Pi core"),
                operationId -> termux.runBash(
                        operationId, OperationKind.INSTALL_RUNTIME, installScript
                )
        );
    }

    private boolean mayRecoverExpiredUnknownRpc() {
        return !bridgeConnected
                && operations.expiredUnknownRpc(System.currentTimeMillis()) != null;
    }

    /**
     * Reconciliation remains authoritative even after the local deadline. An explicit boot action
     * first makes one authenticated state request. Only when that request cannot reach the bridge
     * may the user confirm a local non-replay recovery for the exact operation that was inspected.
     */
    private boolean requestExpiredUnknownRpcRecovery(Runnable continuation) {
        if (recoveryProbeInFlight || recoveryDialog != null) return true;
        if (!mayRecoverExpiredUnknownRpc()) return false;
        OperationRecord candidate = operations.expiredUnknownRpc(System.currentTimeMillis());
        if (candidate == null) return false;

        recoveryProbeInFlight = true;
        setBusy(true, t(
                "Сверяю старую операцию с bridge",
                "Checking the old operation with the bridge"
        ));
        io.execute(() -> {
            JSONObject state = null;
            String fault = "";
            try {
                state = rpc.state();
            } catch (Exception error) {
                String message = error.getMessage();
                fault = message == null || message.isBlank()
                        ? error.getClass().getSimpleName()
                        : message;
                if (fault.length() > 256) fault = fault.substring(0, 256);
            }
            JSONObject authoritativeState = state;
            String probeFault = fault;
            runOnUiThread(() -> finishExpiredUnknownRpcProbe(
                    candidate.operationId,
                    continuation,
                    authoritativeState,
                    probeFault
            ));
        });
        return true;
    }

    private void finishExpiredUnknownRpcProbe(
            OperationId expectedOperationId,
            Runnable continuation,
            JSONObject authoritativeState,
            String probeFault
    ) {
        recoveryProbeInFlight = false;
        if (isFinishing() || isDestroyed()) return;
        OperationRecord current = operations.active();
        if (current == null || !expectedOperationId.equals(current.operationId)) {
            refreshUi();
            return;
        }
        if (authoritativeState != null) {
            handleBridgeState(authoritativeState);
            OperationRecord afterReconcile = operations.active();
            if (afterReconcile == null || afterReconcile.state.isTerminal()) {
                main.post(continuation);
            } else {
                append(ConsoleEntry.Channel.SYSTEM, t(
                        "Bridge ответил: старая операция сохранена и будет сверена по журналу; "
                                + "принудительный restart отменён.",
                        "The bridge answered: the old operation remains owned and will reconcile "
                                + "through its journal; forced restart was cancelled."
                ));
            }
            return;
        }
        showExpiredUnknownRpcRecoveryConfirmation(current, continuation, probeFault);
    }

    private void showExpiredUnknownRpcRecoveryConfirmation(
            OperationRecord candidate,
            Runnable continuation,
            String probeFault
    ) {
        if (!activityStarted) return;
        long ageSeconds = Math.max(
                0L,
                (System.currentTimeMillis() - candidate.createdAtMs) / 1_000L
        );
        String detail = probeFault == null || probeFault.isBlank()
                ? t("bridge не ответил", "the bridge did not answer")
                : probeFault;
        recoveryDialog = new AlertDialog.Builder(this)
                .setTitle(t(
                        "Bridge недоступен · требуется решение",
                        "Bridge unavailable · decision required"
                ))
                .setMessage(t(
                        "Авторизованная сверка /v1/state не удалась. Удалённая операция всё ещё "
                                + "может выполняться. Принудительное восстановление пометит только "
                                + "эту локальную запись FAILED, не повторит запрос и сохранит "
                                + "сессию/диалог; поздний результат не будет показан.\n\n",
                        "The authenticated /v1/state check failed. The remote operation may still "
                                + "be running. Forced recovery marks only this local record FAILED, "
                                + "does not replay the prompt, and preserves the session/transcript; "
                                + "a late result will not be shown.\n\n"
                ) + "Kind: " + candidate.kind.wireName()
                        + "\nOperation: " + candidate.operationId
                        + t("\nВозраст: ", "\nAge: ") + ageSeconds + " s"
                        + t("\nОшибка сверки: ", "\nProbe error: ") + detail)
                .setNegativeButton(t("Оставить ждать", "Keep waiting"), (dialog, which) ->
                        append(ConsoleEntry.Channel.SYSTEM, t(
                                "Старая операция оставлена в UNKNOWN; запрос не повторялся.",
                                "The old operation remains UNKNOWN; the prompt was not replayed."
                        )))
                .setPositiveButton(t(
                        "FAILED и запустить", "Mark FAILED and start"
                ), (dialog, which) -> {
                    OperationRecord failed = resolveExpiredUnknownRpcForCoreRecovery(
                            candidate.operationId
                    );
                    if (failed != null) main.post(continuation);
                })
                .create();
        recoveryDialog.setOnDismissListener(dialog -> recoveryDialog = null);
        recoveryDialog.show();
        DeckDialogs.apply(recoveryDialog, deck.style(), true);
    }

    private OperationRecord resolveExpiredUnknownRpcForCoreRecovery(
            OperationId expectedOperationId
    ) {
        OperationRecord failed = operations.failExpiredUnknownRpc(
                expectedOperationId,
                System.currentTimeMillis(),
                "User-confirmed core recovery after authenticated bridge state probe failed"
        );
        if (failed == null) return null;

        cancelWatchdog(failed.operationId);
        closeMissingTurn(failed);
        deck.discardStreaming();
        releaseRpcPrompt(failed.operationId);
        deck.setComposerDispatchPending(false);
        deck.dismissDecision();
        currentApprovalId = null;
        if (failed.kind == OperationKind.AGENT_TURN
                || failed.kind == OperationKind.COMPACT_SESSION) {
            setInferenceActive(false, "");
        }
        if (failed.kind == OperationKind.COMPACT_SESSION) {
            contextCompacting = false;
            pendingPromptAfterCompaction = null;
            pendingPlanAfterCompaction = false;
        } else if (failed.kind == OperationKind.NEW_SESSION) {
            pendingPromptAfterNewSession = null;
            pendingPlanAfterNewSession = false;
        }
        busy = false;
        busyPhase = "";
        deck.setBusy(false, null);
        append(ConsoleEntry.Channel.ERROR, t(
                "Истёкшая операция осталась в состоянии UNKNOWN после остановки локального "
                        + "ядра и bridge. Для явного восстановления она помечена FAILED; запрос "
                        + "не повторялся, сессия и диалог сохранены.",
                "The expired operation remained UNKNOWN after the local core and bridge stopped. "
                        + "Explicit recovery marked it FAILED; the prompt was not replayed, and "
                        + "the session and transcript were preserved."
        ));
        return failed;
    }

    private void startServer() {
        if (busy) {
            requestExpiredUnknownRpcRecovery(this::startServer);
            return;
        }
        requestServerStart(selectedModel, false);
    }

    /** The profile remains unchanged until the last confirmation, including any memory warning. */
    private void requestServerStart(ModelSpec requested, boolean explicitSelection) {
        if (calibration != null || EngineCalibration.running()) return;
        if (!checkEngine(requested)) return;
        updateCapacity();
        boolean auto = requested.isTarkh() && prefs.tarkhContextAuto()
                && !NativeLlamaService.snapshot(this).isStartingOrReady();
        int tokens = auto ? prefs.suggestedTarkhContext(availableRam) : requested.recommendedContext;
        boolean resize = tokens != requested.recommendedContext;
        ModelSpec candidate = resize ? modelCatalog.withTarkhContext(tokens).byId(requested.id).orElseThrow() : requested;
        if (explicitSelection && modelSwitchLocked()) {
            toast(t("Дождитесь завершения задачи", "Wait for the current task to finish"));
            return;
        }
        if (!nativeModels.isInstalled(candidate)) {
            toast(t("Сначала установите модель", "Install the model first"));
            return;
        }
        if (!explicitSelection && !ensureBundledRuntime(true)) return;
        long measuredPeak = prefs.measuredPeakBytes(candidate);
        long expectedPeak = Math.max(candidate.estimatedPeakBytes(), measuredPeak);
        boolean warn = StartupPolicy.asksOomRisk(
                lowMemory, availableRam, candidate.minimumAvailableMiB * 1_048_576L,
                expectedPeak, prefs.oomRiskAcknowledged(candidate));
        boolean changing = explicitSelection && !candidate.equals(selectedModel);
        Runnable start = () -> {
            if (busy || (explicitSelection && modelSwitchLocked())) {
                toast(t("Дождитесь завершения задачи", "Wait for the current task to finish"));
                return;
            }
            if (explicitSelection && !chooseModel(candidate)) return;
            if (resize) {
                prefs.commitAutoTarkhContext(tokens);
                modelCatalog = modelCatalog.withTarkhContext(tokens);
                selectedModel = candidate;
                contextUsage = SessionContextUsage.unknown(tokens);
                smartCompactionAttemptSession = null;
                smartCompactionAttemptTokens = -1L;
                idleCompaction.cancel();
                appendStatus(t("Авто · окно Qwen4 ", "Auto · Qwen4 context ") + tokens / 1024 + "K");
            }
            if (warn) prefs.setOomRiskAcknowledged(candidate);
            if (ensureBundledRuntime(true)) startServerConfirmed();
        };
        if (!warn && !changing) {
            start.run();
            return;
        }
        String message = candidate.title + t(" · контекст ", " · context ") + candidate.recommendedContext;
        if (resize) message += t(" · авто по памяти", " · auto, based on RAM");
        if (changing) {
            message += t("\n\nЯдро запустится с этой моделью. Сессия и файлы сохранятся.",
                         "\n\nThe core will start with this model. Your session and files will be kept.");
        }
        if (warn) {
            message += t("\n\nОжидаемый пик памяти · ", "\n\nExpected peak memory · ")
                    + humanBytes(expectedPeak)
                    + t("\nСейчас доступно · ", "\nCurrently available · ") + humanBytes(availableRam)
                    + t("\nAndroid может остановить модель при нехватке памяти.",
                        "\nAndroid may stop the model if memory runs low.");
        }
        DeckDialogs.show(new AlertDialog.Builder(this)
                .setTitle(warn ? t("Высокий риск OOM", "High OOM risk")
                        : t("Сменить модель?", "Switch models?"))
                .setMessage(message)
                .setNegativeButton(t("Отмена", "Cancel"), null)
                .setPositiveButton(t("Запустить", "Start"), (dialog, which) -> start.run()),
                deck.style(), warn);
    }

    private void startServerConfirmed() {
        if (busy) return;
        appendStatus(t("Загружаю ", "Loading ") + selectedModel.title + "…");
        NativeLlamaService.Snapshot nativeSnapshot = NativeLlamaService.snapshot(this);
        // When Android's foreground NativeLlamaService already owns llama-server, switching models
        // stops the old process directly inside NativeLlamaService and reconfigures the live bridge
        // over loopback HTTP (~15 ms), avoiding four sequential Termux Intents.
        if (nativeSnapshot.isStartingOrReady() && runtimeAssetsCurrent()) {
            launchNativeServer();
            return;
        }
        if (bridgeReady || bridgeConnected) {
            dispatchOperation(
                    OperationKind.STOP_BRIDGE,
                    json("startNativeAfter", true),
                    t("Завершаю подключение к Pi", "Disconnecting from Pi"),
                    operationId -> termux.runRuntime(
                            operationId,
                            OperationKind.STOP_BRIDGE,
                            "bridge-stop",
                            "{}"
                    )
            );
            return;
        }
        // server-stop exists to retire a managed or legacy llama-server. With nothing claimed
        // anywhere, that Termux round trip only delays the model load.
        if (StartupPolicy.skipsRuntimeStop(
                nativeSnapshot.state,
                serverReady,
                bridgeReady || bridgeConnected
        )) {
            launchNativeServer();
            return;
        }
        stopServerRuntime(true);
    }

    private NativeLlamaController.BridgeLaunchSpec currentBridgeLaunchSpec() {
        if (!runtimeAssetsCurrent()) return null;
        return new NativeLlamaController.BridgeLaunchSpec(
                bridgeTokenStore.getOrCreate(),
                accessProfile.wireName(),
                accessProfile == AccessProfile.AUTONOMOUS ? prefs.autonomousUntilMs() : 0L,
                agentMode.wireName(),
                prefs.ensureSessionId(),
                prefs.systemPromptMode().wireName(),
                prefs.systemPrompt()
        );
    }

    private void launchNativeServer() {
        if (busy) return;
        requestNotificationPermissionIfNeeded();
        bridgeFault = "";
        NativeLlamaController.BridgeLaunchSpec bridgeSpec = currentBridgeLaunchSpec();
        dispatchOperation(
                OperationKind.START_SERVER,
                requestMetadata(selectedModel.id, false),
                StartupPolicy.loadingLabel(
                        selectedModel.title,
                        NativeLlamaService.lastLoadMillis(this, selectedModel.id),
                        uiLanguage
                ),
                operationId -> NativeLlamaController.start(
                        this,
                        operationId,
                        selectedModel,
                        nativeModels,
                        bridgeSpec
                )
        );
    }

    private void stopServer() {
        if (modelSwitchLocked()) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return;
        }
        if (bridgeReady || bridgeConnected) {
            dispatchOperation(
                    OperationKind.STOP_BRIDGE,
                    json("stopServerAfter", true),
                    t("Завершаю подключение к Pi", "Disconnecting from Pi"),
                    operationId -> termux.runRuntime(
                            operationId,
                            OperationKind.STOP_BRIDGE,
                            "bridge-stop",
                            "{}"
                    )
            );
            return;
        }
        stopServerRuntime();
    }

    private void stopServerRuntime() {
        stopServerRuntime(false);
    }

    private void stopServerRuntime(boolean startNativeAfter) {
        if (busy) return;
        JSONObject request = requestMetadata(selectedModel.id, false);
        put(request, "startNativeAfter", startNativeAfter);
        dispatchOperation(
                OperationKind.STOP_SERVER,
                request,
                t("Останавливаю модель", "Stopping the model"),
                operationId -> NativeLlamaController.stopThen(
                        this,
                        operationId,
                        () -> termux.runRuntime(
                                operationId,
                                OperationKind.STOP_SERVER,
                                "server-stop",
                                "{}"
                        )
                )
        );
    }

    private boolean runtimeAssetsCurrent() {
        return runtimeFingerprint.equals(prefs.installedRuntimeFingerprint());
    }

    private void rememberRuntimeVersions(JSONObject probe) {
        detectedPiVersion = probe.optString("piVersion", "");
        JSONObject packages = probe.optJSONObject("termuxPackages");
        if (packages != null) prefs.setRuntimePackages(packages);
    }

    private void rememberInstalledRuntime(CommandResult result) {
        // A migration starts with a probe of the old CLI. Replace those facts with
        // the final verified probe from the installer before rendering System status.
        JSONObject probe = RuntimeScripts.finalJsonObject(result.stdout);
        if (probe != null) rememberRuntimeVersions(probe);
        runtimeUpdateAvailable = false;
        OperationRecord record = operationStore.load(result.operationId);
        String installed = record == null ? "" : record.request.optString("runtimeFingerprint", "");
        // A result from an older APK cannot certify the current APK's bundle.
        if (runtimeFingerprint.equals(installed)) prefs.setInstalledRuntimeFingerprint(installed);
    }

    private boolean ensureBundledRuntime(boolean warmAfter) {
        if (runtimeAssetsCurrent()) return true;
        if (busy || !prefs.consentGranted() || !termux.hasRunPermission()) return false;
        warmAfterRuntimeUpdate |= warmAfter;
        updateAgent();
        return false;
    }

    private void updateAgent() {
        if (busy) return;
        runtimeUpdateAttempted = true;
        bridgeReady = false;
        String updateScript;
        try {
            updateScript = RuntimeAssetBundle.updateRuntime(this);
        } catch (RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, readableException(error));
            return;
        }
        dispatchOperation(
                OperationKind.UPDATE_RUNTIME,
                json("runtimeFingerprint", runtimeFingerprint),
                t("Обновляю агента Pi", "Updating Pi agent"),
                operationId -> termux.runBash(
                        operationId, OperationKind.UPDATE_RUNTIME, updateScript
                )
        );
    }

    /** Called only after Pi confirms creation, including a result recovered on resume. */
    private void showNewSession() {
        contextUsage = SessionContextUsage.empty(selectedModel.recommendedContext);
        smartCompactionAttemptSession = null;
        smartCompactionAttemptTokens = -1L;
        deck.setGenerationSpeed(null);
        planLedger = PlanLedger.empty();
        prefs.setPlanLedger(planLedger);

        // Only replace the local presentation. Pi retains the previous conversation.
        clearConsole();
        // The queue already showed this prompt. Dispatch will not append it again.
        if (queuedPrompt != null) {
            append(ConsoleEntry.Channel.USER, displayedPrompt(queuedPrompt, queuedPromptPlanRequested));
        }
        transcript.flush();
        if (deck.activeTab() == TabBarView.TAB_SESSIONS) {
            onTabSelected(TabBarView.TAB_CONSOLE);
        }
        appendStatus(t("Открыта новая сессия.", "A new session is open."));
    }

    private void newSession() {
        if (busy || !bridgeReady) return;
        OperationRecord operation;
        String newSessionId = SessionId.create().toString();
        try {
            operation = operations.begin(
                    OperationKind.NEW_SESSION,
                    json("sessionId", newSessionId)
            );
            operations.dispatched(operation.operationId);
            setBusy(true, t("Открываю новую сессию", "Opening a new session"));
            armWatchdog(operation.operationId, OperationKind.NEW_SESSION);
        } catch (RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, readableException(error));
            return;
        }
        io.execute(() -> {
            try {
                rpc.command(
                        operation.operationId,
                        "NEW_SESSION",
                        json("sessionId", newSessionId)
                );
            } catch (Exception error) {
                runOnUiThread(() -> failRpcDispatch(operation.operationId, error));
            }
        });
    }

    private void compactSession() {
        compactSession(false);
    }

    private void compactSession(boolean automatic) {
        if (busy || !bridgeReady) {
            if (pendingPromptAfterCompaction != null) {
                pendingPromptAfterCompaction = null;
                pendingPlanAfterCompaction = false;
                deck.setComposerDispatchPending(false);
            }
            toast(t(
                    "Дождитесь завершения текущей операции",
                    "Wait for the current operation to finish"
            ));
            return;
        }
        OperationRecord operation;
        try {
            JSONObject request = json("sessionId", prefs.ensureSessionId());
            put(request, "automatic", automatic);
            operation = operations.begin(
                    OperationKind.COMPACT_SESSION,
                    request
            );
            operations.dispatched(operation.operationId);
            contextCompacting = true;
            enterPhase(TurnPhase.COMPACTING, null);
            armWatchdog(operation.operationId, OperationKind.COMPACT_SESSION);
        } catch (RuntimeException error) {
            contextCompacting = false;
            pendingPromptAfterCompaction = null;
            pendingPlanAfterCompaction = false;
            deck.setComposerDispatchPending(false);
            append(ConsoleEntry.Channel.ERROR, readableException(error));
            return;
        }
        io.execute(() -> {
            try {
                rpc.command(
                        operation.operationId,
                        "COMPACT",
                        json(
                                "customInstructions",
                                "Создай точный checkpoint для продолжения работы. Сохрани: цель и "
                                        + "ограничения пользователя; подтверждённые факты отдельно от "
                                        + "гипотез; принятые решения; точные относительные пути прочитанных "
                                        + "и изменённых файлов; выполненные команды и результаты тестов "
                                        + "pass/fail; ошибки, незавершённые шаги и следующий конкретный шаг. "
                                        + "Не выдумывай выполненные действия и не теряй отрицательные "
                                        + "результаты. Удали только повторения и подробности, не нужные для "
                                        + "продолжения."
                        )
                );
            } catch (Exception error) {
                runOnUiThread(() -> failRpcDispatch(operation.operationId, error));
            }
        });
    }

    private boolean eligibleForIdleCompaction() {
        return activityStarted && !busy && !verifying && bridgeReady && bridgeConnected
                && !contextCompacting && !composerHasText && queuedPrompt == null
                && !pendingRpcPrompt.isPending() && pendingPromptAfterCompaction == null
                && pendingPromptAfterNewSession == null && contextWarningDialog == null
                && approvalDialog == null && recoveryDialog == null
                && prefs.smartCompaction() && prefs.hasSession()
                && contextUsage != null && contextUsage.shouldSmartCompact();
    }

    private void maybeSmartCompactSession() {
        if (!eligibleForIdleCompaction()) return;
        String session = prefs.ensureSessionId();
        if (session.equals(smartCompactionAttemptSession)
                && contextUsage.tokens < smartCompactionAttemptTokens + 512L) {
            return;
        }
        smartCompactionAttemptSession = session;
        smartCompactionAttemptTokens = contextUsage.tokens;
        append(ConsoleEntry.Channel.SYSTEM, t(
                "Контекст достиг " + contextUsage.percent
                        + "%. Создаю idle checkpoint до следующего запроса.",
                "Context reached " + contextUsage.percent
                        + "%. Creating an idle checkpoint before the next prompt."
        ));
        compactSession(true);
    }

    private void abortAgent() {
        OperationRecord active = operations.active();
        if (active != null && active.kind == OperationKind.START_SERVER
                && !active.state.isTerminal()) {
            // The model load is app-owned: stop the half-loaded server directly.
            NativeLlamaController.cancelStart(this, active.operationId);
            setBusy(true, t("Отменяю загрузку модели", "Cancelling the model load"));
            return;
        }
        if (active == null || (active.kind != OperationKind.AGENT_TURN
                && active.kind != OperationKind.COMPACT_SESSION)) {
            toast(t("Сейчас нечего останавливать", "Nothing to stop right now"));
            return;
        }
        try {
            operations.requestAbort(active.operationId);
            if (pendingPing != null) pendingPing.cancel(true);
            OperationRecord control = operations.beginControl(
                    OperationKind.ABORT_AGENT,
                    json("targetOperationId", active.operationId.toString())
            );
            operations.dispatched(control.operationId);
            setBusy(true, active.kind == OperationKind.COMPACT_SESSION
                    ? t("Отменяю сжатие", "Cancelling compaction")
                    : t("Останавливаю ответ", "Stopping the answer"));
            io.execute(() -> {
                try {
                    rpc.command(
                            control.operationId,
                            "ABORT",
                            json("targetOperationId", active.operationId.toString())
                    );
                    CommandResult accepted = new CommandResult(
                            control.operationId,
                            OperationKind.ABORT_AGENT,
                            "{\"accepted\":true}",
                            "",
                            0,
                            0,
                            ""
                    );
                    runOnUiThread(() -> handleCommandResult(accepted, false));
                } catch (Exception error) {
                    CommandResult failed = new CommandResult(
                            control.operationId,
                            OperationKind.ABORT_AGENT,
                            "",
                            "",
                            1,
                            1,
                            safeException(error)
                    );
                    runOnUiThread(() -> handleCommandResult(failed, false));
                }
            });
        } catch (RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, readableException(error));
        }
    }

    private String contextDelayHint() {
        if (contextUsage == null || !contextUsage.known()) {
            return t("неизвестное время", "an unknown amount of time");
        }
        if (contextUsage.tokens < 2_000) {
            return t("обычно 15–30 секунд", "usually 15–30 seconds");
        }
        if (contextUsage.tokens < 4_000) {
            return t("примерно 30–60 секунд", "about 30–60 seconds");
        }
        if (contextUsage.tokens < 7_000) {
            return t("около минуты", "about a minute");
        }
        return t(
                "примерно 2–4 минуты на малой модели; на средней дольше",
                "about 2–4 minutes on a small model; longer on a medium model"
        );
    }

    private void updateStreamingRate() {
        long now = SystemClock.uptimeMillis();
        if (!turnClock.rateDue(now)) return;
        GenerationSpeed speed = turnClock.speed(now);
        if (speed == null) return;
        RuntimeTelemetry.get(this).recordStreamingSpeed(speed);
        if (turnPhase != TurnPhase.WRITING) return;
        deck.setGenerationSpeed(speed);
        setBusy(true, t("Печатает ответ", "Writing answer"));
    }

    /**
     * Moves the running turn to one phase and derives every label from it: the busy row and the
     * pre-output progress ticker can no longer disagree or be reset by a state refresh.
     */
    private void enterPhase(TurnPhase phase, String detail) {
        turnPhase = phase;
        String label = phase.label(uiLanguage, detail);
        String progress = phase.progressLabel(uiLanguage, detail);
        setBusy(true, label);
        deck.setGenerationProgress(label);
        setInferenceActive(true, progress);
    }

    private String inferenceOperationId = "";

    private void setInferenceActive(boolean active, String phase) {
        boolean computing = active && turnPhase != TurnPhase.TOOL && turnPhase != TurnPhase.REJECTED;
        if (!inferenceActive || !computing || modelPhaseStartedAt == 0L) {
            modelPhaseStartedAt = computing ? SystemClock.uptimeMillis() : 0L;
        }
        RuntimeTelemetry.get(this).setModelComputing(computing);
        deck.setTelemetryActivity(active, computing);
        inferenceActive = active;
        if (!active) turnPhase = null;
        inferencePhase = active ? (phase == null ? "" : phase) : "";
        main.removeCallbacks(inferenceProgressTicker);
        if (active && turnClock.awaitingFirstOutput()) {
            main.post(inferenceProgressTicker);
        }
        applyScreenSpeedPolicy();
        NativeLlamaService.Snapshot nativeState = NativeLlamaService.snapshot(this);
        if (!nativeState.isStartingOrReady()) return;
        if (active) {
            OperationId operationId = operations.activeOperationId();
            if (operationId == null) return;
            inferenceOperationId = operationId.toString();
            NativeLlamaService.beginInference(this, phase, inferenceOperationId);
        } else {
            NativeLlamaService.endInference(this, contextUsage, inferenceOperationId);
            inferenceOperationId = "";
        }
    }

    private void applyScreenSpeedPolicy() {
        if (InferenceDisplayPolicy.keepsScreenOn(inferenceActive, prefs.maximumSpeed())) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        float refresh = InferenceDisplayPolicy.preferredRefreshRate(inferenceActive);
        if (attributes.preferredRefreshRate != refresh) {
            attributes.preferredRefreshRate = refresh;
            getWindow().setAttributes(attributes);
        }
    }

    private void installPrivateModel(ModelSpec model) {
        if (busy || verifying) return;
        if (!prefs.isModelVerified(model) || !modelDownloads.isDownloaded(model)) {
            toast(t(
                    "Сначала нужна Android SHA-256 проверка incoming-файла",
                    "The incoming file needs Android SHA-256 verification first"
            ));
            return;
        }
        long available = Math.min(freeStorage, nativeModels.usableSpace());
        long required = ModelCatalog.requiredStorageForPrivateInstall(model);
        if (available < required) {
            append(ConsoleEntry.Channel.ERROR,
                    t("Для приватной копии нужно ещё ", "The private copy needs another ")
                            + humanBytes(required)
                            + t("; доступно ", "; available ") + humanBytes(available) + ".");
            return;
        }
        installationPercent = 0;
        dispatchOperation(
                OperationKind.INSTALL_MODEL,
                requestMetadata(model.id, false),
                t("Устанавливаю модель GGUF", "Installing GGUF model"),
                operationId -> nativeModels.installAsync(
                        model,
                        modelDownloads,
                        installListener(model, operationId)
                )
        );
    }

    private NativeModelStore.Listener installListener(ModelSpec model, OperationId operationId) {
        return new NativeModelStore.Listener() {
            @Override
            public void onProgress(int percent) {
                if (percent % 10 == 0) runOnUiThread(() -> {
                    installationPercent = percent;
                    refreshUi();
                });
            }

            @Override
            public void onComplete(boolean valid, String error) {
                JSONObject output = new JSONObject();
                put(output, "schemaVersion", 1);
                put(output, "ok", valid);
                if (valid) {
                    put(output, "state", "READY");
                    put(output, "modelId", model.id);
                    put(output, "sha256", model.sha256);
                } else {
                    JSONObject failure = new JSONObject();
                    put(failure, "code", "NATIVE_MODEL_INSTALL_FAILED");
                    put(failure, "message", error);
                    put(output, "error", failure);
                }
                CommandResult result = new CommandResult(
                        operationId,
                        OperationKind.INSTALL_MODEL,
                        output.toString(),
                        "",
                        valid ? 0 : 2,
                        0,
                        valid ? "" : error
                );
                runOnUiThread(() -> handleCommandResult(result, false));
            }
        };
    }

    private void pickTarkh() {
        if (!checkEngine(modelCatalog.byId(TarkhFiles.ID).orElseThrow())) return;
        if (busy || verifying) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(
                        "content://com.android.externalstorage.documents/document/"
                                + PIDECK_FOLDER + "%2FTarkh"));
        try {
            startActivityForResult(picker, REQUEST_TARKH_PAIR);
        } catch (RuntimeException error) {
            toast(t("Системный проводник недоступен", "File picker unavailable"));
        }
    }

    private void importTarkh(ModelSpec model, Uri first, Uri second) {
        if (!checkEngine(model)) return;
        if (busy || verifying || !model.isTarkh()) {
            toast(t("Дождитесь завершения операции", "Wait for the current operation"));
            return;
        }
        updateCapacity();
        if (nativeModels.usableSpace() < ModelCatalog.requiredStorageForPrivateInstall(model)) {
            toast(t("Для двух файлов нужно 13,6 ГиБ свободного места", "Free 13.6 GiB for both files"));
            return;
        }
        installationPercent = 0;
        dispatchOperation(OperationKind.INSTALL_MODEL, requestMetadata(model.id, false),
                t("Проверяю и устанавливаю Tarkh", "Verifying and installing Tarkh"),
                op -> nativeModels.installTarkhAsync(model, getContentResolver(), first, second,
                        installListener(model, op)));
    }

    private void verifyModel(ModelSpec model) {
        if (!checkEngine(model)) return;
        if (model.isTarkh()) { pickTarkh(); return; }
        if (busy || verifying) return;
        if (modelDownloads.state(model).isActive()) return;
        verifying = true;
        verifyingModelId = model.id;
        verificationPercent = 0;
        verificationFault = "";
        modelDownloads.verifyAsync(model, new ModelDownloadManager.VerifyListener() {
            @Override
            public void onProgress(int percent) {
                runOnUiThread(() -> {
                    verificationPercent = percent;
                    refreshUi();
                });
            }

            @Override
            public void onComplete(ModelDownloadManager.VerifyResult result) {
                runOnUiThread(() -> {
                    verifying = false;
                    verifyingModelId = null;
                    prefs.setModelVerified(model, result.valid);
                    if (result.valid) {
                        verificationPercent = 100;
                        verificationFault = "";
                        append(ConsoleEntry.Channel.SYSTEM,
                                model.title + " · Android SHA‑256 verified. "
                                        + t("Перед запуском PiDeck создаст приватную копию.",
                                                "PiDeck will make a private copy before launch."));
                        main.post(() -> installPrivateModel(model));
                    } else if (result.failure
                            == ModelDownloadManager.VerificationFailure.ACCESS_DENIED
                            || result.failure == ModelDownloadManager.VerificationFailure.MISSING
                            || result.failure == ModelDownloadManager.VerificationFailure.IO) {
                        verificationFault = result.error.isBlank()
                                ? t("Android не открыл источник модели", "Android could not open the model source")
                                : result.error;
                        reportModelAccessFailure(model, verificationFault);
                    } else {
                        verificationFault = result.error.isBlank()
                                ? t("SHA‑256 не совпал (", "SHA‑256 mismatch (")
                                        + result.actualHash.substring(
                                                0,
                                                Math.min(12, result.actualHash.length())
                                        )
                                        + "…)"
                                : result.error;
                        boolean externalDocument = modelDownloads.hasExternalDocument(model);
                        boolean removed = modelDownloads.delete(model);
                        FailureCardView.Failure failure = new FailureCardView.Failure(
                                t("Файл повреждён", "File corrupted"),
                                t("Файл модели повреждён", "The model file is corrupted"),
                                model.title + t(" не сошлась с закреплённым SHA-256: ",
                                                " does not match the pinned SHA-256: ")
                                        + verificationFault
                                        + t(" Так бывает при обрыве загрузки или подмене зеркала.",
                                                " This happens when a download breaks off or a mirror is tampered with."),
                                true
                        );
                        failure.recovered(
                                externalDocument
                                        ? t("выбранный через проводник файл не удалён",
                                                "file picked in the file manager not deleted")
                                        : removed
                                        ? t("битый файл удалён, место освобождено",
                                                "broken file deleted, space freed")
                                        : t("битый файл помечен непроверенным",
                                                "broken file marked unverified"),
                                t("модели и сессии на диске не тронуты",
                                        "models and sessions on disk untouched")
                        );
                        failure.primary(t("Скачать заново", "Re-download"), () -> confirmDownload(model));
                        deck.addFailure(failure);
                        transcript.save(deck.entries());
                    }
                    refreshUi();
                });
            }
        });
        refreshUi();
    }

    /**
     * Recovery lands where the app puts its own transfers; attaching lands one level up, because a
     * file the user already has is as likely to sit in PiDeck/models as in PiDeck/incoming.
     */
    private static final String INCOMING_FOLDER = "primary%3ADownload%2FPiDeck%2Fincoming";
    private static final String PIDECK_FOLDER = "primary%3ADownload%2FPiDeck";

    private void requestModelDocument(ModelSpec model, String initialFolder) {
        if (!checkEngine(model)) return;
        pendingModelDocumentId = model.id;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(
                        Intent.EXTRA_TITLE,
                        model.id + "-" + model.sha256.substring(0, 12) + ".gguf"
                )
                .putExtra(
                        DocumentsContract.EXTRA_INITIAL_URI,
                        Uri.parse(
                                "content://com.android.externalstorage.documents/document/"
                                        + initialFolder
                        )
                );
        try {
            startActivityForResult(picker, REQUEST_MODEL_DOCUMENT);
        } catch (RuntimeException error) {
            pendingModelDocumentId = null;
            reportModelAccessFailure(
                    model, t("системный проводник недоступен", "system file picker unavailable")
            );
        }
    }

    private boolean heldByAnotherModel(Uri uri) {
        String value = uri == null ? null : uri.toString();
        if (value == null) return false;
        for (ModelSpec candidate : modelCatalog.all()) {
            if (value.equals(modelDownloads.externalDocumentUri(candidate))) return true;
        }
        return false;
    }

    /**
     * A file of the wrong length is a wrong pick, not a permission problem. Saying so keeps the
     * user from hunting for an Android setting that was never in the way.
     */
    private void reportModelSizeMismatch(ModelSpec model, long actualBytes) {
        FailureCardView.Failure failure = new FailureCardView.Failure(
                t("Файл не подходит", "Wrong file"),
                t("Это не ", "This is not ") + model.title,
                t("Ожидается ", "Expected ") + model.humanSize()
                        + t(", выбрано ", ", selected ") + ModelSpec.humanBytes(actualBytes)
                        + t(". Размер закреплён в манифесте, поэтому файл не принят до SHA-256.",
                                ". The size is pinned in the manifest, so the file was rejected "
                                        + "before the SHA-256 check."),
                true
        );
        failure.recovered(
                t("ничего не скачано и не удалено", "nothing downloaded or deleted"),
                t("выбранный файл оставлен без изменений", "selected file left unchanged")
        );
        failure.primary(
                t("Выбрать другой файл", "Choose another file"),
                () -> requestModelDocument(model, PIDECK_FOLDER)
        );
        failure.secondary(t("Скачать", "Download"), () -> confirmDownload(model));
        deck.addFailure(failure);
        transcript.save(deck.entries());
        refreshUi();
    }

    private void reportModelAccessFailure(ModelSpec model, String detail) {
        String explanation = detail == null || detail.isBlank()
                ? t("Android не выдал приложению доступ к общей копии GGUF.",
                        "Android did not give the app access to the shared GGUF copy.")
                : detail;
        FailureCardView.Failure failure = new FailureCardView.Failure(
                t("Нужен доступ", "Access needed"),
                t("Модель видна, но закрыта Android", "The model is visible but Android blocks it"),
                explanation + t(" Это бывает после переустановки: пакет тот же, "
                                + "но Linux UID приложения уже другой. Файл не повреждён и не удалён.",
                        " This happens after a reinstall: the package is the same, "
                                + "but the app's Linux UID has changed. The file is not damaged or deleted."),
                true
        );
        failure.recovered(
                t("общая GGUF оставлена без изменений", "shared GGUF left unchanged"),
                t("приватные модели, Pi и сессии не тронуты", "private models, Pi and sessions untouched")
        );
        failure.primary(
                t("Выбрать существующий GGUF", "Choose existing GGUF"),
                () -> requestModelDocument(model, INCOMING_FOLDER)
        );
        failure.secondary(t("Скачать новую копию", "Download a new copy"), () -> confirmDownload(model));
        deck.addFailure(failure);
        transcript.save(deck.entries());
        refreshUi();
    }

    private void confirmDownload(ModelSpec model) {
        if (!checkEngine(model)) return;
        if (model.isTarkh()) { pickTarkh(); return; }
        if (busy || verifying) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return;
        }
        // The current target is dropped before the transfer starts, so its bytes count as free.
        long available = freeStorage + modelDownloads.reclaimableBytes(model);
        if (available < ModelCatalog.requiredStorageForFreshInstall(model)) {
            reportNoRoomFor(model, available);
            return;
        }
        String networkNote = isMetered()
                ? t("\n\nСеть сейчас тарифицируемая. Размер: ",
                        "\n\nThe network is metered right now. Size: ")
                + model.humanSize()
                + t(". Продолжение требует отдельного согласия.",
                        ". Continuing needs separate consent.")
                : t("\n\nWi‑Fi/нетарифицируемая сеть обнаружена.",
                        "\n\nWi‑Fi/unmetered network detected.");
        boolean allowMetered = isMetered();
        DeckDialogs.show(
                new AlertDialog.Builder(this)
                        .setTitle(t("Загрузить ", "Download ") + model.title + "?")
                        .setMessage(modelNote(model) + "\n\n" + model.humanSize() + " · " + model.repo
                                + t("\nМесто для установки: ", "\nSpace needed to install: ")
                                + humanBytes(ModelCatalog.requiredStorageForFreshInstall(model))
                                + t(" · свободно ", " · free ") + humanBytes(available)
                                + t("\nIncoming будет сохранён в Download/PiDeck/incoming, "
                                        + "затем проверен и скопирован в приватный PiDeck store.",
                                "\nThe incoming file will be saved to Download/PiDeck/incoming, "
                                        + "then verified and copied into the private PiDeck store.")
                                + networkNote)
                        .setNegativeButton(t("Отмена", "Cancel"), null)
                        .setPositiveButton(
                                allowMetered
                                        ? t("По мобильной сети", "Over mobile data")
                                        : t("Загрузить", "Download"),
                                (dialog, which) -> {
                            selectedModel = model;
                            modelSelectionRequired = false;
                            prefs.setSelectedModelId(model.id);
                            prefs.setModelVerified(model, false);
                            prefs.setPrivateModelInstalled(model, false);
                            verificationFault = "";
                            try {
                                modelDownloads.start(model, allowMetered);
                                append(ConsoleEntry.Channel.SYSTEM,
                                        t("Hugging Face download запущен: ", "Hugging Face download started: ")
                                                + model.title + " · " + model.humanSize());
                            } catch (RuntimeException error) {
                                append(ConsoleEntry.Channel.ERROR, "DownloadManager: " + readableException(error));
                            }
                            refreshUi();
                        }),
                deck.style()
        );
    }

    /**
     * Running out of space is a choice, not a breakage: the deck offers the largest profile that
     * still fits rather than telling the user to go and delete things.
     */
    private void reportNoRoomFor(ModelSpec model, long available) {
        FailureCardView.Failure failure = new FailureCardView.Failure(
                t("Не хватает места", "Not enough space"),
                t("Не хватит места на ", "Not enough space for ") + model.tier,
                model.title + t(" просит ", " needs ") + humanBytes(
                        ModelCatalog.requiredStorageForFreshInstall(model)
                ) + t(" вместе с приватной копией; свободно ", " including the private copy; free ")
                        + humanBytes(available) + ".",
                false
        );
        failure.recovered(
                t("загрузка не начата", "download not started"),
                t("уже скачанные модели не тронуты", "already downloaded models untouched")
        );
        ModelSpec fallback = largestModelThatFits(available, model);
        if (fallback == null) {
            failure.primary(t("Проверить место снова", "Check space again"), () -> {
                updateCapacity();
                refreshUi();
            });
        } else {
            failure.primary(
                    t("Взять ", "Use ") + fallback.tier + " · " + fallback.humanSize(),
                    () -> confirmDownload(fallback)
            );
        }
        deck.addFailure(failure);
        transcript.save(deck.entries());
    }

    private ModelSpec largestModelThatFits(long available, ModelSpec rejected) {
        ModelSpec best = null;
        for (ModelSpec candidate : modelCatalog.all()) {
            if (candidate.equals(rejected)) continue;
            if (!ModelCatalog.isRecommendable(candidate)) continue;
            if (available < ModelCatalog.requiredStorageForFreshInstall(candidate)) continue;
            if (totalRam < candidate.minimumAvailableMiB * 1_048_576L) continue;
            if (best == null || candidate.bytes > best.bytes) best = candidate;
        }
        return best;
    }

    private String engineWarning(ModelSpec model) {
        String missing = EngineSupport.unsupportedEngine(model.serverFlavor);
        return missing.isEmpty() ? "" : t("Не подтверждена поддержка ", "CPU support unavailable for ") + missing;
    }

    private boolean checkEngine(ModelSpec model) {
        String warning = engineWarning(model);
        if (warning.isEmpty()) return true;
        toast(warning);
        return false;
    }

    private String tuningLabel(EngineCalibration.Choice choice) {
        String threads = t("потоки · ", "threads · ") + choice.threads();
        return switch (choice.mode()) {
            case "cpu" -> "CPU · " + threads;
            case "auto" -> t("Авто · ", "Auto · ") + threads;
            default -> threads;
        };
    }

    private CoreRootView.ActionRow calibrationRow() {
        EngineCalibration.Choice saved = EngineCalibration.saved(this, selectedModel);
        String summary = saved != null ? tuningLabel(saved) : t("Профиль устройства", "Device defaults");
        if (calibration != null) summary = t("Сравниваю режимы…", "Comparing settings…");
        else if (!nativeModels.isInstalled(selectedModel)) summary = t("Сначала установите модель", "Install the model first");
        else if (serverReady) summary += t(" · для теста остановите ядро", " · stop the core to test");
        else summary += t(" · сравнить режимы", " · compare settings");
        return new CoreRootView.ActionRow(t("Автокалибровка", "Auto calibration"), summary,
                palette.accent, modelSwitchLocked() ? null : this::offerCalibration);
    }

    private void offerCalibration() {
        ModelSpec model = selectedModel;
        if (modelSwitchLocked() || !checkEngine(model)) return;
        if (!nativeModels.isInstalled(model)) {
            toast(t("Сначала установите модель", "Install the model first"));
            return;
        }
        if (!model.isTarkh() && CpuProfile.detect().decodeThreads <= 2) {
            toast(t("Для сравнения нужно больше двух доступных ядер", "Comparison needs more than two available cores"));
            return;
        }
        boolean live = serverReady || NativeLlamaService.snapshot(this).isStartingOrReady();
        EngineCalibration.Choice saved = EngineCalibration.saved(this, model);
        String explanation = live
                ? t("Сначала остановите ядро. Затем повторно откройте автокалибровку.",
                    "Stop the core, then reopen calibration.")
                : t("Запущу одинаковые локальные запросы без истории и инструментов. Сравню ",
                    "Identical local requests without history or tools will compare ")
                    + (model.isTarkh() ? t("CPU и авторежим.", "CPU and auto mode.")
                        : t("число потоков.", "thread counts."))
                    + t("\n\nДо 3 минут. Оставьте экран открытым. Результат применится при следующем запуске для этого окна.",
                        "\n\nUp to 3 minutes. Keep the screen open. The result applies to this window on the next launch.");
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(t("Автокалибровка", "Auto calibration"))
                .setMessage(model.title + " · " + model.recommendedContext / 1024 + "K\n\n" + explanation)
                .setNegativeButton(t("Отмена", "Cancel"), null);
        if (live) {
            builder.setPositiveButton(t("Остановить ядро", "Stop core"), (d, w) -> stopServer());
        } else {
            builder.setPositiveButton(t("Сравнить", "Compare"), (d, w) -> beginCalibration(model));
        }
        if (saved != null) builder.setNeutralButton(t("Сбросить", "Reset"), (d, w) -> {
            EngineCalibration.reset(this, model);
            refreshUi();
        });
        DeckDialogs.show(builder, deck.style());
    }

    private void beginCalibration(ModelSpec model) {
        if (modelSwitchLocked() || selectedModel != model || serverReady
                || NativeLlamaService.snapshot(this).isStartingOrReady()) return;
        EngineCalibration run = new EngineCalibration();
        calibration = run;
        calibrationDialog = DeckDialogs.show(new AlertDialog.Builder(this)
                .setTitle(t("Автокалибровка", "Auto calibration"))
                .setMessage(model.title)
                .setNegativeButton(t("Отмена", "Cancel"), (d, w) -> run.cancel())
                .setOnCancelListener(d -> run.cancel()), deck.style());
        if (calibrationDialog.getWindow() != null) {
            calibrationDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        refreshUi();
        io.execute(() -> {
            String result;
            try {
                EngineCalibration.Result measured = run.run(this, model, nativeModels, choice ->
                        main.post(() -> {
                            if (calibration == run && calibrationDialog.isShowing()) {
                                calibrationDialog.setMessage(model.title + "\n" + tuningLabel(choice));
                            }
                        }));
                StringBuilder text = new StringBuilder(t("Выбран режим · ", "Selected · "))
                        .append(tuningLabel(measured.winner()))
                        .append(t("\n\nСреднее время запроса на 16 токенов", "\n\nMean time per 16-token request"));
                for (EngineCalibration.Sample sample : measured.values()) {
                    text.append("\n").append(tuningLabel(sample.choice())).append(" · ")
                            .append(sample.millis()).append(t(" мс", " ms"));
                }
                text.append(t("\n\nПри разнице до 5% остаётся исходный профиль.",
                        "\n\nDifferences up to 5% keep the baseline profile."));
                result = text.toString();
            } catch (EngineCalibration.InterruptedRun interrupted) {
                result = interrupted.hot
                        ? t("Телефон нагрелся. Повторите тест после охлаждения.", "Device too hot. Retry after cooling.")
                        : null;
            } catch (IOException | RuntimeException failure) {
                result = t("Не удалось сравнить все режимы. Профиль сохранён без изменений. Проверьте доступную память и повторите.",
                        "The comparison could not finish. Settings were kept. Check available memory and retry.");
            }
            String message = result;
            main.post(() -> {
                if (calibration != run || isDestroyed()) return;
                boolean report = activityStarted && calibrationDialog.isShowing() && !isFinishing();
                calibrationDialog.dismiss();
                calibrationDialog = null;
                calibration = null;
                if (activityStarted) refreshUi();
                if (report && message != null) DeckDialogs.show(new AlertDialog.Builder(this)
                        .setTitle(t("Автокалибровка", "Auto calibration"))
                        .setMessage(message).setPositiveButton("OK", null), deck.style());
            });
        });
    }

    private boolean modelSwitchLocked() {
        return calibration != null || EngineCalibration.running() || busy || verifying || inferenceActive || contextCompacting || pacingWait
                || queuedPrompt != null || pendingPromptAfterCompaction != null
                || pendingPromptAfterNewSession != null || pendingRpcPrompt.isPending()
                || currentApprovalId != null || operations.activeOperationId() != null;
    }

    private boolean chooseModel(ModelSpec model) {
        if (busy || verifying) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return false;
        }
        if (!nativeModels.isInstalled(model)) {
            toast(t("Сначала установите модель", "Install the model first"));
            return false;
        }
        selectedModel = model;
        modelSelectionRequired = false;
        prefs.setSelectedModelId(model.id);
        contextUsage = SessionContextUsage.unknown(model.recommendedContext);
        contextCompacting = false;
        smartCompactionAttemptSession = null;
        smartCompactionAttemptTokens = -1L;
        idleCompaction.cancel();
        serverReady = false;
        bridgeReady = false;
        verificationFault = "";
        refreshUi();
        return true;
    }

    private boolean revealModelCatalog;

    private void showQuickModels() {
        ArrayList<CoreRootView.ModelRow> ready = new ArrayList<>();
        for (ModelSpec model : modelCatalog.all()) {
            if (!nativeModels.isInstalled(model)) continue;
            CoreRootView.ModelRow row = modelRow(model, null, null);
            if (!row.available) continue;
            if (row.selected) ready.add(0, row);
            else ready.add(row);
        }
        ModelDialogs.picker(this, deck.style(), uiLanguage, ready,
                modelSwitchLocked(), () -> {
                    revealModelCatalog = true;
                    openCoreRoot();
                });
    }

    private void confirmRemoveSource(ModelSpec model) {
        if (modelSwitchLocked()) {
            toast(t("Дождитесь завершения задачи", "Wait for the current task to finish"));
            return;
        }
        String externalUri = modelDownloads.externalDocumentUri(model);
        boolean external = externalUri != null;
        String file = modelDownloads.fileFor(model).getAbsolutePath();
        String message = external
                ? model.title + t("\n\nПриложение откажется от доступа к выбранному файлу. Сам файл останется на месте.",
                                 "\n\nThe app will release access to the selected file. The file itself will stay in place.")
                : t("Будет удалена только загруженная копия ", "Only the downloaded copy will be deleted · ") + file;
        DeckDialogs.show(new AlertDialog.Builder(this)
                .setTitle(external ? t("Отключить файл?", "Detach file?")
                        : t("Удалить исходник?", "Delete source?"))
                .setMessage(message + t("\nУстановленная модель и проекты сохранятся.",
                                       "\nThe installed model and projects will be kept."))
                .setNegativeButton(t("Отмена", "Cancel"), null)
                .setPositiveButton(external ? t("Отключить", "Detach") : t("Удалить", "Delete"),
                        (dialog, which) -> {
                            if (modelSwitchLocked()
                                    || !java.util.Objects.equals(externalUri, modelDownloads.externalDocumentUri(model))
                                    || !file.equals(modelDownloads.fileFor(model).getAbsolutePath())
                                    || !modelDownloads.isDownloaded(model)) {
                                toast(t("Состояние изменилось. Откройте модель снова.",
                                        "State changed. Reopen the model."));
                                return;
                            }
                            if (external) {
                                modelDownloads.detachExternalDocument(model);
                                prefs.setModelVerified(model, false);
                                toast(t("Файл отключён", "File detached"));
                            } else if (modelDownloads.delete(model)) {
                                prefs.setModelVerified(model, false);
                                toast(t("Исходник удалён", "Source removed"));
                            } else {
                                toast(t("Не удалось удалить исходник", "Could not delete source"));
                            }
                            refreshUi();
                        }), deck.style(), !external);
    }

    /** ЯДРО now owns the model matrix and the core controls; boot steps deep-link into it. */
    private void openCoreRoot() {
        onTabSelected(TabBarView.TAB_CORE);
    }

    private void renderCoreRoot() {
        CoreRootView.State state = new CoreRootView.State();
        state.revealCatalog = revealModelCatalog;
        revealModelCatalog = false;
        state.schemeId = palette.id;
        state.textScale = textScale;
        state.askBeforeOverwrite = prefs.askBeforeOverwrite();
        state.agentMode = agentMode;
        state.maximumSpeed = prefs.maximumSpeed();
        state.autostartCore = prefs.autostartCore();
        state.coreIdleTimeoutMinutes = prefs.coreIdleTimeoutMinutes();
        state.thermalPacing = prefs.thermalPacing();
        state.tarkhContext = selectedModel.isTarkh() ? selectedModel.recommendedContext : 0;
        state.smartCompaction = prefs.smartCompaction();
        state.language = uiLanguage;

        state.tarkhAuto = selectedModel.isTarkh() && prefs.tarkhContextAuto();
        state.calibration = calibrationRow();
        ModelSpec recommendedModel = modelCatalog.fittingRecommendation(
                recommendationAvailableRam(), lowMemory, freeStorage).orElse(null);
        if (recommendedModel == null && !nativeModels.isInstalled(selectedModel)) {
            state.noRecommendation = t("Для новой установки сейчас мало свободной памяти или места.",
                    "Too little free memory or storage for a fresh install right now.");
        }
        // OperationCoordinator.active() reads the durable record; do it once per screen,
        // not once for each model on every progress heartbeat.
        OperationRecord active = operations.active();
        String installingModelId = active != null && active.kind == OperationKind.INSTALL_MODEL
                ? active.request.optString("modelId") : null;
        for (ModelSpec model : modelCatalog.all()) {
            state.models.add(modelRow(model, recommendedModel, installingModelId));
        }

        String systemPrompt = prefs.systemPrompt();
        SystemPromptSettings.Mode systemPromptMode = prefs.systemPromptMode();
        state.systemPrompt = new CoreRootView.ActionRow(
                systemPrompt.isEmpty()
                        ? t("Встроенный промпт Pi", "Built-in Pi prompt")
                        : systemPromptMode == SystemPromptSettings.Mode.APPEND
                        ? t("Дополнение к промпту", "Prompt addition")
                        : t("Полная замена промпта", "Full prompt replacement"),
                systemPrompt.isEmpty()
                        ? t(
                                "без пользовательских инструкций · нажмите, чтобы изменить",
                                "no custom instructions · tap to edit"
                        )
                        : SystemPromptSettings.byteCount(systemPrompt)
                        + t(" байт · нажмите, чтобы редактировать",
                        " bytes · tap to edit"),
                systemPromptMode == SystemPromptSettings.Mode.REPLACE
                        && !systemPrompt.isEmpty()
                        ? palette.warn
                        : palette.accent,
                this::editSystemPrompt
        );

        state.accessProfileLabel = accessProfile.label;
        state.accessProfileNote = accessProfile.description(uiLanguage);
        if (accessProfile == AccessProfile.AUTONOMOUS) {
            state.accessProfileNote += t(" · осталось ", " · ")
                    + AutonomousGrant.remainingMinutes(
                    prefs.autonomousUntilMs(), System.currentTimeMillis()
            ) + t(" мин", " min remaining");
        }
        for (AccessProfile profile : AccessProfile.values()) {
            if (profile == accessProfile) {
                if (profile == AccessProfile.AUTONOMOUS) {
                    state.accessProfiles.add(new CoreRootView.ActionRow(
                            t("Продлить AUTONOMOUS", "Extend AUTONOMOUS"),
                            t(
                                    "новое явное окно на 30 минут",
                                    "a new explicit 30-minute window"
                            ),
                            palette.warn,
                            () -> changeAccessProfile(AccessProfile.AUTONOMOUS)
                    ));
                }
                continue;
            }
            state.accessProfiles.add(new CoreRootView.ActionRow(
                    t("Доступ → ", "Access → ") + profile.label,
                    profile == AccessProfile.AUTONOMOUS
                            ? t(
                                    "явное согласие на высокий риск",
                                    "explicit consent to high risk"
                            )
                            : profile.description(uiLanguage),
                    profile == AccessProfile.AUTONOMOUS ? palette.warn : palette.accent,
                    () -> changeAccessProfile(profile)
            ));
        }

        state.maintenance.add(new CoreRootView.ActionRow(
                t("Обновить Pi", "Update Pi"),
                t(
                        "восстановить закреплённую сборку и проверить целостность",
                        "restore the pinned build and verify integrity"
                ),
                palette.text, this::updateAgent
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Перезапустить LLM", "Restart LLM"),
                t("перечитать выбранный GGUF", "reload the selected GGUF"),
                palette.text, this::startServer
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Новая сессия", "New session"),
                t(
                        "прошлая уезжает в ~/.pideck/session-archive",
                        "the previous one moves to ~/.pideck/session-archive"
                ),
                palette.text, this::newSession
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Сжать историю", "Compact history"),
                contextUsage != null && contextUsage.known()
                        ? t("сейчас ", "currently ") + contextUsage.percent
                        + t(
                                "% · сохранить решения и освободить контекст",
                                "% · preserve decisions and free context"
                        )
                        : t(
                                "сохранить решения и сократить историю диалога",
                                "preserve decisions and shorten the conversation history"
                        ),
                contextUsage != null && contextUsage.shouldWarn() ? palette.warn : palette.text,
                this::compactSession
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Открыть Termux", "Open Termux"),
                t("runtime-контур деки", "deck runtime environment"),
                palette.text, this::openTermux
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Скопировать команду связи", "Copy link command"),
                t("починить handshake Termux", "repair the Termux handshake"),
                palette.text, this::copyHandshakeAndOpen
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Диагностика операций", "Operation diagnostics"),
                t(
                        "без промптов, ответов, путей и токенов доступа",
                        "excludes prompts, answers, paths, and access tokens"
                ),
                palette.text, this::showOperationDiagnostics
        ));
        state.maintenance.add(new CoreRootView.ActionRow(
                t("Очистить консоль", "Clear console"),
                t("сессия Pi при этом сохраняется", "the Pi session is preserved"),
                palette.text, this::clearConsole
        ));
        if (busy) {
            state.maintenance.add(new CoreRootView.ActionRow(
                    t("Прервать задачу", "Abort task"),
                    t("структурный RPC abort", "structured RPC abort"),
                    palette.errorText, this::abortAgent
            ));
        }

        state.info.add(new CoreRootView.InfoRow(
                t("рабочая папка", "workspace"), workspaceLabel(), palette.text
        ));
        state.info.add(new CoreRootView.InfoRow(
                "termux", termuxEnvironment.installed
                ? termuxEnvironment.version + " / " + termuxEnvironment.sourceLabel()
                : t("не установлен", "not installed"),
                termuxEnvironment.signerTrusted() ? palette.ok : palette.warn
        ));
        state.info.add(new CoreRootView.InfoRow(
                "termux:api",
                termuxEnvironment.apiCompatible
                        ? termuxEnvironment.apiVersion + " / wake-lock"
                        : termuxEnvironment.apiInstalled
                        ? termuxEnvironment.apiVersion + t(" / несовместим", " / incompatible")
                        : t("не установлен", "not installed"),
                termuxEnvironment.apiCompatible ? palette.ok : palette.warn
        ));
        state.info.add(new CoreRootView.InfoRow(
                t("канал управления", "control channel"),
                linkConfirmed ? t("связан", "linked") : t("нет связи", "not linked"),
                linkConfirmed ? palette.accent : palette.warn
        ));
        state.info.add(new CoreRootView.InfoRow(
                "pi runtime",
                prefs.isCoreReady()
                        ? (detectedPiVersion.isBlank() ? t("готов", "ready") : detectedPiVersion)
                        : t("не установлен", "not installed"),
                prefs.isCoreReady() ? palette.ok : palette.warn
        ));
        JSONObject installedPackages = prefs.runtimePackages();
        if (installedPackages.length() > 0) {
            state.info.add(new CoreRootView.InfoRow(
                    "Node.js / Python",
                    installedPackages.optString("nodejs", "—") + " / "
                            + installedPackages.optString("python", "—"), palette.text
            ));
        }
        state.info.add(new CoreRootView.InfoRow(
                t("llm сервер", "llm server"),
                serverReady ? "127.0.0.1:8080" : t("остановлен", "stopped"),
                serverReady ? palette.accent : palette.muted
        ));
        NativeLlamaService.Snapshot nativeState = NativeLlamaService.snapshot(this);
        state.info.add(new CoreRootView.InfoRow(
                "inference",
                nativeState.isStartingOrReady()
                        ? "PiDeck foreground · " + nativeState.profile
                        : serverReady
                        ? t("legacy Termux · нужен restart", "legacy Termux · restart required")
                        : t("остановлен", "stopped"),
                nativeState.isStartingOrReady() ? palette.ok : serverReady ? palette.warn : palette.muted
        ));
        state.info.add(new CoreRootView.InfoRow(
                "rpc bridge",
                bridgeReady ? "authenticated / 127.0.0.1" : t("остановлен", "stopped"),
                bridgeReady ? palette.ok : palette.muted
        ));
        state.info.add(new CoreRootView.InfoRow(
                t("контекст", "context"),
                contextUsage != null && contextUsage.known()
                        ? (contextUsage.estimated ? "≈" : "")
                        + contextUsage.tokens + " / " + contextUsage.contextWindow
                        + " · " + contextUsage.percent + "%"
                        : t("будет измерен после запроса", "measured after the next request"),
                contextUsage != null && contextUsage.shouldWarn() ? palette.warn : palette.muted
        ));
        state.info.add(new CoreRootView.InfoRow(
                t("сеть инструментов", "tool network"),
                agentMode == AgentMode.CHAT
                        ? t("отключена в режиме Чат", "disabled in Chat mode")
                        : accessProfile.toolNetworkPossible
                        ? t("возможна", "possible")
                        : t("нет shell", "no shell"),
                agentMode == AgentMode.CHAT
                        ? palette.ok
                        : accessProfile.toolNetworkPossible ? palette.warn : palette.ok
        ));
        state.info.add(new CoreRootView.InfoRow(
                t("изоляция ОС", "OS isolation"),
                t(
                        "модель: отдельный UID · инструменты: Termux UID",
                        "model: separate UID · tools: Termux UID"
                ),
                palette.warn
        ));
        state.info.add(new CoreRootView.InfoRow(
                t("телефон", "phone"),
                humanBytes(totalRam) + " RAM · " + cpuThreads + " CPU · "
                        + humanBytes(freeStorage) + t(" свободно · ", " free · ")
                        + (isMetered()
                        ? t("сеть тарифицируется", "metered network")
                        : t("сеть без лимита", "unmetered network")),
                palette.muted
        ));

        DeviceProfile device = DeviceProfile.current();
        if (device != null) {
            state.info.add(new CoreRootView.InfoRow("CPU", device.soc + " · " + device.extensions, palette.muted));
            state.info.add(new CoreRootView.InfoRow("GPU", device.gpu + (device.vulkan ? " · Vulkan" : ""), palette.muted));
            state.info.add(new CoreRootView.InfoRow(t("ядра", "cores"), device.cores, palette.muted));
            if (selectedModel.isTarkh()) state.info.add(new CoreRootView.InfoRow(
                    "Tarkh", CpuProfile.supportsI8mm() ? "i8mm" : CpuProfile.supportsDotFp16()
                            ? "DotProd + FP16" : "—", palette.muted));
        }
        if (serverReady && !modelSwitchLocked()) {
            state.stopCoreLabel = t("Остановить ядро", "Stop core");
            state.onStopCore = this::stopServer;
        }
        deck.renderCore(state);
    }

    private CoreRootView.ModelRow modelRow(
            ModelSpec model, ModelSpec recommendedModel, String installingModelId
    ) {
        ModelDownloadManager.State download = modelDownloads.state(model);
        boolean privateReady = nativeModels.isInstalled(model);
        boolean incoming = ModelDownloadManager.isDownloaded(download);
        boolean verified = prefs.isModelVerified(model);
        boolean selected = model.equals(selectedModel);
        String unsupported = engineWarning(model);
        boolean fits = unsupported.isEmpty() && totalRam >= model.minimumAvailableMiB * 1_048_576L;
        boolean recommended = model.equals(recommendedModel);

        String meta = (model.isTarkh() ? t("Эксперимент · ", "Experimental · ") : "")
                + model.humanSize() + t(" · окно ", " · window ") + model.recommendedContext;
        ModelMeasurements.Sample sample = ModelMeasurements.last(this, model);

        ModelLifecycle.Facts facts = new ModelLifecycle.Facts();
        facts.fits = fits;
        facts.privateReady = privateReady;
        facts.selected = selected;
        facts.serverReady = serverReady;
        facts.verifying = verifying && model.id.equals(verifyingModelId);
        facts.installing = model.id.equals(installingModelId);
        facts.downloadActive = download.isActive();
        facts.downloadFailed = download.phase == ModelDownloadManager.Phase.FAILED;
        facts.incoming = incoming;
        facts.verified = verified;
        ModelLifecycle.Stage stage = ModelLifecycle.stage(facts);

        String state;
        int stateColor = palette.muted;
        int percent = -1;
        switch (stage) {
            case NO_RAM -> state = t("не хватит RAM (", "not enough RAM (") + humanBytes(totalRam) + ")";
            case ACTIVE -> {
                state = t("активна", "active");
                stateColor = palette.ok;
            }
            case INSTALLED -> {
                state = t("загружена, готова к запуску", "downloaded, ready to start");
                stateColor = palette.ok;
            }
            case VERIFYING -> {
                state = t("Проверка файла · ", "Verifying file · ") + verificationPercent + "%";
                stateColor = palette.accent;
                percent = verificationPercent;
            }
            case INSTALLING -> {
                state = t("Установка · ", "Installing · ") + installationPercent + "%";
                stateColor = palette.accent;
                percent = installationPercent;
            }
            case DOWNLOADING -> {
                state = t("скачивается · ", "downloading · ")
                        + humanBytes(download.downloadedBytes)
                        + t(" из ", " of ") + humanBytes(download.totalBytes);
                stateColor = palette.accent;
                percent = download.percent();
            }
            case DOWNLOAD_FAILED -> {
                state = t("сбой загрузки: ", "download failed: ")
                        + downloadFailureLabel(download.reason).toLowerCase(Locale.ROOT);
                stateColor = palette.errorText;
            }
            case VERIFIED -> {
                state = t(
                        "проверена, ждёт приватной установки",
                        "verified, waiting for private installation"
                );
                stateColor = palette.warn;
            }
            case INCOMING -> {
                state = t("ждёт проверки SHA-256", "waiting for SHA-256 verification");
                stateColor = palette.warn;
            }
            default -> state = t("не скачана", "not downloaded");
        }

        String actionLabel = null;
        Runnable action = null;
        switch (ModelLifecycle.action(stage, selected)) {
            case SELECT, RESTART -> {
                actionLabel = selected ? t("Запустить", "Start")
                        : t("Выбрать и запустить", "Select and start");
                action = () -> requestServerStart(model, true);
            }
            case CANCEL_DOWNLOAD -> {
                actionLabel = t("Отменить", "Cancel");
                action = () -> {
                    if (!modelSwitchLocked() && modelDownloads.state(model).isActive()) {
                        modelDownloads.cancel(model);
                    }
                    refreshUi();
                };
            }
            case RETRY_DOWNLOAD -> {
                actionLabel = t("Повторить", "Retry");
                action = () -> confirmDownload(model);
            }
            case INSTALL -> {
                actionLabel = t("Установить", "Install");
                action = () -> installPrivateModel(model);
            }
            case VERIFY -> {
                actionLabel = t("Проверить", "Verify");
                action = () -> verifyModel(model);
            }
            case DOWNLOAD -> {
                actionLabel = t("Скачать", "Download");
                action = () -> confirmDownload(model);
            }
            default -> {
            }
        }

        String secondaryLabel = null;
        Runnable secondary = null;
        ModelLifecycle.Secondary sourceAction = ModelLifecycle.secondary(stage, facts);
        switch (sourceAction) {
            case DELETE_SOURCE -> {
                secondaryLabel = modelDownloads.hasExternalDocument(model)
                        ? t("Отключить файл", "Detach file") : t("Удалить исходник", "Delete source");
                secondary = () -> confirmRemoveSource(model);
            }
            case ATTACH_FILE -> {
                secondaryLabel = t("Подключить файл", "Attach file");
                secondary = () -> requestModelDocument(model, PIDECK_FOLDER);
            }
            default -> {
            }
        }

        if (model.isTarkh() && !privateReady && stage != ModelLifecycle.Stage.INSTALLING && fits) {
            state = t("Выделите оба файла · M-Compact и qwen4_ple.tarkh", "Select both files · M-Compact and qwen4_ple.tarkh");
            actionLabel = t("Установить и выбрать", "Install and select");
            action = this::pickTarkh;
            secondaryLabel = null;
            secondary = null;
        }
        if (!unsupported.isEmpty()) {
            state = unsupported;
            stateColor = palette.warn;
            actionLabel = null;
            action = null;
            secondaryLabel = null;
            secondary = null;
        }
        if (modelSwitchLocked()) {
            action = null;
            secondary = null;
        }
        return new CoreRootView.ModelRow(
                model.title,
                meta,
                state,
                stateColor,
                selected,
                recommended,
                fits,
                percent,
                actionLabel,
                action,
                secondaryLabel,
                secondary,
                () -> showModelDetails(model),
                stage,
                sample == null ? "" : sample.summary(uiLanguage),
                sourceAction == ModelLifecycle.Secondary.DELETE_SOURCE
        );
    }

    private void showModelDetails(ModelSpec model) {
        updateCapacity();
        long requiredStorage = nativeModels.isInstalled(model) ? 0
                : model.isTarkh() || modelDownloads.isDownloaded(model)
                ? ModelCatalog.requiredStorageForPrivateInstall(model)
                : ModelCatalog.requiredStorageForFreshInstall(model);
        OperationRecord active = operations.active();
        CoreRootView.ModelRow row = modelRow(model, null,
                active != null && active.kind == OperationKind.INSTALL_MODEL
                        ? active.request.optString("modelId") : null);
        ModelMeasurements.Sample sample = ModelMeasurements.last(this, model);
        String details = (sample == null
                ? t("Для этого окна на телефоне пока нет замеров.",
                    "No measurements on this phone for this context size yet.")
                : sample.details(uiLanguage))
                + (engineWarning(model).isEmpty() ? "" : "\n\n" + engineWarning(model))
                + "\n\n" + t("Из каталога · ", "Catalog · ") + modelNote(model)
                + "\n" + t("Наблюдаемый пик RSS · ", "Observed peak RSS · ")
                + (prefs.measuredPeakBytes(model) > 0 ? humanBytes(prefs.measuredPeakBytes(model)) : "—")
                + "\n\n" + t("Загрузка: ", "Download: ") + model.humanSize()
                + "\n" + t("Порог общей ОЗУ · ", "Minimum total RAM · ")
                + humanBytes(model.minimumAvailableMiB * 1_048_576L)
                + t("\nСейчас свободно RAM: ", "\nRAM available now: ") + humanBytes(availableRam)
                + "\n" + t("Место для установки: ", "Space needed to install: ")
                + humanBytes(requiredStorage)
                + t(" · свободно ", " · free ") + humanBytes(freeStorage)
                + "\n" + t("Контекст в приложении: ", "In-app context: ") + model.recommendedContext
                + "\n" + t("Файл для подключения: ", "File to attach: ") + model.fileName
                + "\n" + t("Лицензия: ", "License: ") + model.licenseSpdx;
        ModelDialogs.details(this, deck.style(), uiLanguage, row, details, () -> {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://huggingface.co/" + model.repo));
            try {
                startActivity(intent);
            } catch (android.content.ActivityNotFoundException error) {
                toast(t("Браузер не установлен", "No browser installed"));
            }
        });
    }

    /** Keep the recommendation stable while its selected model already occupies native RAM. */
    private long recommendationAvailableRam() {
        if (!serverReady || selectedModel == null) return availableRam;
        long activeReservation = prefs.measuredPeakBytes(selectedModel);
        if (activeReservation == 0) activeReservation = selectedModel.estimatedPeakBytes();
        activeReservation = Math.min(activeReservation, Math.max(0L, totalRam - availableRam));
        if (availableRam > Long.MAX_VALUE - activeReservation) return Long.MAX_VALUE;
        return availableRam + activeReservation;
    }

    private String modelNote(ModelSpec model) {
        if (uiLanguage != UiLanguage.ENGLISH) return model.note;
        return switch (model.id) {
            case "lfm2.5-2.6b-qad" ->
                    "Balanced for speed and tools. About 16 tok/s in an SM-S918B test. "
                            + "Reading, editing and running tests were checked.";
            case "qwen3.5-0.8b" ->
                    "For short answers and phones with limited RAM. Try LFM3, LFM2.5 or MiniCPM5 for complex edits.";
            case "lfm3-1.7b-qad" ->
                    "LiquidAI hybrid model with Russian support and Arm i8mm quantization.";
            case "lfm2.5-2.6b-heretic-i1" ->
                    "Separate mradermacher build imported from a local file.";
            case "minicpm5-2b" ->
                    "OpenBMB model with hybrid reasoning and XML tool calls.";
            case "qwen4-tarkh" ->
                    "Experimental ARM64 model. Requires DotProd and FP16. Uses i8mm when available. Select both M-Compact and "
                            + "qwen4_ple.tarkh during import. Requires about 13 GiB after installation.";
            case "nanbeige4.3-3b" ->
                    "Recursive model with 22 layers and two cycles. Designed for multi-step coding.";
            case "qwen3.5-4b-q4_0" ->
                    "Supports Russian, adaptive reasoning and coding tasks on phones with 8–12 GiB of RAM.";
            case "bonsai2-9b" ->
                    "A slower choice for complex questions. Around 3.3 tok/s on the SM-S918B "
                            + "with a cooling fan; exact output and project navigation have "
                            + "been checked. Text only; the full agent suite is not complete yet.";
            default -> model.note;
        };
    }

    private String downloadFailureLabel(int reason) {
        if (uiLanguage != UiLanguage.ENGLISH) {
            return ModelDownloadManager.failureLabel(reason);
        }
        return switch (reason) {
            case android.app.DownloadManager.ERROR_INSUFFICIENT_SPACE ->
                    "not enough storage";
            case android.app.DownloadManager.ERROR_CANNOT_RESUME ->
                    "the server refused to resume";
            case android.app.DownloadManager.ERROR_DEVICE_NOT_FOUND ->
                    "storage is unavailable";
            case android.app.DownloadManager.ERROR_HTTP_DATA_ERROR ->
                    "HTTP error";
            case android.app.DownloadManager.ERROR_TOO_MANY_REDIRECTS ->
                    "too many redirects";
            case android.app.DownloadManager.ERROR_FILE_ALREADY_EXISTS ->
                    "the file already exists";
            default -> String.format(Locale.US, "code %d", reason);
        };
    }

    /** The listing is a Termux round trip, so it is asked for once per visit unless forced. */
    private void listSessions(boolean force) {
        listSessions(force, 0);
    }

    private void listSessions(boolean force, int offset) {
        if (offset < 0) return;
        if (busy || !prefs.isCoreReady() || !termuxEnvironment.canRunCommands()) return;
        if (sessionsRequested && !force) return;
        sessionsRequested = true;
        JSONObject request = json("offset", offset);
        dispatchOperation(
                OperationKind.LIST_SESSIONS,
                request,
                t("Читаю сессии", "Loading sessions"),
                operationId -> termux.runRuntime(
                        operationId, OperationKind.LIST_SESSIONS, "list-sessions", request.toString()
                )
        );
    }

    private void renameSession(String id, String currentTitle) {
        DeckStyle dialogStyle = deck.style();
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(
                dialogStyle.dp(22), dialogStyle.dp(10), dialogStyle.dp(22), dialogStyle.dp(4)
        );
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(currentTitle);
        input.setSelectAllOnFocus(true);
        input.setTextColor(palette.text);
        input.setHintTextColor(palette.muted);
        input.setTextSize(14.5f * dialogStyle.textScale());
        input.setPadding(
                dialogStyle.dp(14), dialogStyle.dp(12), dialogStyle.dp(14), dialogStyle.dp(12)
        );
        input.setBackground(dialogStyle.outlined(palette.cardFill, palette.accent, 7));
        container.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ));
        DeckDialogs.show(
                new AlertDialog.Builder(this)
                        .setTitle(t("Название сессии", "Session name"))
                        .setMessage(t(
                                "Название хранится только на этом телефоне.",
                                "The name is kept on this phone only."
                        ))
                        .setView(container)
                        .setNegativeButton(t("Отмена", "Cancel"), null)
                        .setPositiveButton(t("Сохранить", "Save"), (dialog, which) -> {
                            prefs.setSessionAlias(id, input.getText().toString());
                            renderSessionsRoot();
                        }),
                dialogStyle
        );
    }

    private void archiveSession(String id) {
        if (busy) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return;
        }
        JSONObject request = json("sessionId", id);
        dispatchOperation(
                OperationKind.ARCHIVE_SESSION,
                request,
                t("Переношу сессию в архив", "Archiving the session"),
                operationId -> termux.runRuntime(
                        operationId, OperationKind.ARCHIVE_SESSION, "archive-session",
                        request.toString()
                )
        );
    }

    private void archiveSessions() {
        if (busy) {
            toast(t("Дождитесь завершения текущей операции", "Wait for the current operation to finish"));
            return;
        }
        dispatchOperation(
                OperationKind.ARCHIVE_SESSIONS,
                new JSONObject(),
                t("Архивирую сессии", "Archiving sessions"),
                operationId -> termux.runRuntime(
                        operationId, OperationKind.ARCHIVE_SESSIONS, "archive-sessions", "{}"
                )
        );
    }

    private void confirmClearSessions() {
        if (!canClearSessions()) return;
        String preview = archivedSessionCount >= 0 && sessionsFault.isEmpty()
                ? t("В списке " + sessionCount + " · в архиве " + archivedSessionCount,
                    "In list " + sessionCount + " · archived " + archivedSessionCount) + "\n\n"
                : "";
        DeckDialogs.show(
                new AlertDialog.Builder(this)
                        .setTitle(t("Удалить все сессии?", "Delete all sessions?"))
                        .setMessage(preview + t(
                                "История всех сессий, включая текущую и архив, будет удалена без "
                                        + "возможности восстановления. Откроется пустая сессия.",
                                "All session history, including the current session and archive, will be "
                                        + "permanently deleted. An empty session will open."
                        ))
                        .setNegativeButton(t("Отмена", "Cancel"), null)
                        .setPositiveButton(t("Удалить всё", "Delete all"), (dialog, which) -> {
                            // A turn can start while the confirmation is open: check again at commit.
                            if (!canClearSessions()) return;
                            dispatchOperation(
                                    OperationKind.CLEAR_SESSIONS,
                                    json("confirmDelete", true),
                                    t("Удаляю историю сессий", "Deleting session history"),
                                    operationId -> {
                                        clearingSessionHistory = true;
                                        clearedHistoryBridgeInstance = observedBridgeInstance;
                                        bridgeReady = false;
                                        try {
                                            termux.runRuntime(operationId, OperationKind.CLEAR_SESSIONS,
                                                    "clear-sessions", "{\"confirmDelete\":true}");
                                        } catch (RuntimeException error) {
                                            clearingSessionHistory = false;
                                            clearedHistoryBridgeInstance = null;
                                            throw error;
                                        }
                                    }
                            );
                        }),
                deck.style(),
                true
        );
    }

    private boolean canClearSessions() {
        return !busy && queuedPrompt == null && prefs.isCoreReady()
                && runtimeAssetsCurrent() && termuxEnvironment.canRunCommands();
    }

    private void renderSessionsRoot() {
        SessionsScreen.Input input = new SessionsScreen.Input();
        input.sessions = sessions;
        input.activeSession = prefs.sessionId();
        input.nowMs = System.currentTimeMillis();
        input.canStartNew = bridgeReady && !busy;
        input.canClear = canClearSessions();
        input.fault = sessionsFault;
        input.requested = sessionsRequested;
        input.count = sessionCount;
        input.bytes = sessionBytes;
        input.bytesPartial = sessionBytesPartial;
        input.onLoadMore = !busy && nextSessionOffset >= 0 ? () -> listSessions(true, nextSessionOffset) : null;
        input.aliases = prefs::sessionAlias;
        input.language = uiLanguage;
        deck.renderSessions(SessionsScreen.build(input, new SessionsScreen.Actions() {
            @Override
            public void resume(String id) {
                resumeSession(id);
            }

            @Override
            public void rename(String id, String currentTitle) {
                renameSession(id, currentTitle);
            }

            @Override
            public void archive(String id) {
                archiveSession(id);
            }

            @Override
            public void archiveAll() {
                archiveSessions();
            }

            @Override
            public void clearAll() {
                confirmClearSessions();
            }

            @Override
            public void newSession() {
                MainActivity.this.newSession();
            }
        }));
    }

    /**
     * The bridge keys a session by the UUID the deck handed it, so a listing entry can only be
     * resumed when its name is still one of those.
     */
    private JSONArray recentMessages(String id) {
        for (int index = 0; index < sessions.length(); index++) {
            JSONObject value = sessions.optJSONObject(index);
            if (value != null && id.equals(value.optString("id"))) {
                JSONArray recent = value.optJSONArray("recent");
                return recent == null ? new JSONArray() : recent;
            }
        }
        return new JSONArray();
    }

    private boolean isResumable(String id) {
        return SessionsScreen.isResumable(id);
    }

    private void resumeSession(String id) {
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей операции",
                    "Wait for the current operation to finish"
            ));
            return;
        }
        try {
            prefs.setSessionId(id, true);
            planLedger = PlanLedger.empty();
        } catch (RuntimeException error) {
            toast(t(
                    "Эту сессию нельзя продолжить: ",
                    "This session cannot be resumed: "
            ) + readableException(error));
            return;
        }
        // Pi owns the complete history. Replace the visible tail when switching.
        clearConsole();
        contextUsage = SessionContextUsage.empty(selectedModel.recommendedContext);
        smartCompactionAttemptSession = null;
        smartCompactionAttemptTokens = -1L;
        onTabSelected(TabBarView.TAB_CONSOLE);
        JSONArray recent = recentMessages(id);
        append(ConsoleEntry.Channel.SYSTEM,
                t("Продолжаю сессию ", "Resuming session ") + shortId(id)
                        + (recent.length() == 0
                        ? t(". Её история остаётся в Pi.", ". Its history stays in Pi.")
                        : t(". Последние сообщения:", ". Latest messages:")));
        // The tail is shown, not replayed: Pi already holds the session and sends nothing again.
        for (int index = 0; index < recent.length(); index++) {
            JSONObject message = recent.optJSONObject(index);
            if (message == null) continue;
            String text = message.optString("text", "");
            if (text.isBlank()) continue;
            append("user".equals(message.optString("role"))
                    ? ConsoleEntry.Channel.USER : ConsoleEntry.Channel.AGENT, text);
        }
        transcript.flush();
        if (serverReady) main.post(this::restartBridge);
    }

    private String shortId(String id) {
        if (id == null || id.isEmpty()) return t("без имени", "unnamed");
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    private String messagesLabel(int count) {
        return SessionsScreen.messagesLabel(count, uiLanguage);
    }

    private String sessionsLabel(int count) {
        return SessionsScreen.sessionsLabel(count, uiLanguage);
    }

    private String clockTime(long epochMs) {
        return new java.text.SimpleDateFormat("HH:mm", uiLanguage.locale)
                .format(new java.util.Date(epochMs));
    }

    private String calendarDate(long epochMs) {
        return new java.text.SimpleDateFormat("d MMM", uiLanguage.locale)
                .format(new java.util.Date(epochMs));
    }

    /**
     * Colours are baked into the views as they are built, so the activity is recreated instead of
     * walking the hierarchy. The transcript already lives in preferences, and a result that lands
     * during the restart is recovered from the durable per-operation store in {@link #onResume()}.
     */
    private void switchColorScheme(String schemeId) {
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей команды",
                    "Wait for the current command to finish"
            ));
            return;
        }
        if (palette.id.equals(schemeId)) return;
        prefs.setColorScheme(Palette.forId(schemeId).id);
        transcript.save(deck.entries());
        recreate();
    }

    private void copyHandshakeAndOpen() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("PI//DECK Termux link", HANDSHAKE_COMMAND));
        toast(t(
                "Команда скопирована — вставьте её в Termux",
                "Command copied — paste it into Termux"
        ));
        termux.openTermux();
    }

    private void setBusy(boolean value, String label) {
        busy = value;
        idleCompaction.refresh();
        busyPhase = value && label != null ? label : "";
        deck.setBusy(value, label);
        deck.setStopAvailable(value && isStoppable(operations.active()));
        refreshUi();
        if (!value
                && pendingPromptAfterCompaction == null
                && pendingPromptAfterNewSession == null) {
            main.post(this::dispatchQueuedPrompt);
            scheduleComposerWarmup();
        }
    }

    private void dispatchQueuedPrompt() {
        // A state/event callback may arrive while the choice dialog is open. The dialog owns the
        // queue until one of its buttons resolves it, even if bridge telemetry changes underneath.
        if (busy || queuedPrompt == null || contextWarningDialog != null) return;
        if (!canRunAgent()) {
            // A cold core is not a dead one. The server hands off to the bridge through a posted
            // continuation, so a prompt that arrives between those two steps waits rather than
            // being thrown away; the attempt counter is what keeps a failing warm-up from looping.
            if (canWarmCore() && queuedWarmAttempts < MAX_QUEUED_WARM_ATTEMPTS) {
                queuedWarmAttempts++;
                warmCore();
                return;
            }
            queuedPrompt = null;
            queuedPromptPlanRequested = false;
            queuedWarmAttempts = 0;
            prefs.clearQueuedPrompt();
            deck.setQueueCount(0);
            append(ConsoleEntry.Channel.ERROR,
                    t(
                            "Промпт из очереди не отправлен: ядро больше не готово принимать задачи.",
                            "The queued prompt was not sent because the core is no longer ready."
                    ));
            refreshUi();
            return;
        }
        if (queuedPromptPlanRequested && !canRequestPlan()) {
            queuedPrompt = null;
            queuedPromptPlanRequested = false;
            queuedWarmAttempts = 0;
            prefs.clearQueuedPrompt();
            deck.setQueueCount(0);
            append(ConsoleEntry.Channel.ERROR, t(
                    "План из очереди не отправлен: режим или профиль доступа изменился.",
                    "The queued plan was not sent because the mode or access profile changed."
            ));
            refreshUi();
            return;
        }
        if (needsQueuedContextChoice()) {
            showQueuedLargeContextChoice();
            return;
        }
        dispatchQueuedPromptNow();
    }

    private void dispatchQueuedPromptNow() {
        if (busy || pacingWait || queuedPrompt == null) return;
        if (!canRunAgent()) {
            main.post(this::dispatchQueuedPrompt);
            return;
        }
        if (!prefs.clearQueuedPrompt()) {
            append(ConsoleEntry.Channel.ERROR, t(
                    "Не удалось обновить надёжную очередь; запрос сохранён и не отправлен.",
                    "Could not update the durable queue; the prompt remains saved and unsent."
            ));
            return;
        }
        String prompt = queuedPrompt;
        boolean planRequested = queuedPromptPlanRequested;
        queuedPrompt = null;
        queuedPromptPlanRequested = false;
        queuedWarmAttempts = 0;
        deck.setQueueCount(0);
        warnIfHot();
        paceThermalThenRun(() -> dispatchRpcTurn(prompt, planRequested));
    }

    private void dispatchRpcTurn(String prompt, boolean planRequested) {
        String sessionId = prefs.ensureSessionId();
        OperationRecord operation;
        try {
            operation = operations.begin(
                    OperationKind.AGENT_TURN,
                    requestMetadata(selectedModel.id, prefs.hasSession())
                            .put("sessionId", sessionId)
                            .put("accessProfile", accessProfile.wireName())
                            .put("agentMode", agentMode.wireName())
                            .put("planRequested", planRequested)
            );
            operations.dispatched(operation.operationId);
            pendingRpcPrompt.begin(operation.operationId, prompt);
            // Once Send was tapped this text is no longer a draft. The transcript and operation
            // record own it; keeping a second durable composer copy across process death could
            // invite the user to queue the same prompt while its acceptance is being reconciled.
            pendingComposerDraft = "";
            main.removeCallbacks(persistComposerDraft);
            prefs.setComposerDraft("");
            deck.setComposerDispatchPending(true);
            turnClock.begin(SystemClock.uptimeMillis());
            RuntimeTelemetry.get(this).beginTurn(operation.operationId.toString(),
                    selectedModel.title, turnClock);
            deck.setGenerationSpeed(null);
            enterPhase(TurnPhase.PREPARING, null);
            armWatchdog(operation.operationId, OperationKind.AGENT_TURN);
        } catch (JSONException | RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, safeException(error));
            return;
        }
        io.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("message", prompt);
                payload.put("sessionId", sessionId);
                payload.put("planRequested", planRequested);
                rpc.command(operation.operationId, "PROMPT", payload);
                runOnUiThread(() -> acknowledgeRpcPrompt(operation.operationId));
            } catch (Exception error) {
                runOnUiThread(() -> failRpcDispatch(operation.operationId, error));
            }
        });
    }

    private void startBridge() {
        if (!serverReady || !nativeModels.isInstalled(selectedModel)) return;
        if (busy) {
            requestExpiredUnknownRpcRecovery(this::startBridge);
            return;
        }
        if (!ensureBundledRuntime(true)) return;
        bridgeFault = "";
        String sessionId = prefs.ensureSessionId();
        String systemPrompt = prefs.systemPrompt();
        SystemPromptSettings.Mode systemPromptMode = prefs.systemPromptMode();
        String effectivePromptMode = SystemPromptSettings.effectiveWireMode(
                systemPromptMode, systemPrompt
        );
        String systemPromptSha256 = SystemPromptSettings.sha256Hex(systemPrompt);
        JSONObject request = requestMetadata(selectedModel.id, prefs.hasSession());
        put(request, "accessProfile", accessProfile.wireName());
        put(request, "autonomousUntilMs", accessProfile == AccessProfile.AUTONOMOUS
                ? prefs.autonomousUntilMs() : 0L);
        put(request, "agentMode", agentMode.wireName());
        put(request, "sessionId", sessionId);
        put(request, "systemPromptMode", effectivePromptMode);
        put(request, "systemPromptSha256", systemPromptSha256);
        put(request, "systemPromptBytes", SystemPromptSettings.byteCount(systemPrompt));
        dispatchOperation(
                OperationKind.START_BRIDGE,
                request,
                t("Подключаюсь к Pi", "Connecting to Pi"),
                operationId -> {
                    JSONObject input = runtimeRequest(operationId);
                    put(input, "token", bridgeTokenStore.getOrCreate());
                    put(input, "modelId", selectedModel.id);
                    put(input, "accessProfile", accessProfile.wireName());
                    put(input, "autonomousUntilMs", accessProfile == AccessProfile.AUTONOMOUS
                            ? prefs.autonomousUntilMs() : 0L);
                    put(input, "agentMode", agentMode.wireName());
                    put(input, "sessionId", sessionId);
                    put(input, "port", RpcBridgeClient.DEFAULT_PORT);
                    put(input, "systemPromptMode", systemPromptMode.wireName());
                    put(input, "systemPrompt", systemPrompt);
                    termux.runRuntime(
                            operationId,
                            OperationKind.START_BRIDGE,
                            "bridge-start",
                            input.toString()
                    );
                }
        );
    }

    private void restartBridge() {
        if (busy || !serverReady) return;
        if (bridgeConnected && rpc != null && runtimeAssetsCurrent()) {
            OperationId operationId = OperationId.create();
            String sessionId = prefs.ensureSessionId();
            String systemPrompt = prefs.systemPrompt();
            SystemPromptSettings.Mode systemPromptMode = prefs.systemPromptMode();
            JSONObject body = runtimeRequest(operationId);
            put(body, "modelId", selectedModel.id);
            put(body, "accessProfile", accessProfile.wireName());
            put(body, "autonomousUntilMs", accessProfile == AccessProfile.AUTONOMOUS
                    ? prefs.autonomousUntilMs() : 0L);
            put(body, "agentMode", agentMode.wireName());
            put(body, "sessionId", sessionId);
            put(body, "systemPromptMode", systemPromptMode.wireName());
            put(body, "systemPrompt", systemPrompt);
            setBusy(true, t("Обновляю параметры Pi", "Updating Pi settings"));
            io.execute(() -> {
                try {
                    rpc.reconfigure(body);
                    runOnUiThread(() -> {
                        bridgeReady = true;
                        bridgeConnected = true;
                        bridgeFault = "";
                        setBusy(false, null);
                        appendStatus(t("Pi готов · ", "Pi is ready · ") + accessProfile.label);
                    });
                } catch (Exception ignored) {
                    runOnUiThread(() -> {
                        setBusy(false, null);
                        restartBridgeViaTermux();
                    });
                }
            });
            return;
        }
        restartBridgeViaTermux();
    }

    private void restartBridgeViaTermux() {
        if (busy || !serverReady) return;
        dispatchOperation(
                OperationKind.STOP_BRIDGE,
                json("startBridgeAfter", true),
                t("Переподключаюсь к Pi", "Reconnecting to Pi"),
                operationId -> termux.runRuntime(
                        operationId,
                        OperationKind.STOP_BRIDGE,
                        "bridge-stop",
                        "{}"
                )
        );
    }

    private void startRpcPolling() {
        rpc.startPolling(
                prefs.bridgeInstanceId(),
                prefs.bridgeSequence(),
                new RpcBridgeClient.Listener() {
                    @Override
                    public void onConnected(JSONObject state) {
                        runOnUiThread(() -> handleBridgeState(state));
                    }

                    @Override
                    public void onEvent(BridgeEvent event) {
                        if (!isTerminalBridgeEvent(event)) {
                            runOnUiThread(() -> handleBridgeEvent(event, null));
                            return;
                        }
                        // Drain earlier UI events before persisting the terminal result. Hold the
                        // poller until the result and cursor are committed, preserving event order.
                        CountDownLatch completed = new CountDownLatch(1);
                        runOnUiThread(() -> executeRpcCompletion(() -> {
                            RpcCompletion completion;
                            try {
                                completion = prepareRpcCompletion(event);
                            } catch (RuntimeException error) {
                                completed.countDown();
                                return;
                            }
                            runOnUiThread(() -> {
                                try {
                                    handleBridgeEvent(event, completion);
                                    executeRpcCompletion(() -> {
                                        try {
                                            if (completion != null) {
                                                operations.markConsumed(event.operationId);
                                            }
                                        } catch (RuntimeException error) {
                                            completed.countDown();
                                            return;
                                        }
                                        runOnUiThread(() -> {
                                            prefs.setBridgeCursor(
                                                    event.bridgeInstanceId, event.sequence
                                            );
                                            completed.countDown();
                                        });
                                    }, completed);
                                } catch (RuntimeException error) {
                                    completed.countDown();
                                    throw error;
                                }
                            });
                        }, completed));
                        try {
                            completed.await();
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }

                    @Override
                    public void onEventGap(String bridgeInstanceId, long earliestReceived) {
                        runOnUiThread(() -> handleBridgeGap(bridgeInstanceId, earliestReceived));
                    }

                    @Override
                    public void onDisconnected(String reason) {
                        runOnUiThread(() -> {
                            long now = SystemClock.elapsedRealtime();
                            if (bridgeDisconnectFailures == 0) {
                                bridgeDisconnectedSinceMs = now;
                            }
                            bridgeDisconnectFailures++;
                            if (bridgeDisconnectSurfaced
                                    || !BridgeFaultPolicy.shouldSurfaceDisconnect(
                                    bridgeDisconnectFailures,
                                    now - bridgeDisconnectedSinceMs
                            )) {
                                return;
                            }
                            bridgeDisconnectSurfaced = true;
                            bridgeFault = BridgeFaultPolicy.afterDisconnect(
                                    bridgeConnected,
                                    bridgeReady,
                                    bridgeFault,
                                    reason
                            );
                            bridgeConnected = false;
                            bridgeReady = false;
                            OperationRecord active = operations.active();
                            if (active != null
                                    && (active.kind == OperationKind.AGENT_TURN
                                    || active.kind == OperationKind.NEW_SESSION
                                    || active.kind == OperationKind.COMPACT_SESSION)
                                    && !active.state.isTerminal()
                                    && active.state != OperationState.UNKNOWN) {
                                operations.timeout(active.operationId);
                                busy = true;
                                deck.setBusy(true, t("Уточняю состояние задачи", "Checking task status"));
                            }
                            if (approvalDialog != null) approvalDialog.dismiss();
                            deck.dismissDecision();
                            currentApprovalId = null;
                            refreshUi();
                        });
                    }
                }
        );
    }

    private boolean ignoreClearedHistory(String instanceId) {
        return clearingSessionHistory
                || (clearedHistoryBridgeInstance != null
                && clearedHistoryBridgeInstance.equals(instanceId));
    }

    private void handleBridgeState(JSONObject state) {
        String instanceId = state.optString("bridgeInstanceId", "");
        if (ignoreClearedHistory(instanceId)) return;
        if (instanceId.isBlank()) return;
        bridgeDisconnectFailures = 0;
        bridgeDisconnectedSinceMs = 0L;
        bridgeDisconnectSurfaced = false;
        if (!instanceId.equals(observedBridgeInstance)) {
            observedBridgeInstance = instanceId;
            prefs.setBridgeCursor(instanceId, 0L);
        }
        bridgeConnected = true;
        JSONObject sessionStats = selectedModel.matchesRuntime(state) ? state.optJSONObject("sessionStats") : null;
        contextUsage = SessionContextUsage.parse(
                sessionStats == null ? null : sessionStats.optJSONObject("contextUsage"),
                selectedModel.recommendedContext
        );
        contextCompacting = state.optBoolean("compacting", false);
        boolean sameModel = selectedModel.matchesRuntime(state);
        boolean sameProfile = accessProfile.wireName().equals(state.optString("accessProfile"));
        boolean sameAgentMode = agentMode.wireName().equals(state.optString("agentMode", "agent"));
        String prompt = prefs.systemPrompt();
        String expectedPromptMode = SystemPromptSettings.effectiveWireMode(
                prefs.systemPromptMode(), prompt
        );
        boolean sameSystemPrompt = expectedPromptMode.equals(
                state.optString("systemPromptMode")
        ) && SystemPromptSettings.sha256Hex(prompt).equals(
                state.optString("systemPromptSha256")
        ) && SystemPromptSettings.byteCount(prompt) == state.optInt(
                "systemPromptBytes", -1
        );
        bridgeReady = sameModel && sameProfile && sameAgentMode && sameSystemPrompt;
        if (bridgeReady) {
            bridgeFault = "";
        } else if (!sameModel || !sameProfile || !sameAgentMode) {
            bridgeFault = t(
                    "Режим, профиль или модель bridge изменились; требуется restart.",
                    "The bridge mode, profile, or model changed; restart required."
            );
        } else {
            bridgeFault = t(
                    "Системный промпт bridge устарел; требуется restart.",
                    "The bridge system prompt is stale; restart required."
            );
        }

        JSONObject server = state.optJSONObject("server");
        serverReady = server != null
                && "READY".equals(server.optString("state"))
                && selectedModel.matchesRuntime(server);

        OperationRecord active = operations.active();
        boolean sessionTransitionPending = active != null
                && active.kind == OperationKind.NEW_SESSION
                && !active.state.isTerminal();
        String remoteSession = SessionContract.authoritativeRemoteSession(
                prefs.sessionId(),
                state.optString("sessionId", null),
                sessionTransitionPending
        );
        if (remoteSession != null) {
            prefs.setSessionId(remoteSession, false);
            appendStatus(t(
                    "Курсор сессии восстановлен из состояния bridge.",
                    "The session cursor was restored from bridge state."
            ));
        }
        if (state.has("planLedger")) {
            applyPlanLedger(state.optJSONObject("planLedger"));
        }
        if (active != null) {
            String remoteField = active.kind == OperationKind.NEW_SESSION
                    ? "pendingNewSessionOperationId"
                    : "activeOperationId";
            String remote = state.isNull(remoteField)
                    ? null
                    : state.optString(remoteField, null);
            if (active.operationId.toString().equals(remote)) {
                operations.reconcileRunning(active.operationId);
                if (stallState == null
                        && System.currentTimeMillis() - active.createdAtMs < active.kind.timeoutMs()) {
                    armRestoredWatchdog(active);
                }
                if (active.kind == OperationKind.AGENT_TURN) {
                    acknowledgeRpcPrompt(active.operationId);
                }
                busy = true;
                String phase = active.kind == OperationKind.COMPACT_SESSION
                        ? t("Сжимаю историю", "Compacting history")
                        : contextCompacting
                        ? t("Сжимаю историю", "Compacting history")
                        : !inferencePhase.isBlank()
                        // A periodic state refresh must not overwrite the live tool or phase.
                        ? inferencePhase
                        : t("Задача продолжается", "Task in progress");
                deck.setBusy(true, phase);
                deck.setStopAvailable(isStoppable(active));
                if (active.kind == OperationKind.AGENT_TURN
                        || active.kind == OperationKind.COMPACT_SESSION) {
                    setInferenceActive(true, phase);
                }
            } else if ((active.kind == OperationKind.AGENT_TURN
                    || active.kind == OperationKind.NEW_SESSION
                    || active.kind == OperationKind.COMPACT_SESSION)
                    && active.state == OperationState.UNKNOWN) {
                long bridgeLastSequence = state.optLong("lastSequence", -1L);
                if (SessionContract.mayDeclareTerminalEventMissing(
                        bridgeLastSequence,
                        prefs.bridgeSequence()
                )) {
                    operations.reconcileTerminalMissing(
                            active.operationId,
                            "Bridge has no active turn and no terminal event is available"
                    );
                    cancelWatchdog(active.operationId);
                    closeMissingTurn(active);
                    deck.discardStreaming();
                    releaseRpcPrompt(active.operationId);
                    setBusy(false, null);
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "Bridge подтвердил отсутствие активного turn, но terminal event утрачен. "
                                            + "Операция завершена как FAILED и не повторялась автоматически.",
                                    "The bridge confirmed there is no active turn, but its terminal "
                                            + "event was lost. The operation was marked FAILED and "
                                            + "was not retried automatically."
                            ));
                } else {
                    setBusy(true, t("Восстанавливаю события задачи", "Restoring task events"));
                }
            } else if ((active.kind == OperationKind.AGENT_TURN
                    || active.kind == OperationKind.NEW_SESSION
                    || active.kind == OperationKind.COMPACT_SESSION)
                    && !active.state.isTerminal()
                    && active.state != OperationState.UNKNOWN) {
                operations.timeout(active.operationId);
                setBusy(true, t("Уточняю состояние задачи", "Checking task status"));
            }
        } else if (!contextCompacting && inferenceActive) {
            setInferenceActive(false, "");
        }
        refreshUi();
        if (bridgeReady && bridgeConnected && queuedPrompt != null) {
            main.post(this::dispatchQueuedPrompt);
        }
        idleCompaction.refresh();
    }

    private void handleBridgeGap(String instanceId, long earliestReceived) {
        if (ignoreClearedHistory(instanceId)) return;
        // A gap invalidates the speculative preview. The terminal event remains authoritative and
        // can reconstruct the answer without promoting an incomplete row into the transcript.
        deck.discardStreaming();
        OperationRecord active = operations.active();
        if (active != null && !active.state.isTerminal()) {
            operations.timeout(active.operationId);
            setBusy(true, t("Проверяю пропущенные события", "Checking missing events"));
        }
        append(ConsoleEntry.Channel.ERROR,
                t(
                        "Bridge сообщил EVENT_GAP; выполнена полная сверка состояния. "
                                + "Промпт автоматически не повторялся.",
                        "The bridge reported EVENT_GAP; a full state reconciliation ran. "
                                + "The prompt was not retried automatically."
                ));
        transcript.save(deck.entries());
        prefs.setBridgeCursor(instanceId, Math.max(0L, earliestReceived - 1L));
    }

    private static boolean isTerminalBridgeEvent(BridgeEvent event) {
        return switch (event.type) {
            case TURN_COMPLETED, TURN_FAILED, TURN_ABORTED, SESSION_CREATED,
                    SESSION_COMPACTED, SESSION_COMPACTION_FAILED -> true;
            default -> false;
        };
    }

    private void executeRpcCompletion(Runnable work, CountDownLatch completed) {
        try {
            io.execute(work);
        } catch (RejectedExecutionException ignored) {
            completed.countDown();
        }
    }

    private static final class RpcCompletion {
        final OperationRecord record;
        final boolean ownsUi;

        RpcCompletion(OperationRecord record, boolean ownsUi) {
            this.record = record;
            this.ownsUi = ownsUi;
        }
    }

    private RpcCompletion prepareRpcCompletion(BridgeEvent event) {
        if (event.operationId == null) return null;
        OperationRecord record = operationStore.load(event.operationId);
        if (record == null) return null;
        boolean success = event.type == BridgeEvent.Type.TURN_COMPLETED
                || event.type == BridgeEvent.Type.SESSION_CREATED
                || event.type == BridgeEvent.Type.SESSION_COMPACTED;
        String error = event.payload.optString(
                "error",
                event.type == BridgeEvent.Type.TURN_ABORTED ? "Turn aborted" : "RPC turn failed"
        );
        CommandResult result = new CommandResult(
                event.operationId, record.kind, event.payload.optString("answer"), "",
                success ? 0 : 1, success ? 0 : 1, success ? "" : error,
                event.type == BridgeEvent.Type.TURN_ABORTED
                        ? OperationState.ABORTED
                        : success ? OperationState.COMPLETED : OperationState.FAILED
        );
        try {
            return new RpcCompletion(record, operations.onResult(result));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void showModelProgress(BridgeEvent event) {
        if (event.operationId == null || !event.operationId.equals(operations.activeOperationId())
                || !busy || turnPhase == TurnPhase.TOOL || turnPhase == TurnPhase.REJECTED) return;
        String label;
        if (turnClock.hiddenOutput(SystemClock.uptimeMillis(), event.payload)) {
            updateStreamingRate();
            // A completed prefill can still be displayed when hidden generation starts.
            if (turnPhase != TurnPhase.THINKING && turnPhase != TurnPhase.PREPARING) return;
            label = turnClock.hiddenPhase(uiLanguage);
        } else {
            if (!selectedModel.isTarkh() || turnClock.hasHiddenOutput()
                    || !turnClock.awaitingFirstOutput()) return;
            label = PrefillStatus.label(event.payload, selectedModel.recommendedContext, uiLanguage);
        }
        if (label == null || label.equals(inferencePhase)) return;
        inferencePhase = label;
        deck.setGenerationProgress(label);
    }

    private void handleBridgeEvent(BridgeEvent event, RpcCompletion completion) {
        if (ignoreClearedHistory(event.bridgeInstanceId)) return;
        if (android.util.Log.isLoggable("PiDeckPerf", android.util.Log.DEBUG)) {
            String marker = event.timingMarker();
            if (marker != null) android.util.Log.d("PiDeckPerf", marker);
        }
        observedBridgeInstance = event.bridgeInstanceId;
        if (event.operationId != null
                && stallState != null
                && stallState.progress(event.operationId, System.currentTimeMillis())) {
            scheduleWatchdogCheck();
        }
        boolean refreshState = switch (event.type) {
            case MODEL_OUTPUT_DELTA, MODEL_OUTPUT_REJECTED, MODEL_THINKING_STARTED,
                    TOOL_CALL_REQUESTED,
                    TOOL_CALL_STARTED, TOOL_CALL_COMPLETED, SESSION_STATS_CHANGED,
                    CONTEXT_COMPACTION_STARTED, CONTEXT_COMPACTION_FINISHED,
                    SERVER_STATE_CHANGED, DIAGNOSTIC -> false;
            default -> true;
        };
        switch (event.type) {
            case DIAGNOSTIC -> showModelProgress(event);
            case BRIDGE_READY -> {
                // Journal replay may include another window or the previous model.
                if (!selectedModel.matchesRuntime(event.payload)) break;
                bridgeConnected = true;
                bridgeReady = true;
                bridgeFault = "";
                main.post(this::dispatchQueuedPrompt);
            }
            case BRIDGE_ERROR -> append(
                    ConsoleEntry.Channel.ERROR,
                    "RPC protocol: " + event.payload.optString(
                            "message", t("неизвестная ошибка", "unknown error")
                    )
            );
            case PI_STARTED -> {
                // Journal replay may include another window or the previous model.
                if (!selectedModel.matchesRuntime(event.payload)) break;
                bridgeReady = true;
                main.post(this::dispatchQueuedPrompt);
            }
            case PI_EXITED -> {
                setInferenceActive(false, "");
                if (!event.payload.optBoolean("expected", false)) {
                    append(ConsoleEntry.Channel.ERROR,
                            t(
                                    "Pi RPC child завершился; активный turn не будет повторён.",
                                    "The Pi RPC child exited; the active turn will not be retried."
                            ));
                }
            }
            case TURN_ACCEPTED -> {
                if (event.operationId != null
                        && event.operationId.equals(operations.activeOperationId())) {
                    acknowledgeRpcPrompt(event.operationId);
                    enterPhase(TurnPhase.PREPARING, null);
                }
            }
            case TURN_STARTED, MODEL_THINKING_STARTED -> {
                if (event.operationId != null
                        && event.operationId.equals(operations.activeOperationId())) {
                    enterPhase(TurnPhase.THINKING, null);
                }
            }
            case MODEL_OUTPUT_DELTA -> {
                if (event.operationId != null
                        && event.operationId.equals(operations.activeOperationId())) {
                    String delta = event.payload.optString("delta");
                    if (turnClock.output(SystemClock.uptimeMillis(), delta.length())) {
                        enterPhase(TurnPhase.WRITING, null);
                    }
                    updateStreamingRate();
                    deck.appendStreaming(delta);
                }
            }
            case MODEL_OUTPUT_REJECTED -> {
                if (event.operationId != null
                        && event.operationId.equals(operations.activeOperationId())) {
                    if ("token_limit".equals(event.payload.optString("reason"))) {
                        deck.retainIncompleteStreaming(event.payload.optString("partialAnswer"));
                    } else {
                        deck.discardStreaming();
                    }
                    transcript.save(deck.entries());
                    turnClock.restartOutput(SystemClock.uptimeMillis());
                    deck.setGenerationSpeed(null);
                    if (event.payload.optBoolean("willRetry", false)) {
                        String retryState = "live_tool_required".equals(
                                event.payload.optString("reason"))
                                ? t("Получаю актуальные данные", "Fetching current data")
                                : t("Задача продолжается", "Task in progress");
                        if ("live_tool_required".equals(event.payload.optString("reason"))) {
                            retryState = t(
                                    "Получаю актуальные данные",
                                    "Fetching current data"
                            );
                        }
                        enterPhase(TurnPhase.RETRYING, retryState);
                    } else {
                        enterPhase(TurnPhase.REJECTED, null);
                    }
                }
            }
            case TOOL_CALL_STARTED -> {
                if (event.operationId != null
                        && event.operationId.equals(operations.activeOperationId())) {
                    turnClock.restartOutput(SystemClock.uptimeMillis());
                    deck.setGenerationSpeed(null);
                    deck.flushStreaming();
                    String verb = traceVerb(event.payload.optString("toolName", "tool"));
                    RuntimeTelemetry.get(this).toolEvent(event.operationId.toString(), traceCallId(event), true);
                    String args = event.payload.optString("args", "");
                    String argument = FileResults.isFileAction(verb)
                            ? FileResults.target(args) : traceArgument(args);
                    deck.startTrace(event.operationId.toString(), traceCallId(event), verb, argument);
                    transcript.save(deck.entries());
                    // The row is what makes a long turn legible, so it moves on every event.
                    turnPhase = TurnPhase.TOOL;
                    String operation = dev.pideck.app.ui.TraceFeedView.operation(verb, argument, uiLanguage);
                    deck.setExecutionLabel(operation);
                    setInferenceActive(true, TurnPhase.TOOL.progressLabel(uiLanguage, operation));
                }
            }
            case TOOL_CALL_COMPLETED -> {
                if (event.operationId == null
                        || !event.operationId.equals(operations.activeOperationId())) break;
                RuntimeTelemetry.get(this).toolEvent(event.operationId.toString(), traceCallId(event), false);
                boolean failed = event.payload.optBoolean("isError", false);
                String verification = event.payload.optString("verificationStatus", "");
                String verdict = switch (verification) {
                    case "passed" -> t("тесты прошли", "tests passed");
                    case "failed" -> t("тесты упали", "tests failed");
                    case "no_tests" -> t("нет тестов", "no tests");
                    case "unsupported" -> t("проверка не поддерживается", "unsupported verification");
                    case "timed_out" -> t("время истекло", "timed out");
                    case "cancelled" -> t("отменено", "cancelled");
                    case "output_limit" -> t("лимит вывода", "output limit");
                    case "infra_error" -> t("ошибка окружения", "runner error");
                    default -> "";
                };
                String detail = !verdict.isBlank() ? verdict : failed
                        ? t("ошибка", "error") : t("готово", "done");
                String error = failed ? ConsoleEntry.toolFailure(
                        event.payload.optString("resultPreview", ""),
                        t("Инструмент не выполнил действие.", "The tool could not complete this action.")
                ) : "";
                String verb = traceVerb(event.payload.optString("toolName", "tool"));
                WebSources sources = !failed && verb.equals("web_research")
                        ? WebSources.parse(event.payload.optJSONObject("webSources")) : null;
                if (sources != null) detail = sources.summary(uiLanguage);
                ConsoleEntry.Outcome outcome = failed ? ConsoleEntry.Outcome.FAILED
                        : sources != null && sources.partial() ? ConsoleEntry.Outcome.PARTIAL
                        : switch (verification) {
                            case "passed" -> ConsoleEntry.Outcome.DONE;
                            case "failed", "infra_error", "timed_out" -> ConsoleEntry.Outcome.FAILED;
                            case "cancelled" -> ConsoleEntry.Outcome.CANCELLED;
                            case "" -> Boolean.FALSE.equals(event.payload.opt("isError"))
                                    && !verb.equals("run_tests")
                                    ? ConsoleEntry.Outcome.DONE : ConsoleEntry.Outcome.UNVERIFIED;
                            default -> ConsoleEntry.Outcome.UNVERIFIED;
                        };
                if (outcome == ConsoleEntry.Outcome.UNVERIFIED && verdict.isBlank()) {
                    detail = t("Нет подтверждения", "Unconfirmed");
                }
                if (deck.completeTrace(event.operationId.toString(), traceCallId(event),
                        verb, detail, error, outcome, sources)) {
                    transcript.save(deck.entries());
                }
            }
            case SESSION_STATS_CHANGED -> {
                JSONObject usage = event.payload.optJSONObject("contextUsage");
                if (selectedModel.isTarkh() && usage != null
                        && usage.optInt("contextWindow", -1) != selectedModel.recommendedContext) break;
                contextUsage = SessionContextUsage.parse(usage, selectedModel.recommendedContext);
                refreshUi();
                idleCompaction.refresh();
            }
            case CONTEXT_COMPACTION_STARTED -> {
                contextCompacting = true;
                enterPhase(TurnPhase.COMPACTING, null);
            }
            case CONTEXT_COMPACTION_FINISHED -> {
                contextCompacting = false;
                JSONObject estimatedUsage = new JSONObject();
                if (event.payload.has("estimatedTokensAfter")) {
                    put(estimatedUsage, "tokens", event.payload.optLong("estimatedTokensAfter"));
                    put(estimatedUsage, "contextWindow", selectedModel.recommendedContext);
                    put(estimatedUsage, "estimated", true);
                    contextUsage = SessionContextUsage.parse(
                            estimatedUsage, selectedModel.recommendedContext
                    );
                }
                if (!event.payload.optString("error").isBlank()) {
                    append(
                            ConsoleEntry.Channel.ERROR,
                            t(
                                    "Сжатие истории не завершилось: ",
                                    "History compaction failed: "
                            )
                                    + event.payload.optString("error")
                    );
                } else if (operations.active() != null
                        && operations.active().kind == OperationKind.AGENT_TURN) {
                    setBusy(true, t(
                            "Продолжаю после сжатия", "Continuing after compaction"
                    ));
                }
                refreshUi();
            }
            case APPROVAL_REQUESTED -> showApproval(event);
            case PLAN_STATE_CHANGED -> applyPlanLedger(
                    event.payload.optJSONObject("planLedger")
            );
            case APPROVAL_RESOLVED -> {
                String approvalId = event.payload.optString("approvalId");
                if (approvalId.equals(currentApprovalId)) {
                    // Resolved elsewhere, or expired: the pending affordance goes with it.
                    if (approvalDialog != null) approvalDialog.dismiss();
                    if (deck.hasPendingDecision()) {
                        deck.dismissDecision();
                        currentApprovalId = null;
                        append(ConsoleEntry.Channel.SYSTEM,
                                t(
                                        "Решение больше не ждёт ответа: bridge закрыл запрос по ",
                                        "The decision no longer needs a response: the bridge "
                                                + "closed it due to "
                                )
                                        + event.payload.optString(
                                        "source", t("таймауту", "timeout")
                                ) + ".");
                    }
                }
            }
            case TURN_COMPLETED, TURN_FAILED, TURN_ABORTED, SESSION_CREATED,
                    SESSION_COMPACTED, SESSION_COMPACTION_FAILED ->
                    completeRpcOperation(event, completion);
            default -> {
            }
        }
        if (refreshState) refreshUi();
        // Persist acknowledgement only after the event's UI mutation. A process death may replay
        // an event, but it cannot durably acknowledge a rejection before its preview was removed.
        if (!isTerminalBridgeEvent(event)) {
            prefs.setBridgeCursor(event.bridgeInstanceId, event.sequence);
        }
    }

    private void applyPlanLedger(JSONObject value) {
        planLedger = PlanLedger.parse(value);
        prefs.setPlanLedger(planLedger);
        deck.setPlanLedger(planLedger);
    }

    private void completeRpcOperation(BridgeEvent event, RpcCompletion completion) {
        if (completion == null) return;
        OperationRecord record = completion.record;
        boolean success = event.type == BridgeEvent.Type.TURN_COMPLETED
                || event.type == BridgeEvent.Type.SESSION_CREATED
                || event.type == BridgeEvent.Type.SESSION_COMPACTED;
        String answer = event.payload.optString("answer");
        String error = event.payload.optString(
                "error",
                event.type == BridgeEvent.Type.TURN_ABORTED ? "Turn aborted" : "RPC turn failed"
        );
        if (!completion.ownsUi) {
            boolean recoverableSessionResult = record.kind == OperationKind.NEW_SESSION
                    && SessionContract.mayApplyRecoveredSessionResult(
                            record.uiConsumed,
                            operations.activeOperationId()
                    );
            if (!recoverableSessionResult) {
                return;
            }
        }
        cancelWatchdog(event.operationId);
        if (record.kind == OperationKind.AGENT_TURN) {
            acknowledgeRpcPrompt(event.operationId);
            deck.finishPendingTraces(event.operationId.toString(),
                    event.type == BridgeEvent.Type.TURN_ABORTED
                            ? t("Отменено", "Cancelled") : t("Нет результата", "No result"));
        }
        setBusy(false, null);
        thermalWarned = false;
        // A turn that ended can no longer be waiting on a decision.
        deck.dismissDecision();
        currentApprovalId = null;
        if (record.kind == OperationKind.NEW_SESSION) {
            if (success) {
                String actualSession = event.payload.optString("sessionId", event.sessionId);
                try {
                    prefs.setSessionId(actualSession, false);
                } catch (RuntimeException ignored) {
                    prefs.startNewSession();
                }
                showNewSession();
                String pending = pendingPromptAfterNewSession;
                boolean pendingPlan = pendingPlanAfterNewSession;
                pendingPromptAfterNewSession = null;
                pendingPlanAfterNewSession = false;
                if (pending != null) main.post(() -> sendPromptNow(pending, pendingPlan));
            } else {
                pendingPromptAfterNewSession = null;
                pendingPlanAfterNewSession = false;
                deck.setComposerDispatchPending(false);
                append(ConsoleEntry.Channel.ERROR, error);
            }
        } else if (record.kind == OperationKind.AGENT_TURN) {
            GenerationSpeed exactSpeed = GenerationSpeed.fromTerminal(event.payload);
            String turnStats = RuntimeTelemetry.get(this).finishTurn(record.operationId.toString(), exactSpeed);
            if (event.type == BridgeEvent.Type.TURN_COMPLETED) {
                ModelMeasurements.record(this, selectedModel, exactSpeed);
                prefs.setHasSession(true);
                deck.finishStreaming(answer, exactSpeed, turnStats);
                transcript.save(deck.entries());
            } else if (event.type == BridgeEvent.Type.TURN_ABORTED) {
                deck.discardStreaming();
                append(ConsoleEntry.Channel.SYSTEM, t(
                        "Pi turn подтверждённо остановлен.",
                        "The Pi turn was confirmed stopped."
                ));
            } else {
                prefs.setHasSession(true);
                if (!answer.isBlank()) deck.finishStreaming(answer, exactSpeed, turnStats);
                else deck.discardStreaming();
                append(ConsoleEntry.Channel.ERROR,
                        t(
                                "Не удалось завершить ответ.\n",
                                "Could not complete the answer.\n"
                        ) + error);
            }
            deck.setGenerationSpeed(event.type == BridgeEvent.Type.TURN_COMPLETED ? exactSpeed : null);
            turnClock.end();
        } else if (record.kind == OperationKind.COMPACT_SESSION) {
            contextCompacting = false;
            if (success) {
                long before = event.payload.optLong("tokensBefore", -1L);
                long after = event.payload.optLong("estimatedTokensAfter", -1L);
                if (after >= 0L) {
                    JSONObject estimated = new JSONObject();
                    put(estimated, "tokens", after);
                    put(estimated, "contextWindow", selectedModel.recommendedContext);
                    put(estimated, "estimated", true);
                    contextUsage = SessionContextUsage.parse(
                            estimated, selectedModel.recommendedContext
                    );
                }
                append(
                        ConsoleEntry.Channel.SYSTEM,
                        before >= 0L && after >= 0L
                                ? t("История сжата: ", "History compacted: ")
                                + before + " → ≈" + after
                                + t(
                                        " токенов. Следующие ответы начнутся быстрее.",
                                        " tokens. Subsequent answers will start faster."
                                )
                                : t(
                                        "История сжата. Следующие ответы начнутся быстрее.",
                                        "History compacted. Subsequent answers will start faster."
                                )
                );
                String pending = pendingPromptAfterCompaction;
                boolean pendingPlan = pendingPlanAfterCompaction;
                pendingPromptAfterCompaction = null;
                pendingPlanAfterCompaction = false;
                if (pending != null) main.post(() -> sendPromptNow(pending, pendingPlan));
                else deck.setComposerDispatchPending(false);
            } else {
                pendingPromptAfterCompaction = null;
                pendingPlanAfterCompaction = false;
                deck.setComposerDispatchPending(false);
                append(ConsoleEntry.Channel.ERROR, t(
                        "Историю сжать не удалось.\n",
                        "History compaction failed.\n"
                ) + error);
            }
        }
        if (record.kind == OperationKind.AGENT_TURN
                || record.kind == OperationKind.COMPACT_SESSION) {
            setInferenceActive(false, "");
        }
        if (record.kind == OperationKind.AGENT_TURN) {
            idleCompaction.refresh();
        }
    }

    private void showApproval(BridgeEvent event) {
        JSONObject decision = event.payload.optJSONObject("decision");
        boolean planDecision = decision != null && "plan".equals(decision.optString("kind"));
        if (event.operationId == null
                || !event.operationId.equals(operations.activeOperationId())) {
            sendApproval(event, false);
            return;
        }
        if (approvalDialog != null) approvalDialog.dismiss();
        String approvalId = event.payload.optString("approvalId");
        if (approvalId.isBlank()) return;

        if (planDecision) {
            if (!canRequestPlan()) {
                sendApproval(event, false);
                return;
            }
            showPlanDecision(event, approvalId, decision);
            return;
        }
        if (decision != null && "ping".equals(decision.optString("kind"))) {
            showPingDecision(event, approvalId, decision.optString("host"));
            return;
        }
        if (accessProfile != AccessProfile.CONFIRM_CHANGES) {
            sendApproval(event, false);
            return;
        }
        if (decision != null && "overwrite".equals(decision.optString("kind"))) {
            showOverwriteDecision(event, approvalId, decision);
            return;
        }
        currentApprovalId = approvalId;
        deck.signalDecision(approvalId);
        AtomicBoolean responded = new AtomicBoolean(false);
        approvalDialog = new AlertDialog.Builder(this)
                .setTitle(event.payload.optString(
                        "title", t("Разрешить изменение?", "Allow this change?")
                ))
                .setMessage(event.payload.optString("message")
                        + "\n\nOperation: " + event.operationId
                        + "\nSession: "
                        + (event.sessionId == null ? "none" : event.sessionId)
                        + t(
                                "\n\nОдноразовое разрешение истекает через 30 секунд.",
                                "\n\nThis one-time permission expires in 30 seconds."
                        ))
                .setNegativeButton(t("Запретить", "Deny"), (dialog, which) -> {
                    if (responded.compareAndSet(false, true)) sendApproval(event, false);
                })
                .setPositiveButton(t(
                        "Разрешить один раз", "Allow once"
                ), (dialog, which) -> {
                    if (responded.compareAndSet(false, true)) sendApproval(event, true);
                })
                .setOnCancelListener(dialog -> {
                    if (responded.compareAndSet(false, true)) sendApproval(event, false);
                })
                .create();
        approvalDialog.setOnDismissListener(dialog -> {
            approvalDialog = null;
            currentApprovalId = null;
        });
        approvalDialog.show();
        DeckDialogs.apply(approvalDialog, deck.style());
    }

    private boolean canPing(BridgeEvent event, String host) {
        OperationRecord active = operations.active();
        return active != null && active.kind == OperationKind.AGENT_TURN
                && active.operationId.equals(event.operationId) && !active.state.isTerminal()
                && active.state != OperationState.ABORT_REQUESTED
                && !active.request.optBoolean("planRequested", false)
                && agentMode == AgentMode.AGENT && accessProfile != AccessProfile.READ_ONLY
                && (accessProfile != AccessProfile.AUTONOMOUS || prefs.accessProfile() == accessProfile)
                && AndroidPing.validHost(host) && (pendingPing == null || pendingPing.isDone());
    }

    private void showPingDecision(BridgeEvent event, String id, String host) {
        // Leave 15 seconds for the bounded command and RPC delivery after the decision.
        long remaining = event.payload.optLong("expiresAtEpochMs") - System.currentTimeMillis() - 15_000L;
        if (!canPing(event, host) || remaining <= 0) {
            sendApproval(event, false);
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + Math.min(remaining, 30_000L);
        currentApprovalId = id;
        deck.signalDecision(id);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(t("Проверить пинг до ", "Ping ") + host + "?")
                .setMessage(t(
                        "PI//DECK отправит 4 пакета ICMP через сеть приложения. Если VPN включён только для Termux, проверка пройдёт вне этого VPN.",
                        "PI//DECK will send 4 ICMP packets on its own network. A VPN covering only Termux will not carry this traffic."))
                .setNegativeButton(t("Запретить", "Deny"), (d, w) -> sendApproval(event, false))
                .setPositiveButton(t("Разрешить один раз", "Allow once"), (d, w) -> {
                    if (!id.equals(currentApprovalId) || !canPing(event, host)
                            || SystemClock.elapsedRealtime() >= deadline) {
                        sendApproval(event, false);
                        return;
                    }
                    UiLanguage language = uiLanguage;
                    pendingPing = io.submit(() -> {
                        if (SystemClock.elapsedRealtime() >= deadline) {
                            deliverApproval(event, false, null);
                            return;
                        }
                        String result = AndroidPing.run(host, language);
                        if (!Thread.currentThread().isInterrupted()) deliverApproval(event, true, result);
                    });
                })
                .setOnCancelListener(d -> sendApproval(event, false))
                .create();
        Runnable expire = () -> { if (dialog.isShowing()) dialog.cancel(); };
        dialog.setOnDismissListener(d -> {
            main.removeCallbacks(expire);
            if (approvalDialog == dialog) {
                approvalDialog = null;
                currentApprovalId = null;
            }
        });
        approvalDialog = dialog;
        dialog.show();
        DeckDialogs.apply(dialog, deck.style());
        main.postDelayed(expire, Math.min(remaining, 30_000L));
    }

    private void showPlanDecision(
            BridgeEvent event, String approvalId, JSONObject decision
    ) {
        currentApprovalId = approvalId;
        PlanDecisionCardView.Decision model = new PlanDecisionCardView.Decision(
                approvalId,
                decision.optString("reason", "")
        );
        JSONArray preview = decision.optJSONArray("preview");
        for (int index = 0; preview != null
                && index < preview.length()
                && model.steps.size() < PlanLedger.MAX_ITEMS; index++) {
            String step = preview.optString(index, "").trim();
            if (!step.isBlank()) model.steps.add(step);
        }
        if (model.steps.isEmpty()) {
            currentApprovalId = null;
            sendApproval(event, false);
            return;
        }
        AtomicBoolean responded = new AtomicBoolean(false);
        deck.addPlanDecision(model, (id, confirmed) -> {
            if (!responded.compareAndSet(false, true)) return;
            currentApprovalId = null;
            sendApproval(event, confirmed);
            append(ConsoleEntry.Channel.SYSTEM, confirmed
                    ? t(
                            "План подтверждён; начинаю исполнение.",
                            "Plan approved; execution is starting."
                    )
                    : t(
                            "План оставлен без исполнения.",
                            "The plan was left unexecuted."
                    ));
            refreshUi();
        });
        transcript.save(deck.entries());
        refreshUi();
    }

    /**
     * A pending overwrite is a decision, not an interruption: it is drawn where the agent stopped
     * rather than thrown over the transcript as a dialog, and the turn simply waits.
     *
     * <p>Turning off «спрашивать» in ЯДРО only ever silences files the agent created in this same
     * session — the gate still asks about everything else, and about every shell command.
     */
    private void showOverwriteDecision(
            BridgeEvent event, String approvalId, JSONObject decision
    ) {
        boolean selfCreated = decision.optBoolean("selfCreated", false);
        if (selfCreated && !prefs.askBeforeOverwrite()) {
            sendApproval(event, true);
            return;
        }
        currentApprovalId = approvalId;
        DecisionCardView.Decision model = new DecisionCardView.Decision(
                approvalId,
                decision.optString("path", ""),
                decision.optString("reason", ""),
                decision.optInt("addedLines", 0),
                decision.optInt("removedLines", 0),
                selfCreated
        );
        JSONArray preview = decision.optJSONArray("preview");
        for (int index = 0; preview != null && index < preview.length(); index++) {
            String line = preview.optString(index, "");
            if (!line.isBlank()) model.preview.add(line);
        }
        AtomicBoolean responded = new AtomicBoolean(false);
        deck.addDecision(model, (id, confirmed) -> {
            if (!responded.compareAndSet(false, true)) return;
            currentApprovalId = null;
            sendApproval(event, confirmed);
            append(ConsoleEntry.Channel.SYSTEM, confirmed
                    ? t("Разрешил перезаписать ", "Allowed overwrite of ")
                    + model.fileName() + "."
                    : t("Оставил ", "Left ") + model.fileName()
                    + t(" без изменений.", " unchanged."));
            refreshUi();
        });
        transcript.save(deck.entries());
        refreshUi();
    }

    private void sendApproval(BridgeEvent event, boolean confirmed) {
        io.execute(() -> deliverApproval(event, confirmed, null));
    }

    private void deliverApproval(BridgeEvent event, boolean confirmed, String pingResult) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("approvalId", event.payload.getString("approvalId"));
            payload.put("confirmed", confirmed);
            if (pingResult != null) payload.put("pingResult", pingResult);
            rpc.command(event.operationId, "APPROVAL_DECISION", payload);
        } catch (Exception error) {
            runOnUiThread(() -> append(ConsoleEntry.Channel.ERROR, t(
                    "Не удалось передать ответ. По истечении срока запрос будет отклонён.",
                    "Could not deliver the response. The request will expire."
            )));
        }
    }

    private void closeMissingTurn(OperationRecord record) {
        if (record == null || record.kind != OperationKind.AGENT_TURN) return;
        RuntimeTelemetry.get(this).finishTurn(record.operationId.toString(), null);
        turnClock.end();
        setInferenceActive(false, "");
    }

    private void failRpcDispatch(OperationId operationId, Exception error) {
        OperationRecord record = operationStore.load(operationId);
        boolean definitive = RpcBridgeClient.isDefinitiveCommandRejection(error);
        boolean ownsUi;
        try {
            ownsUi = definitive
                    ? operations.dispatchFailedIfActive(operationId, safeException(error))
                    : operations.dispatchUnknownIfActive(operationId);
        } catch (RuntimeException ignored) {
            ownsUi = false;
        }
        if (!ownsUi) return;
        if (!definitive) {
            setBusy(true, t("Уточняю состояние задачи", "Checking task status"));
            append(ConsoleEntry.Channel.SYSTEM,
                    t(
                            "Bridge мог принять RPC-команду, но подтверждение потеряно. "
                                    + "Сверяю журнал и состояние; запрос не повторяется.",
                            "The bridge may have accepted the RPC command, but its acknowledgement "
                                    + "was lost. Reconciling the journal and state; the command "
                                    + "will not be retried."
                    ));
            return;
        }

        cancelWatchdog(operationId);
        closeMissingTurn(record);
        releaseRpcPrompt(operationId);
        if (record != null && (record.kind == OperationKind.AGENT_TURN
                || record.kind == OperationKind.COMPACT_SESSION)) {
            setInferenceActive(false, "");
        }
        if (record != null && record.kind == OperationKind.COMPACT_SESSION) {
            contextCompacting = false;
            pendingPromptAfterCompaction = null;
            pendingPlanAfterCompaction = false;
        }
        if (record != null && record.kind == OperationKind.NEW_SESSION) {
            pendingPromptAfterNewSession = null;
            pendingPlanAfterNewSession = false;
        }
        setBusy(false, null);
        append(ConsoleEntry.Channel.ERROR,
                t(
                        "RPC-команда не принята; автоматического повтора не было.\n",
                        "The RPC command was not accepted; it was not retried automatically.\n"
                )
                        + safeException(error));
    }

    private void acknowledgeRpcPrompt(OperationId operationId) {
        String prompt = pendingRpcPrompt.acknowledge(operationId);
        if (prompt != null) {
            deck.acknowledgePrompt(prompt);
            pendingComposerDraft = "";
            main.removeCallbacks(persistComposerDraft);
            prefs.setComposerDraft("");
        }
    }

    private void releaseRpcPrompt(OperationId operationId) {
        if (pendingRpcPrompt.release(operationId)) {
            deck.setComposerDispatchPending(false);
        }
    }

    private void changeAccessProfile(AccessProfile target) {
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей операции",
                    "Wait for the current operation to finish"
            ));
            return;
        }
        if (target == accessProfile && target != AccessProfile.AUTONOMOUS) {
            toast(t("Профиль уже активен", "This profile is already active"));
            return;
        }
        if (target == AccessProfile.AUTONOMOUS) {
            DeckDialogs.show(
                    new AlertDialog.Builder(this)
                            .setTitle(target == accessProfile
                                    ? t("Продлить AUTONOMOUS?", "Extend AUTONOMOUS?")
                                    : t("Включить AUTONOMOUS?", "Enable AUTONOMOUS?"))
                            .setMessage(t(
                                    "Агент может выполнять shell-команды и изменять любые файлы, "
                                            + "доступные пользователю Termux. Workspace-ограничение не является "
                                            + "системной песочницей. Доступ истечёт через 30 минут; "
                                            + "уже начатая задача не будет оборвана.",
                                    "The agent may run shell commands and modify any files available "
                                            + "to the Termux user. The workspace boundary is not an OS sandbox. "
                                            + "Access expires after 30 minutes; a task already in progress is not interrupted."
                            ))
                            .setNegativeButton(t("Отмена", "Cancel"), null)
                            .setPositiveButton(t(
                                    "Понимаю риск", "I understand the risk"
                            ), (dialog, which) ->
                                    applyAccessProfile(target)),
                    deck.style(),
                    true
            );
            return;
        }
        applyAccessProfile(target);
    }

    private void changeAgentMode(AgentMode target) {
        if (busy) {
            toast(t(
                    "Дождитесь завершения текущей операции",
                    "Wait for the current operation to finish"
            ));
            return;
        }
        if (target == agentMode) return;
        agentMode = target;
        prefs.setAgentMode(target);
        bridgeReady = false;
        bridgeConnected = false;
        bridgeFault = "";
        append(
                ConsoleEntry.Channel.SYSTEM,
                target == AgentMode.CHAT
                        ? t(
                                "Режим → Чат. Инструменты отключены, ответы начнутся быстрее.",
                                "Mode → Chat. Tools are disabled, so answers start faster."
                        )
                        : t(
                                "Режим → Агент. Инструменты доступны по выбранному профилю.",
                                "Mode → Agent. Tools are available under the selected profile."
                        )
        );
        if (serverReady) main.post(this::startBridge);
        else refreshUi();
    }

    private void applyAccessProfile(AccessProfile target) {
        if (target == AccessProfile.AUTONOMOUS) {
            prefs.grantAutonomous(System.currentTimeMillis());
        } else {
            prefs.setAccessProfile(target);
        }
        accessProfile = prefs.accessProfile();
        bridgeReady = false;
        bridgeConnected = false;
        bridgeFault = "";
        append(ConsoleEntry.Channel.SYSTEM,
                t("Профиль доступа → ", "Access profile → ") + target.label + ".");
        if (serverReady) main.post(this::startBridge);
        else refreshUi();
    }

    private void showOperationDiagnostics() {
        DeckDialogs.show(
                new AlertDialog.Builder(this)
                        .setTitle(t("Последние операции", "Recent operations"))
                        .setMessage(DiagnosticReport.operationSummary(operationStore.list()))
                        .setNegativeButton(t("Закрыть", "Close"), null)
                        .setPositiveButton(t("Экспорт JSON", "Export JSON"), (dialog, which) ->
                                exportDiagnosticReport()),
                deck.style()
        );
    }

    private void exportDiagnosticReport() {
        String versionName = "unknown";
        long versionCode = -1L;
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(
                    getPackageName(), 0
            );
            if (info.versionName != null) versionName = info.versionName;
            versionCode = Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        JSONObject facts = new JSONObject();
        put(facts, "appVersion", versionName);
        put(facts, "versionCode", versionCode);
        put(facts, "device", Build.MANUFACTURER + " " + Build.MODEL);
        put(facts, "sdk", Build.VERSION.SDK_INT);
        put(facts, "modelId", selectedModel.id);
        put(facts, "accessProfile", accessProfile.wireName());
        put(facts, "autonomousUntilMs", accessProfile == AccessProfile.AUTONOMOUS
                ? prefs.autonomousUntilMs() : 0L);
        put(facts, "termuxVersion", termuxEnvironment.version);
        put(facts, "termuxSource", termuxEnvironment.source.name());
        put(facts, "termuxApiVersion", termuxEnvironment.apiVersion);
        put(facts, "termuxLink", linkConfirmed);
        put(facts, "runtimeInstalled", prefs.isCoreReady());
        put(facts, "serverState", NativeLlamaService.snapshot(this).state);
        put(facts, "bridgeReady", bridgeReady);
        put(facts, "bridgeConnected", bridgeConnected);
        put(facts, "busy", busy);
        put(facts, "lowMemory", lowMemory);
        put(facts, "availableRamBytes", availableRam);
        put(facts, "freeStorageBytes", freeStorage);
        put(facts, "thermalStatus", currentThermalStatus());
        Float headroom = ThermalHeadroom.read();
        if (headroom != null) put(facts, "thermalHeadroom", headroom);
        DeviceProfile hardware = DeviceProfile.current();
        if (hardware != null) {
            put(facts, "soc", hardware.soc);
            put(facts, "gpu", hardware.gpu);
            put(facts, "cpuFeatures", hardware.extensions);
            put(facts, "cpuTopology", hardware.cores);
        }
        put(facts, "measuredPeakRssBytes", prefs.measuredPeakBytes(selectedModel));
        pendingDiagnosticReport = DiagnosticReport.create(
                facts,
                prefs.runtimePackages(),
                operationStore.list(),
                System.currentTimeMillis()
        ).toString() + "\n";
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json")
                .putExtra(Intent.EXTRA_TITLE,
                        "pideck-diagnostics-" + versionName + ".json");
        startActivityForResult(create, REQUEST_DIAGNOSTIC_DOCUMENT);
    }

    private void writeDiagnosticReport(int resultCode, Intent data) {
        String report = pendingDiagnosticReport;
        pendingDiagnosticReport = null;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            toast(t("Экспорт отменён", "Export cancelled"));
            return;
        }
        if (report == null) {
            toast(t("Диагностический отчёт устарел", "Diagnostic report expired"));
            return;
        }
        try (OutputStream output = getContentResolver().openOutputStream(data.getData(), "wt")) {
            if (output == null) throw new IOException("Document provider returned no stream");
            output.write(report.getBytes(StandardCharsets.UTF_8));
            output.flush();
            toast(t("Диагностика сохранена", "Diagnostics saved"));
        } catch (IOException | RuntimeException error) {
            toast(t("Не удалось сохранить диагностику", "Could not save diagnostics"));
        }
    }

    private int currentThermalStatus() {
        if (Build.VERSION.SDK_INT < 29) return 0;
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        return power == null ? PowerManager.THERMAL_STATUS_NONE
                : power.getCurrentThermalStatus();
    }

    private void reconcileExpiredAccessGrant() {
        AccessProfile effective = prefs.accessProfile();
        if (accessProfile == AccessProfile.AUTONOMOUS
                && effective != AccessProfile.AUTONOMOUS) {
            accessProfile = effective;
            accessGrantRestartPending = serverReady;
            bridgeReady = false;
            bridgeConnected = false;
            bridgeFault = "";
            append(ConsoleEntry.Channel.SYSTEM, t(
                    "Окно AUTONOMOUS истекло; профиль → CONFIRM CHANGES.",
                    "The AUTONOMOUS window expired; profile → CONFIRM CHANGES."
            ));
        }
        if (accessGrantRestartPending && !busy && serverReady) {
            accessGrantRestartPending = false;
            main.post(this::restartBridge);
        }
    }

    @FunctionalInterface
    private interface OperationDispatch {
        void run(OperationId operationId);
    }

    private void dispatchOperation(
            OperationKind kind,
            JSONObject request,
            String busyLabel,
            OperationDispatch dispatch
    ) {
        OperationRecord operation;
        try {
            operation = operations.begin(kind, request);
        } catch (RuntimeException error) {
            append(ConsoleEntry.Channel.ERROR, readableException(error));
            return;
        }
        setBusy(true, busyLabel);
        try {
            operations.dispatched(operation.operationId);
            dispatch.run(operation.operationId);
            armWatchdog(operation.operationId, kind);
        } catch (RuntimeException error) {
            operations.dispatchFailed(operation.operationId, readableException(error));
            setBusy(false, null);
            append(ConsoleEntry.Channel.ERROR, readableException(error));
        }
    }

    private JSONObject requestMetadata(String modelId, boolean continuingSession) {
        JSONObject value = new JSONObject();
        try {
            value.put("modelId", modelId == null ? JSONObject.NULL : modelId);
            value.put("agentMode", agentMode.wireName());
            String sessionId = continuingSession ? prefs.sessionId() : null;
            value.put("sessionId", sessionId == null ? JSONObject.NULL : sessionId);
        } catch (JSONException ignored) {
        }
        return value;
    }

    private ModelSpec modelForOperation(OperationId operationId) {
        OperationRecord record = operationStore.load(operationId);
        if (record == null) return null;
        String modelId = record.request.optString("modelId", "");
        return modelCatalog.byId(modelId).orElse(null);
    }

    private JSONObject runtimeRequest(OperationId operationId) {
        JSONObject value = new JSONObject();
        if (selectedModel.isTarkh()) put(value, "tarkhContext", selectedModel.recommendedContext);
        put(value, "schemaVersion", 1);
        put(value, "operationId", operationId.toString());
        return value;
    }

    private JSONObject json(String key, Object value) {
        JSONObject result = new JSONObject();
        put(result, key, value);
        return result;
    }

    private JSONObject json(String firstKey, Object firstValue, String secondKey, Object secondValue) {
        JSONObject result = json(firstKey, firstValue);
        put(result, secondKey, secondValue);
        return result;
    }

    private void put(JSONObject target, String key, Object value) {
        try {
            target.put(key, value);
        } catch (JSONException error) {
            throw new IllegalStateException("Could not build bounded command JSON", error);
        }
    }

    private boolean runtimeState(CommandResult result, String expectedState) {
        if (!result.isSuccess()) return false;
        JSONObject value = RuntimeScripts.finalJsonObject(result.stdout);
        return value != null
                && value.optInt("schemaVersion", -1) == 1
                && value.optBoolean("ok", false)
                && expectedState.equals(value.optString("state"));
    }

    private String runtimeError(CommandResult result) {
        JSONObject value = RuntimeScripts.finalJsonObject(result.stdout);
        if (value != null) {
            JSONObject error = value.optJSONObject("error");
            if (error != null) {
                String code = error.optString("code", "RUNTIME_ERROR");
                String message = error.optString("message", "Termux runtime error");
                return code + ": " + message;
            }
        }
        return clean(result.usefulError());
    }

    /**
     * The workspace is fixed by the Termux-side runtime scripts, so the deck shows where the
     * agent is confined rather than offering to move it.
     */
    private String workspaceLabel() {
        return TermuxBridge.WORKSPACE.replace(TermuxBridge.HOME, "~");
    }

    /** The gate renames the mutating built-ins; the trace shows the verb the user recognises. */
    private static String traceCallId(BridgeEvent event) {
        return event.payload.isNull("toolCallId") ? "" : event.payload.optString("toolCallId", "");
    }

    private String traceVerb(String toolName) {
        String verb = toolName == null ? "tool" : toolName.trim();
        if (verb.startsWith("pideck_")) verb = verb.substring("pideck_".length());
        if ("edit_text".equals(verb) || "replace_lines".equals(verb)) return "edit";
        return verb.isEmpty() ? "tool" : verb;
    }

    /**
     * The trace shows one argument, not the whole call: whichever field names what was touched,
     * falling back to the raw payload when the tool is one the deck does not know.
     */
    private String traceArgument(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) return "";
        String value = rawArgs.trim();
        try {
            JSONObject parsed = new JSONObject(value);
            for (String key : new String[]{"path", "file", "filePath", "command", "pattern", "query", "host",
                    "request", "location", "capability"}) {
                String candidate = parsed.optString(key, "");
                if (!candidate.isBlank()) {
                    value = candidate;
                    if (key.equals("request") && candidate.matches("(?i)^https?://.*")) {
                        android.net.Uri url = android.net.Uri.parse(candidate);
                        String host = url.getHost();
                        value = host == null ? "" : url.getScheme() + "://" + host;
                    }
                    break;
                }
            }
        } catch (JSONException ignored) {
            // Not an object; the bounded text the bridge sent is the best we have.
        }
        value = clean(value).replace('\n', ' ').trim();
        return value.length() > 160 ? value.substring(0, 160) + "…" : value;
    }

    private void append(ConsoleEntry.Channel channel, String text) {
        String normalized = text == null ? "" : text.trim();
        if (normalized.isBlank()) return;
        deck.addEntry(new ConsoleEntry(channel, normalized));
        transcript.save(deck.entries());
    }

    private void updateCapacity() {
        ActivityManager manager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        totalRam = memory.totalMem;
        availableRam = memory.availMem;
        lowMemory = memory.lowMemory;
        cpuThreads = Runtime.getRuntime().availableProcessors();
        try {
            StatFs stat = new StatFs(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                            .getAbsolutePath()
            );
            freeStorage = stat.getAvailableBytes();
        } catch (RuntimeException ignored) {
            freeStorage = 0;
        }
    }

    private String deviceLine() {
        String network = isMetered() ? "METERED" : "NET OK";
        return humanBytes(totalRam) + " RAM // " + cpuThreads + " CPU // "
                + humanBytes(freeStorage) + " FREE // " + network
                + " // TERMUX " + (termuxEnvironment.version.isBlank()
                ? "ABSENT" : termuxEnvironment.version)
                + " // " + selectedModel.title;
    }

    private boolean isMetered() {
        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (manager == null) return true;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(manager.getActiveNetwork());
        return capabilities == null
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    private boolean supportsArm64() {
        for (String abi : android.os.Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) return true;
        }
        return false;
    }

    private String humanBytes(long bytes) {
        if (bytes < 0) return "?";
        double gib = bytes / 1_073_741_824.0;
        if (gib >= 1.0) return String.format(Locale.US, "%.1f GB", gib);
        return String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0);
    }

    private String clean(String value) {
        if (value == null) return "";
        return ANSI.matcher(value)
                .replaceAll("")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("\\n{4,}", "\n\n\n");
    }

    private boolean missingPiExecutable(CommandResult result) {
        String details = clean(
                result.stdout + "\n" + result.stderr + "\n" + result.errorMessage
        ).toLowerCase(Locale.ROOT);
        boolean namesPi = details.contains("/bin/pi")
                || details.contains("env: ‘pi’")
                || details.contains("env: 'pi'")
                || details.contains("env: \"pi\"");
        return namesPi && (details.contains("no such file or directory")
                || details.contains("not found"));
    }

    private String tail(String value, int lines) {
        String[] all = value.trim().split("\\n");
        int start = Math.max(0, all.length - lines);
        StringBuilder result = new StringBuilder();
        for (int i = start; i < all.length; i++) {
            if (result.length() > 0) result.append('\n');
            result.append(all[i]);
        }
        return result.toString();
    }

    private String readableException(RuntimeException error) {
        if (error instanceof SecurityException) {
            return t(
                    "Нет канала RUN_COMMAND. Выдайте дополнительное разрешение PI//DECK и включите allow-external-apps в Termux.",
                    "No RUN_COMMAND channel. Grant PI//DECK the additional permission and enable "
                            + "allow-external-apps in Termux."
            );
        }
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private String safeException(Throwable error) {
        if (error instanceof SecurityException security) return readableException(security);
        String message = error.getMessage();
        if (message == null || message.isBlank()) return error.getClass().getSimpleName();
        String sanitized = ANSI.matcher(message).replaceAll("").replace('\0', ' ');
        return sanitized.length() > 1024 ? sanitized.substring(0, 1024) : sanitized;
    }

    private void toast(String value) {
        Toast.makeText(this, value, Toast.LENGTH_LONG).show();
    }

    private String t(String russian, String english) {
        return uiLanguage.pick(russian, english);
    }

}
