package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spannable;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.pideck.app.R;
import dev.pideck.app.core.AgentMode;
import dev.pideck.app.core.GenerationSpeed;
import dev.pideck.app.core.PlanLedger;
import dev.pideck.app.core.SessionContextUsage;
import dev.pideck.app.core.TurnOutputContract;
import dev.pideck.app.core.UiLanguage;

/**
 * The shell of the deck: header, the three roots the tab bar switches between, the prompt field
 * and the tab bar itself.
 *
 * <p>The console root is a stream rather than a log: a human turn is a bubble, the tool calls that
 * answer it collapse into one trace feed, and the answer carries the actions it earned. Only the
 * console owns a prompt field, so the field hides with it.
 */
@SuppressLint("ViewConstructor")
public final class DeckView extends FrameLayout implements CoreRootView.Listener {
    /** The one thing the header reports: whether the core can answer right now. */
    public enum CoreStatus {
        SLEEPING,
        STARTING,
        READY,
        BUSY,
        AWAITING_USER,
        FAILED
    }

    public interface Listener {
        void onSend(String prompt, boolean planRequested);

        void onTabSelected(int tab);

        void onSchemeChosen(String schemeId);

        void onTextScaleChosen(float scale);

        /** The single pinned Stop control, independent of the queue. */
        void onStopTurn();

        /** The queued prompt is taken back into the composer instead of waiting. */
        void onQueuedPromptCancelled();

        /** Copy the path of a confirmed write and switch to Termux. */
        void onOpenFile(String path);

        /** The one-time shell-access consent, with the state of its checkbox. */
        void onConsentGranted(boolean askBeforeOverwrite);

        /** The same flag, changed later from ЯДРО. */
        void onAskBeforeOverwriteChanged(boolean askBeforeOverwrite);

        void onCompactSession();

        void onNewSessionRequested();

        void onAgentModeChosen(AgentMode mode);

        void onMaximumSpeedChanged(boolean enabled);

        void onAutostartCoreChanged(boolean enabled);

        void onCoreIdleTimeoutChanged(long minutes);

        void onThermalPacingChanged(boolean enabled);

        void onTarkhContextChanged(int tokens);

        void onSmartCompactionChanged(boolean enabled);

        /** Non-empty draft text lets the Activity hide core startup behind typing time. */
        void onComposerIntentChanged(boolean hasText);

        /** Debounced by the Activity into durable storage; never used to dispatch a prompt. */
        void onComposerDraftChanged(String draft);

        void onLanguageChosen(UiLanguage language);
    }

    /** One card in the empty console: a headline and the prompt it stands for. */
    private static final String[][] SCENARIOS_RU = {
            {"Разобраться в чужом коде", "объясни, что делает этот проект"},
            {"Найти причину падения", "тест parse_jsonl падает, почему"},
            {"Написать скрипт", "собери из логов csv по дням"},
            {"Навести порядок", "найди все TODO и собери в файл"},
    };
    private static final String[][] SCENARIOS_EN = {
            {"Understand unfamiliar code", "explain what this project does"},
            {"Find a crash cause", "the parse_jsonl test fails; find out why"},
            {"Write a script", "build a daily CSV from the logs"},
            {"Tidy the workspace", "find every TODO and collect them in a file"},
    };

    /** Paths and file names inside an answer are tinted so they can be picked out. */
    private static final Pattern PATH_LIKE = Pattern.compile(
            "`[^`\\n]{1,120}`|[\\w./~-]*[\\w-]+\\.[A-Za-z][\\w]{0,7}\\b"
    );

    private final DeckStyle style;
    private final Listener listener;
    private final Palette p;
    private final UiLanguage language;

    private final TelemetryView telemetry;
    private LinearLayout coreStatusPill;
    private TextView coreStatusLabel;
    private StatusDot coreStatusDot;
    private final LinearLayout consoleRoot;
    private final CoreRootView coreRoot;
    private final SessionsRootView sessionsRoot;
    private final View dockDivider;
    private final LinearLayout composerDock;
    private final LinearLayout planRow;
    private LinearLayout planCard;
    private ContextMeterView planProgressMeter;
    private final LinearLayout contextRow;
    private ContextMeterView contextMeter;
    private final LinearLayout inputRow;
    private final TabBarView tabBar;

    private LinearLayout bootPanel;
    private TextView bootKicker;
    private TextView bootTitle;
    private TextView bootBody;
    private LinearLayout bootActions;
    private LinearLayout emptyState;
    private TextView workspacePath;
    private ScrollView streamScroll;
    private LinearLayout stream;
    private ExecutionRowView executionRow;
    private EditText promptInput;
    private TextView planButton;
    private TextView sendButton;
    private LinearLayout.LayoutParams sendButtonLayout;
    private TextView contextLabel;
    private TextView compactContextAction;
    private boolean canManageContext;
    private TextView planStatusLabel;
    private TextView planCurrentLabel;
    private boolean contextAvailable;
    private boolean composerDispatchPending;
    private boolean composerHasText;
    private boolean composerAvailable = true;
    private boolean planAvailable;
    private boolean planArmed;
    private TextView newOutputButton;
    private TextView statusNote;
    /** The prompt of the turn in flight, until an answer arrives; offered for retry on failure. */
    private String pendingTurnPrompt;
    private boolean planLedgerVisible;
    private int queuedPromptCount;
    private String contextLabelFull = "";
    private String contextLabelBusy = "";
    private CoreStatus currentCoreStatus = CoreStatus.SLEEPING;
    private String currentCoreDetail = "";
    private String generationProgress = "";
    private String contextLabelShort = "";

    private final List<ConsoleEntry> entries = new ArrayList<>();
    /** The block each entry was drawn into; several trace entries share one feed. */
    private final List<View> blocks = new ArrayList<>();
    private TraceFeedView openTrace;
    private View decisionCard;
    private ConsentView consentView;
    private int safeInsetLeft;
    private int safeInsetTop;
    private int safeInsetRight;
    private int safeInsetBottom;
    private TextView streamingMessage;
    private LinearLayout streamingAnswer;
    private int streamingEntryIndex = -1;
    private int renderedStreamingLength;
    private long streamingEntryTime;
    private final StringBuilder streamingText = new StringBuilder();
    private boolean streamingRenderScheduled;
    private boolean scrollScheduled;
    private boolean restoreEndOnLayout;
    private final Runnable renderStreamingFrame = () -> {
        streamingRenderScheduled = false;
        renderStreamingText();
    };
    private final Runnable scrollToEndFrame = () -> {
        scrollScheduled = false;
        if (streamScroll == null || streamScroll.getChildCount() == 0) return;
        View content = streamScroll.getChildAt(0);
        streamScroll.scrollTo(0, Math.max(0, content.getHeight() - streamScroll.getHeight()));
    };
    private String selectedModelLabel = "";
    private String selectedMode = "";
    private String lastDecisionId = "";
    private final java.util.IdentityHashMap<ConsoleEntry, DecisionCardView.Decision> filePreviews =
            new java.util.IdentityHashMap<>();

    public DeckView(
            Context context,
            Listener listener,
            Palette palette,
            float textScale,
            UiLanguage language
    ) {
        super(context);
        this.listener = listener;
        this.p = palette;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        this.style = new DeckStyle(context, palette, textScale);
        setBackgroundColor(p.background);
        setFocusable(true);
        setFocusableInTouchMode(true);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, match());

        telemetry = new TelemetryView(context, style, p, this.language);

        FrameLayout contentHost = new FrameLayout(context);
        root.addView(contentHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        consoleRoot = buildConsoleRoot(context);
        contentHost.addView(consoleRoot, match());
        coreRoot = new CoreRootView(context, style, this, this.language);
        coreRoot.setVisibility(GONE);
        contentHost.addView(coreRoot, match());
        sessionsRoot = new SessionsRootView(context, style, this.language);
        sessionsRoot.setVisibility(GONE);
        contentHost.addView(sessionsRoot, match());

        dockDivider = divider();
        root.addView(dockDivider, dividerLp());
        composerDock = new LinearLayout(context);
        composerDock.setOrientation(LinearLayout.VERTICAL);
        composerDock.setBackgroundColor(Palette.withAlpha(p.background, 0xEA));
        planRow = buildPlanRow(context);
        composerDock.addView(planRow, matchWidth());
        contextRow = buildContextRow(context);
        composerDock.addView(contextRow, matchWidth());
        inputRow = buildInput(context);
        LinearLayout.LayoutParams inputLp = matchWidth();
        inputLp.setMargins(style.dp(16), style.dp(8), style.dp(16), style.dp(12));
        composerDock.addView(inputRow, inputLp);
        root.addView(composerDock, matchWidth());

        root.addView(divider(), dividerLp());
        tabBar = new TabBarView(context, style, listener::onTabSelected, this.language);
        root.addView(tabBar, matchWidth());

        if (Build.VERSION.SDK_INT >= 35) {
            setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets safe = windowInsets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                );
                safeInsetLeft = safe.left;
                safeInsetTop = safe.top;
                safeInsetRight = safe.right;
                safeInsetBottom = safe.bottom;
                Insets ime = windowInsets.getInsets(WindowInsets.Type.ime());
                boolean imeVisible = windowInsets.isVisible(WindowInsets.Type.ime());
                // Android 15 enforces edge-to-edge for target 35. adjustResize alone no longer
                // moves this custom root, so reserve the real IME height inside the edge-to-edge
                // window and keep the composer above the keyboard.
                root.setPadding(
                        safe.left,
                        safe.top,
                        safe.right,
                        imeVisible ? ime.bottom : 0
                );
                tabBar.setPadding(
                        0,
                        0,
                        0,
                        imeVisible ? 0 : Math.max(safe.bottom, style.dp(4))
                );
                applyConsentInsets();
                return windowInsets;
            });
        } else {
            tabBar.setPadding(0, 0, 0, style.dp(4));
        }
        setCoreStatus(CoreStatus.SLEEPING, null);
        updateEmptyState();
    }

    private LinearLayout buildPlanRow(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(2));

        planCard = new LinearLayout(context);
        planCard.setOrientation(LinearLayout.VERTICAL);
        planCard.setPadding(style.dp(12), style.dp(9), style.dp(12), style.dp(9));
        planCard.setBackground(style.outlined(
                p.fill(p.accentAlt, 0.08f, 0xFF), Palette.withAlpha(p.accentAlt, 0x66), 7
        ));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        planStatusLabel = style.monoLabel("", p.accentAlt);
        header.addView(planStatusLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        header.addView(style.monoTrace("›", p.muted), wrap());
        planCard.addView(header, matchWidth());

        planCurrentLabel = style.monoTrace("", p.textSecondary);
        planCurrentLabel.setSingleLine(true);
        planCurrentLabel.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams currentLp = matchWidth();
        currentLp.topMargin = style.dp(4);
        planCard.addView(planCurrentLabel, currentLp);

        planProgressMeter = new ContextMeterView(context, p.stroke, p.accentAlt);
        LinearLayout.LayoutParams meterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, style.dp(2.5f)
        );
        meterLp.topMargin = style.dp(7);
        planCard.addView(planProgressMeter, meterLp);

        row.addView(planCard, matchWidth());
        row.setVisibility(GONE);
        return row;
    }

    private LinearLayout buildContextRow(Context context) {
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(style.dp(16), 0, style.dp(16), 0);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);

        coreStatusPill = new LinearLayout(context);
        coreStatusPill.setOrientation(LinearLayout.HORIZONTAL);
        coreStatusPill.setGravity(Gravity.CENTER_VERTICAL);
        coreStatusPill.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        coreStatusPill.setMinimumWidth(style.dp(DeckStyle.MIN_TOUCH_DP));
        coreStatusDot = new StatusDot(context, p.error);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(style.dp(5), style.dp(5));
        dotLp.rightMargin = style.dp(6);
        coreStatusPill.addView(coreStatusDot, dotLp);
        coreStatusLabel = style.monoLabel("", p.muted);
        coreStatusLabel.setLetterSpacing(0);
        coreStatusLabel.setSingleLine(true);
        coreStatusLabel.setMaxWidth(style.dp(112));
        coreStatusLabel.setEllipsize(TextUtils.TruncateAt.END);
        coreStatusLabel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        coreStatusPill.addView(coreStatusLabel, wrap());
        LinearLayout.LayoutParams pillLp = wrap();
        pillLp.rightMargin = style.dp(10);
        row.addView(coreStatusPill, pillLp);

        contextLabel = style.monoTrace(t("Окно —", "Window —"), p.muted);
        contextLabel.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        contextLabel.setMinHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        configureAdaptiveMetric(contextLabel);
        style.clickable(contextLabel, () -> {
            if (contextLabelFull.isBlank()) return;
            style.hapticTick(contextLabel);
            android.app.AlertDialog.Builder info = new android.app.AlertDialog.Builder(getContext())
                    .setTitle(t("Окно контекста", "Context window"))
                    .setMessage(contextLabelFull + "\n\n" + t(
                            "Это доля окна, которую занимают инструкции, история, результаты инструментов и ответ.",
                            "This is the share used by instructions, history, tool results and the response."))
                    .setPositiveButton(android.R.string.ok, null);
            if (canManageContext) {
                info.setNeutralButton(t("Новая сессия", "New session"), (dialog, which) -> {
                    if (canManageContext) listener.onNewSessionRequested();
                });
            }
            DeckDialogs.show(info, style);
        });
        contextLabel.setFocusable(false);
        contextLabel.setClickable(false);
        row.addView(contextLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        compactContextAction = style.inlineAction(
                t("Сжать", "Compact"), p.accent, listener::onCompactSession
        );
        compactContextAction.setContentDescription(t("Сжать историю", "Compact history"));
        compactContextAction.setVisibility(GONE);
        row.addView(compactContextAction);
        container.addView(row, matchWidth());

        contextMeter = new ContextMeterView(context, p.strokeFaint, p.accent);
        contextMeter.setVisibility(GONE);
        LinearLayout.LayoutParams meterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, style.dp(2.5f)
        );
        meterLp.topMargin = 0;
        container.addView(contextMeter, meterLp);

        container.setVisibility(GONE);
        return container;
    }

    private void configureAdaptiveMetric(TextView view) {
        view.setMinLines(1);
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
        int minimumSp = Math.max(10, Math.round(10f * style.textScale()));
        int maximumSp = Math.max(minimumSp, Math.round(12f * style.textScale()));
        view.setAutoSizeTextTypeUniformWithConfiguration(
                minimumSp,
                maximumSp,
                1,
                TypedValue.COMPLEX_UNIT_SP
        );
    }

    private void refreshContextLabel() {
        contextLabel.setText(compactContextAction.getVisibility() == VISIBLE
                ? contextLabelShort : contextLabelBusy.isBlank() ? t("Окно —", "Window —") : contextLabelBusy);
        contextLabel.setClickable(!contextLabelFull.isBlank());
        contextLabel.setFocusable(!contextLabelFull.isBlank());
        contextLabel.setContentDescription(contextLabelFull.isBlank()
                ? t("Контекст пока неизвестен", "Context is not yet known") : contextLabelFull);
    }

    private LinearLayout buildConsoleRoot(Context context) {
        LinearLayout console = new LinearLayout(context);
        console.setOrientation(LinearLayout.VERTICAL);
        console.addView(telemetry, matchWidth());
        console.addView(divider(), dividerLp());

        bootPanel = new LinearLayout(context);
        bootPanel.setOrientation(LinearLayout.VERTICAL);
        bootPanel.setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14));
        bootPanel.setBackground(style.outlined(p.cardFill, p.stroke, 16));

        bootKicker = style.monoLabel("", p.accent);
        bootPanel.addView(bootKicker);

        bootTitle = style.cardTitle(t("Локальное ядро", "Local core"));
        LinearLayout.LayoutParams titleLp = wrap();
        titleLp.topMargin = style.dp(8);
        bootPanel.addView(bootTitle, titleLp);

        bootBody = style.bodySecondary("");
        LinearLayout.LayoutParams bodyLp = wrap();
        bodyLp.topMargin = style.dp(8);
        bootPanel.addView(bootBody, bodyLp);

        bootActions = new LinearLayout(context);
        bootActions.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams actionsLp = wrap();
        actionsLp.topMargin = style.dp(14);
        actionsLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        bootPanel.addView(bootActions, actionsLp);

        LinearLayout.LayoutParams bootLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        bootLp.bottomMargin = style.dp(18);

        streamScroll = new ScrollView(context);
        streamScroll.setFillViewport(true);
        // A recreation from Settings can restore the transcript while Console is GONE.
        // Wait for the first visible layout, then let the reader scroll freely.
        streamScroll.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (restoreEndOnLayout && b > t && v.isShown()) {
                restoreEndOnLayout = false;
                scrollToEnd();
            }
        });
        streamScroll.setVerticalScrollBarEnabled(false);
        streamScroll.setClipToPadding(false);
        console.addView(streamScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));
        // Give the jump action its own row only while reading earlier output.
        // Overlaying the scroll view can obscure a line of text or a tool action.
        newOutputButton = style.chip(t("↓ Новое", "↓ New"), () -> {
            hideNewOutput();
            scrollToEnd();
        });
        int chipInset = style.dp(6);
        newOutputButton.setTextColor(p.accent);
        newOutputButton.setBackground(new android.graphics.drawable.InsetDrawable(
                style.pressable(p.panel, p.cardFillHover, p.accent, 20),
                0, chipInset, 0, chipInset
        ));
        // InsetDrawable replaces the padding supplied by chip(). Restore it last.
        int horizontal = style.dp(16);
        int vertical = chipInset + style.dp(8);
        newOutputButton.setPadding(horizontal, vertical, horizontal, vertical);
        newOutputButton.setContentDescription(t(
                "Прокрутить к новому ответу", "Scroll to the new output"
        ));
        newOutputButton.setMinHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        newOutputButton.setVisibility(GONE);
        LinearLayout.LayoutParams newOutputLp = wrap();
        newOutputLp.gravity = Gravity.CENTER_HORIZONTAL;
        newOutputLp.leftMargin = newOutputLp.rightMargin = horizontal;
        console.addView(newOutputButton, newOutputLp);
        streamScroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (isNearStreamEnd()) hideNewOutput();
        });

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(style.dp(16), style.dp(16), style.dp(16), 0);
        streamScroll.addView(column, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        // The setup card scrolls with the stream: with the keyboard up it must never be squeezed
        // until its own buttons lose their labels.
        column.addView(bootPanel, bootLp);

        emptyState = buildEmptyState(context);
        column.addView(emptyState, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        stream = new LinearLayout(context);
        stream.setOrientation(LinearLayout.VERTICAL);
        column.addView(stream, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        statusNote = style.monoMeta("", p.muted);
        statusNote.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusNote.setVisibility(GONE);
        LinearLayout.LayoutParams statusLp = matchWidth();
        statusLp.bottomMargin = style.dp(12);
        column.addView(statusNote, statusLp);

        executionRow = new ExecutionRowView(
                context, style, listener::onStopTurn, this.language
        );
        LinearLayout.LayoutParams executionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        executionLp.leftMargin = executionLp.rightMargin = style.dp(16);
        executionLp.topMargin = style.dp(8);
        executionLp.bottomMargin = style.dp(8);
        // Pinned above the composer: during a long turn the phase, clock and Stop stay in view
        // instead of scrolling away with the conversation.
        console.addView(executionRow, executionLp);
        return console;
    }

    private LinearLayout buildEmptyState(Context context) {
        LinearLayout empty = new LinearLayout(context);
        empty.setOrientation(LinearLayout.VERTICAL);

        empty.addView(style.screenTitle(t("Новая задача", "New task")));
        LinearLayout.LayoutParams subtitleLp = matchWidth();
        subtitleLp.topMargin = style.dp(8);
        empty.addView(style.bodySecondary(t(
                "Выберите пример или введите свой запрос.",
                "Type your request or adapt an example."
        )), subtitleLp);

        LinearLayout workspace = new LinearLayout(context);
        workspace.setOrientation(LinearLayout.HORIZONTAL);
        workspace.setGravity(Gravity.CENTER_VERTICAL);
        workspace.setBackground(style.pressable(p.background, p.cardFillHover, p.stroke, 16));
        workspace.setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12));
        workspace.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        LinearLayout workspaceCol = new LinearLayout(context);
        workspaceCol.setOrientation(LinearLayout.VERTICAL);
        workspaceCol.addView(style.caption(t("Рабочая папка", "Workspace")));
        workspacePath = style.monoMeta("~/.pideck/workspace", p.accent);
        LinearLayout.LayoutParams pathLp = matchWidth();
        pathLp.topMargin = style.dp(4);
        workspaceCol.addView(workspacePath, pathLp);
        workspace.addView(workspaceCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        TextView copyWorkspaceHint = style.monoLabel(t("Копировать", "Copy"), p.muted);
        LinearLayout.LayoutParams copyWsLp = wrap();
        copyWsLp.leftMargin = style.dp(10);
        workspace.addView(copyWorkspaceHint, copyWsLp);
        style.clickable(workspace, () -> {
            style.hapticTick(workspace);
            copyToClipboard(workspacePath.getText().toString());
        });
        LinearLayout.LayoutParams workspaceLp = matchWidth();
        workspaceLp.topMargin = style.dp(8);

        LinearLayout.LayoutParams examplesLp = matchWidth();
        examplesLp.topMargin = style.dp(20);
        LinearLayout examples = new LinearLayout(context);
        examples.setOrientation(LinearLayout.VERTICAL);
        examples.setBackground(style.round(p.cardFill, 16));
        empty.addView(examples, examplesLp);
        for (String[] scenario : scenarios()) {
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14));
            card.setMinimumHeight(style.dp(48));
            card.setBackground(style.pressable(p.cardFill, p.cardFillHover, p.cardFill, 16));

            card.addView(style.rowTitle(scenario[0]), new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ));

            TextView arrow = style.monoAt("↗", 18f, p.accent, false);
            LinearLayout.LayoutParams arrowLp = wrap();
            arrowLp.leftMargin = style.dp(10);
            card.addView(arrow, arrowLp);

            // Tapping fills the field and stops there: the user still sends the prompt.
            style.clickable(card, () -> {
                style.hapticTick(card);
                setPrompt(scenario[1]);
            });
            if (examples.getChildCount() > 0) {
                LinearLayout.LayoutParams rule = dividerLp();
                rule.leftMargin = rule.rightMargin = style.dp(16);
                examples.addView(divider(), rule);
            }
            examples.addView(card, matchWidth());
        }
        empty.addView(workspace, workspaceLp);
        LinearLayout.LayoutParams footerLp = matchWidth();
        footerLp.topMargin = style.dp(12);
        footerLp.bottomMargin = style.dp(16);
        empty.addView(style.caption(t(
                "Модель работает на телефоне. Режим работы и права агента настраиваются в разделе «Ядро».",
                "The model runs on this phone. Manage agent mode and permissions in Core."
        )), footerLp);
        return empty;
    }

    private LinearLayout buildInput(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        // Align touch targets by their bounds, not the multiline input's text baseline.
        row.setBaselineAligned(false);
        row.setGravity(Gravity.BOTTOM);
        row.setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4));
        row.setBackground(style.outlined(p.panel, p.stroke, 20));

        planButton = style.monoAt(t("План", "Plan"), 13f, p.muted, false);
        planButton.setGravity(Gravity.CENTER);
        planButton.setContentDescription(t(
                "Сначала составить безопасный план", "Create a safe plan first"
        ));
        style.clickable(planButton, () -> {
            if (!planAvailable || !planButton.isEnabled()) return;
            style.hapticTick(planButton);
            planArmed = !planArmed;
            updateSendAffordance();
        });
        LinearLayout.LayoutParams planLp = new LinearLayout.LayoutParams(
                style.dp(56 * style.textScale()), style.dp(DeckStyle.MIN_TOUCH_DP)
        );
        planLp.rightMargin = style.dp(4);
        row.addView(planButton, planLp);

        promptInput = new EditText(context);
        promptInput.setTextColor(p.text);
        promptInput.setHintTextColor(p.muted);
        promptInput.setHint(t("Что сделать?", "What should I do?"));
        promptInput.setTextSize(16f * style.textScale());
        promptInput.setLineSpacing(0f, 1.15f);
        promptInput.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        promptInput.setPadding(style.dp(8), style.dp(10), style.dp(8), style.dp(10));
        promptInput.setMinHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        promptInput.setMaxHeight(style.dp(128));
        promptInput.setSingleLine(false);
        promptInput.setInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                        | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        );
        promptInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        promptInput.setBackground(null);
        promptInput.setTypeface(style.sansTypeface());
        promptInput.setOnFocusChangeListener((view, hasFocus) ->
                row.setBackground(style.outlined(
                        p.panel, hasFocus ? p.accent : p.stroke, 20
                )));
        promptInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                emitPrompt();
                return true;
            }
            if (event != null
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.isCtrlPressed()
                    && event.getAction() == KeyEvent.ACTION_DOWN) {
                emitPrompt();
                return true;
            }
            return false;
        });
        row.addView(promptInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        sendButton = style.monoAt("↑", 17f, p.textSecondary, false);
        sendButton.setGravity(Gravity.CENTER);
        sendButton.setBackground(style.round(p.stroke, 24));
        sendButton.setContentDescription(t("Отправить сообщение", "Send message"));
        style.clickable(sendButton, () -> {
            style.hapticTick(sendButton);
            onSendButton();
        });
        sendButton.setOnTouchListener((target, event) -> {
            if (!target.isEnabled()) return false;
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN -> {
                    target.setAlpha(0.88f);
                    target.setTranslationY(style.dpf(1));
                }
                case android.view.MotionEvent.ACTION_UP,
                     android.view.MotionEvent.ACTION_CANCEL -> {
                    target.setAlpha(1f);
                    target.setTranslationY(0f);
                }
                default -> {
                }
            }
            return false;
        });
        sendButtonLayout = new LinearLayout.LayoutParams(
                style.dp(DeckStyle.MIN_TOUCH_DP), style.dp(DeckStyle.MIN_TOUCH_DP)
        );
        sendButtonLayout.leftMargin = style.dp(4);
        row.addView(sendButton, sendButtonLayout);

        promptInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                listener.onComposerDraftChanged(editable.toString());
                boolean hasText = !editable.toString().trim().isEmpty();
                if (hasText != composerHasText) {
                    composerHasText = hasText;
                    listener.onComposerIntentChanged(hasText);
                }
                updateSendAffordance();
            }
        });
        return row;
    }

    /** Whether the send button currently means Stop: work runs and nothing is typed. */
    private void onSendButton() {
        if (queuedPromptCount > 0 && !composerDispatchPending) {
            listener.onQueuedPromptCancelled();
            return;
        }
        emitPrompt();
    }

    /** Stop is offered only for an agent turn, a compaction or a model load. */
    public void setStopAvailable(boolean available) {
        executionRow.setStopAvailable(available);
        updateSendAffordance();
    }

    private void updateSendAffordance() {
        boolean hasText = !promptInput.getText().toString().trim().isEmpty();
        boolean running = executionRow.isRunning();
        boolean queueFull = queuedPromptCount > 0;
        boolean armed = composerAvailable && hasText && !composerDispatchPending && !queueFull;
        if (composerDispatchPending) {
            sendButton.setText("…");
            sendButton.setContentDescription(t("Сообщение отправляется", "Sending message"));
        } else if (queueFull) {
            sendButton.setText(t("В очереди · ✕", "Queued · ✕"));
            sendButton.setContentDescription(t(
                    "Сообщение в очереди. Нажмите, чтобы вернуть его в поле ввода",
                    "Message queued. Tap to take it back into the composer"
            ));
        } else if (running && hasText) {
            sendButton.setText(t("В очередь", "Queue"));
            sendButton.setContentDescription(
                    t("Добавить сообщение в очередь", "Add message to queue")
            );
        } else {
            sendButton.setText("↑");
            sendButton.setContentDescription(t("Отправить сообщение", "Send message"));
        }
        boolean wordLabel = (running && hasText) || queueFull;
        sendButton.setTextSize((wordLabel ? 13f : 21f) * style.textScale());
        int horizontalPadding = wordLabel ? style.dp(12) : 0;
        sendButton.setPadding(horizontalPadding, 0, horizontalPadding, 0);
        sendButton.setMinWidth(wordLabel ? style.dp(92) : style.dp(DeckStyle.MIN_TOUCH_DP));
        int desiredWidth = wordLabel
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : style.dp(DeckStyle.MIN_TOUCH_DP);
        if (sendButtonLayout.width != desiredWidth) {
            sendButtonLayout.width = desiredWidth;
            sendButton.setLayoutParams(sendButtonLayout);
        }
        // A queued prompt can always be taken back, so that state stays tappable.
        boolean tappable = armed || (queueFull && !composerDispatchPending);
        if (armed) {
            sendButton.setBackground(style.round(p.accent, 22));
            sendButton.setTextColor(p.background);
        } else if (queueFull) {
            sendButton.setBackground(style.outlined(
                    p.fill(p.warn, 0.14f, 0xFF), Palette.withAlpha(p.warn, 0x88), 22
            ));
            sendButton.setTextColor(p.warn);
        } else {
            sendButton.setBackground(style.round(p.stroke, 24));
            sendButton.setTextColor(p.textSecondary);
        }
        sendButton.setEnabled(tappable);
        sendButton.setAlpha(tappable ? 1f : 0.72f);

        boolean inputEnabled = !composerDispatchPending && !queueFull;
        promptInput.setEnabled(inputEnabled);
        promptInput.setHint(queueFull
                ? t("В очереди", "Queued")
                : !composerAvailable
                ? t("Завершите настройку", "Finish setup")
                : t("Что сделать?", "What should I do?"));

        boolean planEnabled = planAvailable && inputEnabled;
        planButton.setEnabled(planEnabled);
        planButton.setVisibility(planAvailable && !queueFull ? VISIBLE : GONE);
        planButton.setSelected(planArmed);
        planButton.setAlpha(planEnabled ? 1f : 0.6f);
        planButton.setTextColor(planArmed ? p.background : p.textSecondary);
        planButton.setBackground(new android.graphics.drawable.InsetDrawable(
                style.round(planArmed ? p.accent : p.background, 12),
                style.dp(2), style.dp(4), style.dp(2), style.dp(4)));
        planButton.setContentDescription(planArmed
                ? t("План включён для следующего запроса", "Plan enabled for the next prompt")
                : t("Сначала составить безопасный план", "Create a safe plan first"));
    }

    public void setActiveTab(int tab) {
        boolean isConsole = tab == TabBarView.TAB_CONSOLE;
        tabBar.setSelectedTab(tab);
        consoleRoot.setVisibility(isConsole ? VISIBLE : GONE);
        coreRoot.setVisibility(tab == TabBarView.TAB_CORE ? VISIBLE : GONE);
        sessionsRoot.setVisibility(tab == TabBarView.TAB_SESSIONS ? VISIBLE : GONE);
        dockDivider.setVisibility(isConsole ? VISIBLE : GONE);
        composerDock.setVisibility(isConsole ? VISIBLE : GONE);
        inputRow.setVisibility(isConsole ? VISIBLE : GONE);
        planRow.setVisibility(
                isConsole && planLedgerVisible ? VISIBLE : GONE
        );
        contextRow.setVisibility(
                isConsole ? VISIBLE : GONE
        );
        if (tab != TabBarView.TAB_CONSOLE) {
            promptInput.clearFocus();
            requestFocus();
            android.view.inputmethod.InputMethodManager keyboard =
                    (android.view.inputmethod.InputMethodManager) getContext()
                            .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (keyboard != null && getWindowToken() != null) {
                keyboard.hideSoftInputFromWindow(getWindowToken(), 0);
            }
        }
    }

    public int activeTab() {
        return tabBar.selectedTab();
    }

    public void renderCore(CoreRootView.State state) {
        coreRoot.render(state);
    }

    public void renderSessions(SessionsRootView.State state) {
        sessionsRoot.render(state);
    }

    public void setWorkspacePath(String path) {
        workspacePath.setText(path);
    }

    /**
     * Consent covers the whole window: there is no tab bar, no prompt field and no way back into
     * the console from it, because it is the decision the rest of the app depends on.
     */
    public void setConsentVisible(boolean visible) {
        if (visible == (consentView != null)) return;
        if (!visible) {
            removeView(consentView);
            consentView = null;
            return;
        }
        consentView = new ConsentView(
                getContext(),
                style,
                workspacePath.getText().toString(),
                language,
                askBeforeOverwrite -> {
                    setConsentVisible(false);
                    listener.onConsentGranted(askBeforeOverwrite);
                }
        );
        applyConsentInsets();
        addView(consentView, match());
    }

    private void applyConsentInsets() {
        if (consentView == null) return;
        consentView.setPadding(
                safeInsetLeft,
                safeInsetTop,
                safeInsetRight,
                safeInsetBottom
        );
    }

    public boolean isConsentVisible() {
        return consentView != null;
    }

    @Override
    public void onSchemeChosen(String schemeId) {
        listener.onSchemeChosen(schemeId);
    }

    @Override
    public void onTextScaleChosen(float scale) {
        listener.onTextScaleChosen(scale);
    }

    @Override
    public void onAskBeforeOverwriteChanged(boolean askBeforeOverwrite) {
        listener.onAskBeforeOverwriteChanged(askBeforeOverwrite);
    }

    @Override
    public void onAgentModeChosen(AgentMode mode) {
        listener.onAgentModeChosen(mode);
    }

    @Override
    public void onMaximumSpeedChanged(boolean enabled) {
        listener.onMaximumSpeedChanged(enabled);
    }

    @Override
    public void onAutostartCoreChanged(boolean enabled) {
        listener.onAutostartCoreChanged(enabled);
    }

    @Override
    public void onCoreIdleTimeoutChanged(long minutes) {
        listener.onCoreIdleTimeoutChanged(minutes);
    }

    @Override
    public void onThermalPacingChanged(boolean enabled) {
        listener.onThermalPacingChanged(enabled);
    }

    @Override
    public void onTarkhContextChanged(int tokens) {
        listener.onTarkhContextChanged(tokens);
    }

    @Override
    public void onSmartCompactionChanged(boolean enabled) {
        listener.onSmartCompactionChanged(enabled);
    }

    @Override
    public void onLanguageChosen(UiLanguage language) {
        listener.onLanguageChosen(language);
    }

    public void setModelPicker(Runnable open) {
        style.clickable(coreStatusPill, () -> {
            style.hapticTick(coreStatusPill);
            open.run();
        });
    }

    public void setModelLabel(String title, String mode) {
        String next = title == null ? "" : title.trim();
        if (!selectedModelLabel.equals(next)) telemetry.setResult(null);
        selectedModelLabel = next;
        selectedMode = mode;
    }

    public void signalDecision(String id) {
        if (id == null || id.isBlank() || id.equals(lastDecisionId)) return;
        lastDecisionId = id;
        if (hasWindowFocus()) style.hapticTick(this);
    }

    /** Model identity and window occupancy stay separate from the running task. */
    public void setCoreStatus(CoreStatus status, String detail) {
        currentCoreStatus = status;
        currentCoreDetail = detail == null ? "" : detail;
        if (status != CoreStatus.BUSY && status != CoreStatus.STARTING) generationProgress = "";
        refreshCoreStatus();
    }

    private static String shortModelLabel(String title) {
        String[] words = title.split(" ", 3);
        if (words.length > 1 && words[0].equals("Qwen3.5")) return "Qwen " + words[1];
        if (words[0].equals("LFM2.5") && title.contains("Heretic")) return "LFM2.5 i1";
        if (words[0].startsWith("Nanbeige")) return "Nanbeige";
        return words[0];
    }

    private void refreshCoreStatus() {
        int color = switch (currentCoreStatus) {
            case READY, BUSY -> p.ok;
            case AWAITING_USER, STARTING -> p.warn;
            case FAILED -> p.errorText;
            case SLEEPING -> p.muted;
        };
        String label = switch (currentCoreStatus) {
            case READY -> t("Готово", "Ready");
            case BUSY -> t("Работаю", "Working");
            case STARTING -> t("Запуск", "Starting");
            case AWAITING_USER -> t("Жду вас", "Waiting");
            case FAILED -> t("Ошибка", "Error");
            case SLEEPING -> t("Ядро спит", "Core idle");
        };
        boolean showModel = !selectedModelLabel.isBlank() &&
                (currentCoreStatus == CoreStatus.READY || currentCoreStatus == CoreStatus.BUSY
                        || currentCoreStatus == CoreStatus.AWAITING_USER);
        boolean waiting = currentCoreStatus == CoreStatus.AWAITING_USER;
        String description = !generationProgress.isBlank() && !waiting ? generationProgress
                : currentCoreDetail.isBlank() ? label : currentCoreDetail;
        if (showModel) {
            label = shortModelLabel(selectedModelLabel);
            description = selectedModelLabel + " · " + selectedMode + " · " + description;
        }
        executionRow.awaitDecision(waiting);
        if (!generationProgress.isBlank() && executionRow.isRunning()) {
            executionRow.setOperation(generationProgress);
        }
        if (coreStatusPill.isClickable()) {
            label += " ▾";
            coreStatusPill.setContentDescription(description + t(". Выбрать модель", ". Select model"));
        }
        coreStatusDot.setColor(color);
        coreStatusLabel.setTextColor(showModel ? p.accent : color);
        coreStatusLabel.setText(label);
        coreStatusLabel.setContentDescription(description);
        // A tooltip consumes taps even on a non-clickable child TextView on Android.
        // Keep both gestures on the same 48dp target, including directly over the name.
        coreStatusPill.setTooltipText(description);
    }

    public void setBootState(
            String kicker,
            String title,
            String body,
            String primaryLabel,
            Runnable primary,
            String secondaryLabel,
            Runnable secondary
    ) {
        bootPanel.setVisibility(VISIBLE);
        bootKicker.setText(kicker);
        bootTitle.setText(title);
        bootBody.setText(body);
        bootActions.removeAllViews();
        if (primaryLabel != null) {
            TextView first = style.primaryButton(
                    primaryLabel,
                    primary == null ? () -> { } : primary
            );
            first.setEnabled(primary != null);
            first.setAlpha(primary == null ? 0.68f : 1f);
            bootActions.addView(first, matchWidth());
        }
        if (secondaryLabel != null && secondary != null) {
            TextView second = style.outlinedButton(secondaryLabel, p.accent, secondary);
            LinearLayout.LayoutParams lp = matchWidth();
            lp.topMargin = style.dp(8);
            bootActions.addView(second, lp);
        }
        updateEmptyState();
    }

    public void hideBootPanel() {
        bootPanel.setVisibility(GONE);
        updateEmptyState();
    }

    /**
     * Drives the execution row. The prompt field stays live while a turn runs — the next prompt
     * queues rather than being refused — but the send button dims to say so.
     */
    public void setBusy(boolean busy, String label) {
        if (busy) {
            if (!executionRow.isRunning()) generationProgress = "";
            executionRow.start(label);
        } else {
            generationProgress = "";
            executionRow.stop();
        }
        updateSendAffordance();
    }

    public void setQueueCount(int count) {
        queuedPromptCount = Math.max(0, Math.min(1, count));
        updateSendAffordance();
    }

    /** Enables only interactions the current boot state can actually honour. */
    public void setComposerAvailability(boolean available, boolean willWarm) {
        composerAvailable = available;
        updateSendAffordance();
    }

    public void setPlanAvailable(boolean available) {
        planAvailable = available;
        if (!available) planArmed = false;
        updateSendAffordance();
    }

    public void setPlanLedger(PlanLedger ledger) {
        PlanLedger safe = ledger == null ? PlanLedger.empty() : ledger;
        planLedgerVisible = safe.visible();
        if (!planLedgerVisible) {
            planRow.setVisibility(GONE);
            return;
        }
        int color = switch (safe.phase) {
            case COMPLETE -> p.ok;
            case BLOCKED -> p.errorText;
            case CANCELLED -> p.muted;
            case PLANNED -> p.warn;
            case UNVERIFIED -> p.warn;
            default -> p.accentAlt;
        };
        String phase = switch (safe.phase) {
            case PLANNING -> t("Планирую", "Planning");
            case PLANNED -> t("Ждёт решения", "Awaiting decision");
            case EXECUTING -> t("Выполняю", "Executing");
            case UNVERIFIED -> t("Требует проверки", "Needs verification");
            case BLOCKED -> t("Заблокирован", "Blocked");
            case COMPLETE -> t("Готово", "Complete");
            case CANCELLED -> t("Отменён", "Cancelled");
            case IDLE -> "";
        };
        String progress = safe.items.isEmpty()
                ? ""
                : " · " + safe.verifiedCount() + "/" + safe.items.size();
        planStatusLabel.setText(t("План · ", "Plan · ") + phase + progress);
        planStatusLabel.setTextColor(color);
        String current = safe.currentItem();
        planCurrentLabel.setText(current.isBlank() ? safe.goal : current);
        planCurrentLabel.setTextColor(p.textSecondary);
        planCard.setBackground(style.pressable(
                p.fill(color, 0.08f, 0xFF),
                p.fill(color, 0.16f, 0xFF),
                Palette.withAlpha(color, 0x77),
                7
        ));
        if (safe.items.isEmpty()) {
            planProgressMeter.setVisibility(GONE);
        } else {
            planProgressMeter.setVisibility(VISIBLE);
            int percent = Math.round(100f * safe.verifiedCount() / safe.items.size());
            planProgressMeter.setProgress(percent, color);
        }
        planRow.setContentDescription(planStatusLabel.getText() + ". " + planCurrentLabel.getText());
        planCard.setOnClickListener(ignored -> {
            style.hapticTick(planCard);
            StringBuilder detail = new StringBuilder(safe.goal);
            for (PlanLedger.Item item : safe.items) {
                detail.append("\n\n").append(item.step).append(". ").append(item.text)
                        .append("\n").append(switch (item.status) {
                            case PENDING -> t("Ожидает выполнения", "Pending");
                            case ACTIVE -> t("Выполняется", "In progress");
                            case DONE_UNVERIFIED -> t("Выполнено · требует проверки", "Done · needs verification");
                            case VERIFIED -> t("Проверено", "Verified");
                            case BLOCKED -> t("Заблокировано", "Blocked");
                            case CANCELLED -> t("Отменено", "Cancelled");
                        });
                if (!item.evidenceIds.isEmpty()) detail.append(" · ").append(switch (item.verificationKind) {
                            case "test" -> t("тестами", "by tests");
                            case "inspection" -> t("чтением файла", "by file inspection");
                            case "user_acceptance" -> t("пользователем", "by user acceptance");
                            default -> t("проверкой результата", "by artifact check");
                        }).append("\n").append(t("Записи проверки: ", "Evidence records: "))
                        .append(String.join("\n", item.evidenceIds));
            }
            if (!safe.reason.isBlank()) detail.append("\n\n").append(safe.reason);
            DeckDialogs.show(
                    new android.app.AlertDialog.Builder(getContext())
                            .setTitle(t("План · ", "Plan · ") + phase + progress)
                            .setMessage(detail.toString())
                            .setPositiveButton(android.R.string.ok, null),
                    style
            );
        });
        planRow.setVisibility(activeTab() == TabBarView.TAB_CONSOLE ? VISIBLE : GONE);
    }

    public void setComposerDispatchPending(boolean pending) {
        composerDispatchPending = pending;
        updateSendAffordance();
    }

    public void acknowledgePrompt(String prompt) {
        String current = promptInput.getText().toString().trim();
        if (prompt != null && (current.equals(prompt.trim())
                || current.equalsIgnoreCase("/plan " + prompt.trim()))) {
            promptInput.setText("");
        }
        planArmed = false;
        composerDispatchPending = false;
        updateSendAffordance();
    }

    public void setContextUsage(
            SessionContextUsage usage,
            boolean canManage,
            boolean compacting
    ) {
        contextAvailable = usage != null && usage.known();
        canManageContext = contextAvailable && canManage && !compacting;
        if (!contextAvailable) {
            contextLabelFull = "";
            contextLabelBusy = contextLabelShort = t("Окно —", "Window —");
            compactContextAction.setVisibility(GONE);
            contextLabel.setTextColor(p.textSecondary);
            contextMeter.setVisibility(GONE);
            refreshContextLabel();
            contextRow.setVisibility(activeTab() == TabBarView.TAB_CONSOLE ? VISIBLE : GONE);
            return;
        }
        String prefix = usage.estimated
                ? t("Контекст ≈", "Context ≈")
                : t("Контекст ", "Context ");
        contextLabelFull = prefix + usage.percent + "% · "
                + String.format(Locale.getDefault(), "%,d", usage.tokens)
                + " / "
                + String.format(Locale.getDefault(), "%,d", usage.contextWindow);
        contextLabelShort = t("Окно ", "Window ") + (usage.estimated ? "≈" : "") + usage.percent + "%";
        contextLabelBusy = contextLabelShort + " · " + usage.tokens + "/" + usage.contextWindow;
        int meterColor = usage.percent >= 85 ? p.errorText : usage.percent >= 70 ? p.warn : p.accent;
        contextLabel.setTextColor(
                usage.percent >= 85 ? p.errorText : usage.percent >= 70 ? p.warn : p.textSecondary
        );
        contextMeter.setProgress(usage.percent, meterColor);
        contextMeter.setVisibility(VISIBLE);
        boolean suggest = usage.percent >= 60 && canManage;
        compactContextAction.setText(compacting
                ? t("Сжимаю…", "Compacting…")
                : t("Сжать", "Compact"));
        compactContextAction.setVisibility(suggest ? VISIBLE : GONE);
        compactContextAction.setEnabled(!compacting);

        refreshContextLabel();
        contextRow.setVisibility(
                activeTab() == TabBarView.TAB_CONSOLE ? VISIBLE : GONE
        );
    }

    public void clearTelemetryHistory() {
        telemetry.clearHistory();
    }

    public void addTelemetrySample(long timeMs, double speed, boolean estimated,
                                   long usedRam, long totalRam, double batteryCelsius) {
        telemetry.addSample(timeMs, speed, estimated, usedRam, totalRam, batteryCelsius);
    }

    public void addTelemetrySample(long timeMs, double speed, boolean estimated,
                                   long usedRam, long totalRam, double batteryCelsius, boolean prompt) {
        telemetry.addSample(timeMs, speed, estimated, usedRam, totalRam, batteryCelsius, prompt);
    }

    public void setTelemetryActivity(boolean active, boolean computing) {
        telemetry.setActivity(active, computing);
    }

    public void setGenerationSpeed(GenerationSpeed speed) {
        // Per-character estimates may never replace the settled rate of an answer.
        if (speed == null || !speed.estimated) telemetry.setResult(speed);
        generationProgress = "";
        refreshCoreStatus();
    }

    public void setGenerationProgress(String label) {
        generationProgress = label == null ? "" : label;
        refreshCoreStatus();
    }

    /** Every JSONL event moves the execution row, not just the first one. */
    public void setExecutionLabel(String label) {
        if (executionRow.isRunning()) setGenerationProgress(label);
    }

    public void setEntries(List<ConsoleEntry> restored) {
        clearStreamingState();
        telemetry.setResult(null);
        decisionCard = null;
        entries.clear();
        filePreviews.clear();
        blocks.clear();
        stream.removeAllViews();
        openTrace = null;
        for (ConsoleEntry entry : restored) renderEntry(entry, false);
        updateEmptyState();
        restoreEndOnLayout = !restored.isEmpty() && (!streamScroll.isLaidOut() || !streamScroll.isShown());
        if (!restoreEndOnLayout) scrollToEnd();
    }

    /** One replaceable, unsaved line for routine core progress; null or blank hides it. */
    public void setStatusNote(String text) {
        if (statusNote == null) return;
        boolean visible = text != null && !text.isBlank();
        statusNote.setText(visible ? text : "");
        statusNote.setVisibility(visible ? VISIBLE : GONE);
        if (visible && isNearStreamEnd()) scrollToEnd();
    }

    public void addEntry(ConsoleEntry entry) {
        if (entry.channel == ConsoleEntry.Channel.USER) setStatusNote(null);
        boolean follow = entry.channel == ConsoleEntry.Channel.USER || isNearStreamEnd();
        renderEntry(entry, true);
        updateEmptyState();
        if (follow) scrollToEnd();
        else showNewOutput();
    }

    private void showNewOutput() {
        if (newOutputButton != null) newOutputButton.setVisibility(VISIBLE);
    }

    private void hideNewOutput() {
        if (newOutputButton != null) newOutputButton.setVisibility(GONE);
    }

    /**
     * A failure card takes over the stream: everything above it drops to 60% so the card is read
     * first. The next thing the user says brings the history back.
     */
    public void addFailure(FailureCardView.Failure failure) {
        openTrace = null;
        ConsoleEntry entry = new ConsoleEntry(
                ConsoleEntry.Channel.ERROR, failure.transcriptText()
        );
        View card = new FailureCardView(getContext(), style, failure);
        for (int index = 0; index < stream.getChildCount(); index++) {
            stream.getChildAt(index).setAlpha(0.6f);
        }
        attachBlock(card, true);
        entries.add(entry);
        blocks.add(card);
        trimToCap();
        updateEmptyState();
        scrollToEnd();
    }

    /**
     * A pending overwrite, drawn where the agent stopped. It stays in the stream until it is
     * answered or expires, so the transcript records that the pause happened.
     */
    public void addDecision(DecisionCardView.Decision decision, DecisionCardView.Listener owner) {
        dismissDecision();
        signalDecision(decision.approvalId);
        openTrace = null;
        decisionCard = new DecisionCardView(
                getContext(), style, decision, language, (approvalId, confirmed) -> {
            if (confirmed) {
                ConsoleEntry ownerEntry = FileResults.match(entries, decision.path);
                if (ownerEntry != null) filePreviews.put(ownerEntry, decision);
            }
            dismissDecision();
            owner.onDecision(approvalId, confirmed);
        });
        attachBlock(decisionCard, true);
        entries.add(new ConsoleEntry(
                ConsoleEntry.Channel.SYSTEM, decision.transcriptText(language)
        ));
        blocks.add(decisionCard);
        trimToCap();
        updateEmptyState();
        scrollToEnd();
    }

    public void addPlanDecision(
            PlanDecisionCardView.Decision decision,
            PlanDecisionCardView.Listener owner
    ) {
        dismissDecision();
        signalDecision(decision.approvalId);
        openTrace = null;
        decisionCard = new PlanDecisionCardView(
                getContext(), style, decision, language, (approvalId, confirmed) -> {
            dismissDecision();
            owner.onDecision(approvalId, confirmed);
        });
        attachBlock(decisionCard, true);
        entries.add(new ConsoleEntry(
                ConsoleEntry.Channel.SYSTEM, decision.transcriptText(language)
        ));
        blocks.add(decisionCard);
        trimToCap();
        updateEmptyState();
        scrollToEnd();
    }

    /** Removes the pending card when the approval is resolved elsewhere, or expires. */
    public void dismissDecision() {
        if (decisionCard == null) return;
        stream.removeView(decisionCard);
        // The non-interactive history entry survives; keep block and entry indices aligned.
        int index = blocks.indexOf(decisionCard);
        if (index >= 0) blocks.set(index, null);
        decisionCard = null;
    }

    public boolean hasPendingDecision() {
        return decisionCard != null;
    }

    /** A one-per-turn warning that is not a failure: the phone is hot and the deck is slower. */
    public void addThermalNotice(String text) {
        LinearLayout notice = new LinearLayout(getContext());
        notice.setOrientation(LinearLayout.HORIZONTAL);
        notice.setBackground(style.outlined(p.background, p.stroke, 7));
        notice.setPadding(style.dp(15), style.dp(13), style.dp(15), style.dp(13));
        notice.addView(style.monoTrace("!", p.warn), new LinearLayout.LayoutParams(
                style.dp(16), ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        notice.addView(style.caption(text), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        openTrace = null;
        attachBlock(notice, true);
        entries.add(new ConsoleEntry(ConsoleEntry.Channel.SYSTEM, text));
        blocks.add(notice);
        trimToCap();
        updateEmptyState();
        scrollToEnd();
    }

    /** Convenience for the bridge's tool events. */
    public void addTrace(String verb, String argument, String detail) {
        addEntry(ConsoleEntry.trace(verb, argument, detail));
    }

    public void startTrace(String operationId, String toolCallId, String verb, String argument) {
        if (!toolCallId.isBlank()
                && ConsoleEntry.pendingTrace(entries, operationId, toolCallId, verb) >= 0) return;
        addEntry(ConsoleEntry.startTrace(operationId, toolCallId, verb, argument));
    }

    /** Calls may finish out of order, including after a newer trace group has opened. */
    public boolean completeTrace(String operationId, String toolCallId, String verb,
                                 String detail, String error) {
        return completeTrace(operationId, toolCallId, verb, detail, error, ConsoleEntry.Outcome.UNKNOWN, null);
    }

    public boolean completeTrace(String operationId, String toolCallId, String verb,
            String detail, String error, ConsoleEntry.Outcome outcome, WebSources sources) {
        int index = ConsoleEntry.pendingTrace(entries, operationId, toolCallId, verb);
        if (index < 0 || detail == null || detail.isBlank()) return false;
        updateTrace(index, detail, error, outcome, sources);
        return true;
    }

    public void finishPendingTraces(String operationId, String detail) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).runningTrace(operationId)) updateTrace(i, detail, "", ConsoleEntry.Outcome.CANCELLED, null);
        }
    }

    private void updateTrace(int index, String detail, String error, ConsoleEntry.Outcome outcome,
                             WebSources sources) {
        boolean follow = isNearStreamEnd();
        ConsoleEntry previous = entries.get(index);
        ConsoleEntry updated = previous.withResult(detail, error, outcome, sources);
        entries.set(index, updated);
        DecisionCardView.Decision preview = filePreviews.remove(previous);
        if (preview != null && outcome == ConsoleEntry.Outcome.DONE) filePreviews.put(updated, preview);
        for (int i = stream.getChildCount() - 1; i >= 0; i--) {
            if (stream.getChildAt(i) instanceof TraceFeedView feed && feed.update(previous, updated)) {
                if (follow) scrollToEnd();
                else if (!updated.canCollapse()) showNewOutput();
                break;
            }
        }
    }

    private void renderEntry(ConsoleEntry entry, boolean animate) {
        View block;
        if (entry.isTrace()) {
            if (openTrace == null) {
                openTrace = new TraceFeedView(getContext(), style, language);
                attachBlock(openTrace, animate);
            }
            openTrace.add(entry);
            block = openTrace;
        } else {
            openTrace = null;
            block = switch (entry.channel) {
                case USER -> {
                    // A new turn ends the dimming and retires stale recovery actions. Blocking
                    // setup failures stay actionable because they cannot coexist with a prompt.
                    for (int index = 0; index < stream.getChildCount(); index++) {
                        View child = stream.getChildAt(index);
                        child.setAlpha(1f);
                        if (child instanceof FailureCardView failureCard) {
                            failureCard.resolveNonBlocking(
                                    t("Продолжено новым запросом", "Continued with a new request")
                            );
                        }
                    }
                    pendingTurnPrompt = entry.text;
                    yield userBubble(entry.text);
                }
                case AGENT -> {
                    pendingTurnPrompt = null;
                    yield answerBlock(entry, true);
                }
                case INCOMPLETE -> {
                    LinearLayout draft = answerBlock(entry, true);
                    TextView label = style.caption(t(
                            "Незавершённый ответ · достигнут лимит вывода",
                            "Incomplete answer · output limit reached"
                    ));
                    label.setTextColor(p.warn);
                    draft.addView(label, 0, matchWidth());
                    yield draft;
                }
                case ERROR -> {
                    View notice = noticeBlock(entry.text, p.error, p.errorText);
                    // A live failure of the turn in flight offers the same prompt again.
                    yield animate && pendingTurnPrompt != null
                            ? withRetry(notice, pendingTurnPrompt)
                            : notice;
                }
                default -> noticeBlock(entry.text, p.stroke, p.muted);
            };
            attachBlock(block, animate);
        }
        entries.add(entry);
        blocks.add(block);
        trimToCap();
    }

    private void attachBlock(View block, boolean animate) {
        LinearLayout.LayoutParams lp = matchWidth();
        lp.bottomMargin = style.dp(12);
        stream.addView(block, lp);
        if (!animate || !style.animationsEnabled()) return;
        block.setAlpha(0f);
        block.setTranslationY(style.dpf(10));
        block.animate().alpha(1f).translationY(0f).setDuration(200).start();
    }

    /**
     * The transcript is capped at what preferences will persist, and the stream is trimmed with
     * it — a block only leaves once no surviving entry is still drawn into it.
     */
    private void trimToCap() {
        while (entries.size() > 60) {
            filePreviews.remove(entries.remove(0));
            View dropped = blocks.remove(0);
            if (dropped != null && !blocks.contains(dropped)) stream.removeView(dropped);
            else if (dropped instanceof TraceFeedView feed) feed.removeFirstRow();
            if (streamingEntryIndex >= 0) streamingEntryIndex--;
        }
    }

    private View withRetry(View notice, String prompt) {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(notice, matchWidth());
        TextView retry = style.chip(t("Повторить запрос", "Retry the prompt"), () -> {
            pendingTurnPrompt = null;
            listener.onSend(prompt, false);
        });
        retry.setMinHeight(style.dp(48));
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = style.dp(8);
        column.addView(retry, lp);
        return column;
    }

    /** Tap a sent prompt to edit it into the composer, send it again, or copy it. */
    private void showPromptMenu(View anchor, String prompt) {
        PopupMenu menu = new PopupMenu(getContext(), anchor);
        menu.getMenu().add(0, 1, 0, t("Изменить и отправить", "Edit and resend"));
        menu.getMenu().add(0, 2, 1, t("Повторить", "Send again"));
        menu.getMenu().add(0, 3, 2, t("Копировать", "Copy"));
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1 -> setPrompt(prompt);
                case 2 -> listener.onSend(prompt, false);
                case 3 -> copyToClipboard(prompt);
                default -> {
                    return false;
                }
            }
            return true;
        });
        menu.show();
    }

    private View userBubble(String text) {
        TextView bubble = style.body(text);
        bubble.setBackground(bubbleBackground());
        bubble.setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12));
        bubble.setMaxWidth(Math.round(
                getResources().getDisplayMetrics().widthPixels * 0.84f - style.dpf(16)
        ));
        bubble.setTextIsSelectable(true);
        bubble.setOnClickListener(view -> showPromptMenu(view, text));
        bubble.setContentDescription(text + ". " + t(
                "Нажмите, чтобы изменить или повторить", "Tap to edit or send again"
        ));

        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.addView(bubble);
        return row;
    }

    private StateListDrawable bubbleBackground() {
        StateListDrawable states = new StateListDrawable();
        states.setEnterFadeDuration(160);
        states.setExitFadeDuration(160);
        states.addState(
                new int[]{android.R.attr.state_pressed},
                bubbleShape(p.fill(p.accent, 0.14f, 0xFF), p.accent)
        );
        states.addState(
                new int[0],
                bubbleShape(p.fill(p.accent, 0.10f, 0xFF), p.fill(p.accent, 0.10f, 0xFF))
        );
        return states;
    }

    private GradientDrawable bubbleShape(int fill, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setStroke(style.dp(1), stroke);
        float large = style.dpf(18);
        float small = style.dpf(6);
        drawable.setCornerRadii(new float[]{
                large, large, large, large, small, small, large, large
        });
        return drawable;
    }

    /** A block whose first child is the plain TextView that streamed deltas append to. */
    private LinearLayout streamingAnswerBlock() {
        LinearLayout block = new LinearLayout(getContext());
        block.setOrientation(LinearLayout.VERTICAL);
        TextView answer = style.body("…");
        answer.setTextIsSelectable(true);
        block.addView(answer, matchWidth());
        return block;
    }

    private LinearLayout answerBlock(ConsoleEntry entry, boolean withActions) {
        LinearLayout block = new LinearLayout(getContext());
        block.setOrientation(LinearLayout.VERTICAL);
        block.addView(renderedAnswer(entry.text), matchWidth());
        if (withActions) block.addView(answerFooter(entry), chipsLp());
        return block;
    }

    /**
     * Prose with inline spans and fenced code as scrollable monospace blocks with their own Copy.
     * Long-press keeps Android's partial selection; the Copy icon below copies the whole answer.
     */
    private View renderedAnswer(String text) {
        List<MarkdownBlocks.Block> parsed = MarkdownBlocks.parse(text);
        if (parsed.size() == 1 && parsed.get(0).kind == MarkdownBlocks.Kind.TEXT) {
            return proseView(parsed.get(0).text);
        }
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        if (parsed.isEmpty()) {
            column.addView(proseView(text), matchWidth());
            return column;
        }
        for (int index = 0; index < parsed.size(); index++) {
            MarkdownBlocks.Block item = parsed.get(index);
            LinearLayout.LayoutParams lp = matchWidth();
            if (index > 0) lp.topMargin = style.dp(10);
            column.addView(item.kind == MarkdownBlocks.Kind.CODE
                    ? codeBlock(item.language, item.text)
                    : proseView(item.text), lp);
        }
        return column;
    }

    private TextView proseView(String markdown) {
        MarkdownBlocks.Inline inline = MarkdownBlocks.inline(markdown);
        SpannableString value = highlightPaths(inline.text, inline.spans);
        int codeBg = p.surfaceTint(p.accent, 0.12f);
        int quoteMargin = style.dp(12);
        for (MarkdownBlocks.Span span : inline.spans) {
            switch (span.kind) {
                case BOLD -> value.setSpan(new StyleSpan(Typeface.BOLD),
                        span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case ITALIC -> value.setSpan(new StyleSpan(Typeface.ITALIC),
                        span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case STRIKE -> value.setSpan(new StrikethroughSpan(),
                        span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case HEADING -> {
                    value.setSpan(new StyleSpan(Typeface.BOLD),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new RelativeSizeSpan(1.14f),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                case QUOTE -> {
                    value.setSpan(new LeadingMarginSpan.Standard(quoteMargin),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new ForegroundColorSpan(p.textSecondary),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new StyleSpan(Typeface.ITALIC),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                case CODE -> {
                    value.setSpan(new TypefaceSpan("monospace"),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new ForegroundColorSpan(p.accent),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new BackgroundColorSpan(codeBg),
                            span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        TextView prose = style.body("");
        prose.setText(value);
        prose.setTextIsSelectable(true);
        return prose;
    }

    private View codeBlock(String language, String code) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(style.outlined(p.panel, p.stroke, 8));
        box.setPadding(style.dp(1), style.dp(1), style.dp(1), style.dp(1));

        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(style.dp(12), 0, style.dp(4), 0);
        int lineCount = code.isEmpty() ? 0 : code.split("\n", -1).length;
        String title = (language.isEmpty() ? "code" : language)
                + (lineCount > 1 ? " · " + lineCount : "");
        TextView label = style.monoLabel(title, p.muted);
        header.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        String copyLabel = t("Копировать", "Copy");
        String copiedLabel = t("✓ Скопировано", "✓ Copied");
        TextView copy = style.inlineAction(copyLabel, p.accent, () -> { });
        copy.setContentDescription(t("Копировать код", "Copy code"));
        copy.setMinHeight(style.dp(48));
        copy.setGravity(Gravity.CENTER_VERTICAL);
        style.clickable(copy, () -> {
            style.hapticTick(copy);
            copyToClipboard(code);
            copy.setText(copiedLabel);
            copy.setTextColor(p.ok);
            copy.postDelayed(() -> {
                copy.setText(copyLabel);
                copy.setTextColor(p.accent);
            }, 1_600L);
        });
        header.addView(copy);
        box.addView(header, matchWidth());

        box.addView(divider(), dividerLp());

        GradientDrawable codeBodyBg = new GradientDrawable();
        codeBodyBg.setColor(p.background);
        float bottomR = style.dpf(7);
        codeBodyBg.setCornerRadii(new float[]{0f, 0f, 0f, 0f, bottomR, bottomR, bottomR, bottomR});

        TextView body = style.monoAt(code, 12.5f, p.text, false);
        body.setTypeface(style.monoTypeface());
        body.setLetterSpacing(0f);
        body.setLineSpacing(0f, 1.14f);
        body.setHorizontallyScrolling(true);
        body.setTextIsSelectable(true);
        body.setPadding(style.dp(12), style.dp(11), style.dp(14), style.dp(12));

        HorizontalScrollView scroller = new HorizontalScrollView(getContext());
        scroller.setBackground(codeBodyBg);
        scroller.setHorizontalScrollBarEnabled(true);
        scroller.setScrollbarFadingEnabled(true);
        scroller.setHorizontalFadingEdgeEnabled(true);
        scroller.setFadingEdgeLength(style.dp(24));
        scroller.addView(body);
        box.addView(scroller, matchWidth());
        if (lineCount > 18) {
            body.setMaxLines(12);
            String show = t("Все строки · ", "All lines · ") + lineCount + "  ▾";
            TextView toggle = style.inlineAction(show, p.accent, () -> {});
            style.clickable(toggle, () -> {
                boolean expand = body.getMaxLines() == 12;
                body.setMaxLines(expand ? Integer.MAX_VALUE : 12);
                toggle.setText(expand ? t("Свернуть код  ▴", "Collapse code  ▴") : show);
                if (!expand) scroller.scrollTo(0, 0);
            });
            box.addView(toggle, matchWidth());
        }
        return box;
    }

    private View answerFooter(ConsoleEntry entry) {
        LinearLayout footer = new LinearLayout(getContext());
        footer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout actions = chipRow();
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout rateWrap = new LinearLayout(getContext());
        rateWrap.setOrientation(LinearLayout.HORIZONTAL);
        rateWrap.setGravity(Gravity.CENTER_VERTICAL);
        if (!entry.turnStats.isEmpty()) {
            rateWrap.setOrientation(LinearLayout.VERTICAL);
            rateWrap.setGravity(Gravity.CENTER_VERTICAL);
            String model = dev.pideck.app.core.TurnStats.modelName(entry.turnStats);
            TextView link = style.monoLabel((model.isBlank() ? t("Замеры", "Metrics") : shortModelLabel(model))
                    + "  ›", p.accent);
            link.setSingleLine(true);
            link.setEllipsize(TextUtils.TruncateAt.END);
            rateWrap.addView(link, matchWidth());
            rateWrap.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
            style.clickable(rateWrap, () -> {
                style.hapticTick(rateWrap);
                telemetry.showTurn(entry.turnStats);
            });
            rateWrap.setContentDescription(t("Замеры запроса", "Turn metrics") + " · " + model
                    + (entry.hasExactSpeed() ? " · " + GenerationSpeed.exact(entry.tokensPerSecond,
                    entry.outputTokens).contentDescription(language.locale, language) : ""));
        }
        if (entry.hasExactSpeed()) {
            GenerationSpeed speed = GenerationSpeed.exact(entry.tokensPerSecond, entry.outputTokens);
            TextView rate = style.caption(speed.label(language.locale, language));
            rate.setSingleLine(true);
            rate.setEllipsize(TextUtils.TruncateAt.END);
            rate.setContentDescription(speed.contentDescription(language.locale, language));
            rateWrap.addView(rate, wrap());
        } else if (entry.turnStats.isEmpty()) {
            rateWrap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        actions.addView(rateWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageButton copyBtn = answerAction(R.drawable.ic_copy, t("Копировать ответ", "Copy answer"),
                () -> { });
        style.clickable(copyBtn, () -> {
            style.hapticTick(copyBtn);
            copyToClipboard(entry.text);
            copyBtn.setImageTintList(ColorStateList.valueOf(p.ok));
            copyBtn.postDelayed(() -> copyBtn.setImageTintList(ColorStateList.valueOf(p.muted)), 1_400L);
        });
        actions.addView(copyBtn);
        actions.addView(answerAction(R.drawable.ic_share, t("Поделиться ответом", "Share answer"),
                () -> {
                    style.hapticTick(actions);
                    share(entry.text);
                }));
        footer.addView(actions, matchWidth());

        if (entry.channel == ConsoleEntry.Channel.AGENT) {
            FileResults.attach(footer, style, language, entries, entry, listener::onOpenFile, filePreviews);
            WebSourcesView.attach(footer, style, language, entries, entry);
        }
        return footer;
    }

    private ImageButton answerAction(int drawable, String label, Runnable action) {
        ImageButton button = new ImageButton(getContext());
        button.setImageResource(drawable);
        button.setImageTintList(ColorStateList.valueOf(p.muted));
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(p.stroke), null, style.round(0xffffffff, 24)));
        int padding = style.dp(14);
        button.setPadding(padding, padding, padding, padding);
        button.setLayoutParams(new LinearLayout.LayoutParams(
                style.dp(DeckStyle.MIN_TOUCH_DP), style.dp(DeckStyle.MIN_TOUCH_DP)));
        style.clickable(button, action);
        return button;
    }

    private LinearLayout.LayoutParams chipsLp() {
        LinearLayout.LayoutParams lp = matchWidth();
        lp.topMargin = style.dp(4);
        return lp;
    }

    private LinearLayout chipRow() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.rightMargin = style.dp(8);
        return lp;
    }

    /** System notes and faults: a stripe carries the severity, the text stays plain. */
    private View noticeBlock(String text, int stripeColor, int textColor) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);

        View stripe = new View(getContext());
        stripe.setBackground(style.leftStripe(stripeColor, 8));
        LinearLayout.LayoutParams stripeLp = new LinearLayout.LayoutParams(
                style.dp(3), ViewGroup.LayoutParams.MATCH_PARENT
        );
        row.addView(stripe, stripeLp);

        TextView message = style.bodySecondary(text);
        message.setTextColor(textColor);
        message.setBackground(style.stripedCard(p.panel, 8));
        message.setPadding(style.dp(15), style.dp(13), style.dp(15), style.dp(13));
        message.setTextIsSelectable(true);
        row.addView(message, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));
        return row;
    }

    private SpannableString highlightPaths(String text, List<MarkdownBlocks.Span> existingSpans) {
        SpannableString value = new SpannableString(text);
        Matcher matcher = PATH_LIKE.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            boolean insideCode = false;
            for (MarkdownBlocks.Span span : existingSpans) {
                if (span.kind == MarkdownBlocks.SpanKind.CODE
                        && start < span.end && end > span.start) {
                    insideCode = true;
                    break;
                }
            }
            if (insideCode) continue;
            value.setSpan(
                    new ForegroundColorSpan(p.accent),
                    start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            );
        }
        return value;
    }

    private void copyToClipboard(String text) {
        ClipboardManager clipboard =
                (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("PI//DECK", text));
        Toast.makeText(
                getContext(), t("Скопировано", "Copied"), Toast.LENGTH_SHORT
        ).show();
    }

    private void share(String text) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, text);
        getContext().startActivity(Intent.createChooser(
                intent, t("Отправить ответ", "Share answer")
        ));
    }

    public void beginStreaming() {
        if (streamingMessage != null) return;
        streamingText.setLength(0);
        renderedStreamingLength = 0;
        streamingEntryTime = System.currentTimeMillis();
        streamingEntryIndex = entries.size();
        openTrace = null;
        streamingAnswer = streamingAnswerBlock();
        streamingMessage = (TextView) streamingAnswer.getChildAt(0);
        // A fade/translation while the first letters alter this block looks like display flicker.
        attachBlock(streamingAnswer, false);
        entries.add(new ConsoleEntry(ConsoleEntry.Channel.AGENT, "…", streamingEntryTime));
        blocks.add(streamingAnswer);
        trimToCap();
        updateEmptyState();
        scrollToEnd();
    }

    public void appendStreaming(String delta) {
        if (delta == null || delta.isEmpty()) return;
        if (streamingMessage == null) beginStreaming();
        int remaining = 256 * 1024 - streamingText.length();
        if (remaining > 0) {
            streamingText.append(delta, 0, Math.min(delta.length(), remaining));
        }
        if (!streamingRenderScheduled) {
            streamingRenderScheduled = true;
            postDelayed(renderStreamingFrame, 32L);
        }
    }

    /** Draws any deltas queued for the next frame before transcript persistence or a tool row. */
    public void flushStreaming() {
        if (!streamingRenderScheduled) return;
        removeCallbacks(renderStreamingFrame);
        streamingRenderScheduled = false;
        renderStreamingText();
    }

    private void renderStreamingText() {
        if (streamingMessage == null) return;
        boolean follow = isNearStreamEnd();
        String value = streamingText.length() == 0 ? "…" : streamingText.toString();
        // Path regex + spans over the whole growing answer are deferred until completion.
        // Appending only the new suffix avoids re-laying out the entire answer every frame.
        if (renderedStreamingLength == 0 && streamingText.length() > 0) {
            streamingMessage.setText("");
        }
        if (streamingText.length() > renderedStreamingLength) {
            streamingMessage.append(
                    streamingText.substring(renderedStreamingLength, streamingText.length())
            );
            renderedStreamingLength = streamingText.length();
        }
        if (streamingEntryIndex >= 0 && streamingEntryIndex < entries.size()) {
            entries.set(
                    streamingEntryIndex,
                    new ConsoleEntry(ConsoleEntry.Channel.AGENT, value, streamingEntryTime)
            );
        }
        if (follow) scrollToEnd();
        else showNewOutput();
    }

    public String finishStreaming(String terminalAnswer) {
        return finishStreaming(terminalAnswer, null);
    }

    public String finishStreaming(String terminalAnswer, GenerationSpeed exactSpeed) {
        return finishStreaming(terminalAnswer, exactSpeed, "");
    }

    public String finishStreaming(String terminalAnswer, GenerationSpeed exactSpeed, String turnStats) {
        boolean follow = isNearStreamEnd();
        if (streamingRenderScheduled) {
            removeCallbacks(renderStreamingFrame);
            streamingRenderScheduled = false;
        }
        String value = TurnOutputContract.reconcileTerminal(
                streamingText.toString(),
                terminalAnswer,
                t(
                        "Задача завершена без текстового ответа.",
                        "The task completed without a text response."
                )
        );
        // Some models send a short introduction before calling tools. Put the final answer
        // after those receipts so a restored transcript has the same associations as the live UI.
        if (streamingMessage != null && streamingEntryIndex != entries.size() - 1) {
            long time = streamingEntryTime;
            discardStreaming();
            addEntry(completedAnswer(value, time, exactSpeed, turnStats));
        } else if (streamingMessage == null) {
            addEntry(completedAnswer(value, System.currentTimeMillis(), exactSpeed, turnStats));
        } else {
            // Markdown is parsed once here, never per streamed token.
            streamingAnswer.removeView(streamingMessage);
            streamingAnswer.addView(renderedAnswer(value), 0, matchWidth());
            ConsoleEntry completed = completedAnswer(value, streamingEntryTime, exactSpeed, turnStats);
            if (streamingEntryIndex >= 0 && streamingEntryIndex < entries.size()) {
                entries.set(streamingEntryIndex, completed);
            }
            View footer = answerFooter(completed);
            streamingAnswer.addView(footer, chipsLp());
            if (style.animationsEnabled() && follow) {
                footer.setAlpha(0.2f);
                footer.setTranslationY(-style.dpf(6));
                footer.animate().alpha(1f).translationY(0f).setDuration(200).start();
            }
        }
        pendingTurnPrompt = null;
        clearStreamingState();
        if (follow) scrollToEnd();
        else showNewOutput();
        return value;
    }

    private ConsoleEntry completedAnswer(String value, long time, GenerationSpeed speed, String stats) {
        boolean exact = speed != null && !speed.estimated;
        return new ConsoleEntry(ConsoleEntry.Channel.AGENT, value, time, "", "",
                exact ? speed.tokensPerSecond : Double.NaN, exact ? speed.outputTokens : -1L,
                "", "", "", ConsoleEntry.Outcome.UNKNOWN, null, stats);
    }

    /** Keeps a truncated attempt visible without treating it as a completed answer. */
    public void retainIncompleteStreaming(String partialAnswer) {
        discardStreaming();
        if (partialAnswer != null && !partialAnswer.isBlank()) {
            addEntry(new ConsoleEntry(ConsoleEntry.Channel.INCOMPLETE, partialAnswer));
        }
    }

    public void discardStreaming() {
        if (streamingEntryIndex >= 0 && streamingEntryIndex < entries.size()) {
            entries.remove(streamingEntryIndex);
            blocks.remove(streamingEntryIndex);
        }
        if (streamingAnswer != null) stream.removeView(streamingAnswer);
        clearStreamingState();
        updateEmptyState();
    }

    private void clearStreamingState() {
        if (streamingRenderScheduled) removeCallbacks(renderStreamingFrame);
        streamingRenderScheduled = false;
        streamingMessage = null;
        streamingAnswer = null;
        streamingEntryIndex = -1;
        renderedStreamingLength = 0;
        streamingEntryTime = 0L;
        streamingText.setLength(0);
    }

    public Palette palette() {
        return p;
    }

    public DeckStyle style() {
        return style;
    }

    public List<ConsoleEntry> entries() {
        return TurnOutputContract.durableSnapshot(entries, streamingEntryIndex);
    }

    public void clearEntries() {
        telemetry.setResult(null);
        decisionCard = null;
        entries.clear();
        filePreviews.clear();
        blocks.clear();
        stream.removeAllViews();
        openTrace = null;
        clearStreamingState();
        updateEmptyState();
    }

    /** The scenario cards only make sense when nothing has happened yet. */
    private void updateEmptyState() {
        boolean empty = entries.isEmpty() && bootPanel.getVisibility() == GONE;
        emptyState.setVisibility(empty ? VISIBLE : GONE);
    }

    public void setPrompt(String value) {
        promptInput.setText(value);
        promptInput.setSelection(promptInput.getText().length());
        promptInput.requestFocus();
    }

    /** Restores working text without opening the keyboard on launch. */
    public void restorePrompt(String value) {
        promptInput.setText(value == null ? "" : value);
        promptInput.setSelection(promptInput.getText().length());
        clearInitialComposerFocus();
    }

    public String prompt() {
        return promptInput.getText().toString();
    }

    /** Make a configured fresh launch immediately ready for typing, even while the core warms. */
    public void focusComposer() {
        // Until setup is complete the keyboard would only cover the step that needs a tap.
        if (activeTab() != TabBarView.TAB_CONSOLE || !promptInput.isEnabled() || !composerAvailable) {
            return;
        }
        promptInput.requestFocus();
        promptInput.postDelayed(() -> {
            if (!promptInput.hasFocus() || !hasWindowFocus() || !isAttachedToWindow()) return;
            android.view.inputmethod.InputMethodManager keyboard =
                    (android.view.inputmethod.InputMethodManager) getContext().getSystemService(
                            Context.INPUT_METHOD_SERVICE);
            if (keyboard != null) keyboard.showSoftInput(
                    promptInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        }, 200L);
    }

    /** Setup and restored screens keep their current focus. */
    public void clearInitialComposerFocus() {
        promptInput.clearFocus();
        requestFocus();
    }

    private void emitPrompt() {
        if (composerDispatchPending
                || (executionRow.isRunning() && queuedPromptCount > 0)) return;
        String value = promptInput.getText().toString().trim();
        if (value.isEmpty()) return;
        boolean requested = planArmed;
        if (value.regionMatches(true, 0, "/plan ", 0, 6)) {
            value = value.substring(6).trim();
            requested = true;
        }
        if (value.isEmpty()) return;
        listener.onSend(value, requested);
    }

    private boolean isNearStreamEnd() {
        if (streamScroll == null || streamScroll.getChildCount() == 0) return true;
        View content = streamScroll.getChildAt(0);
        int remaining = content.getHeight() - streamScroll.getHeight() - streamScroll.getScrollY();
        return remaining <= style.dp(72);
    }

    private String t(String russian, String english) {
        return language.pick(russian, english);
    }

    private String[][] scenarios() {
        return language == UiLanguage.ENGLISH ? SCENARIOS_EN : SCENARIOS_RU;
    }

    /** Resolve the target after layout, when a restored approval may already have expired. */
    public void focusCurrentEvent() {
        hideNewOutput();
        streamScroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                streamScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                if (activeTab() != TabBarView.TAB_CONSOLE || isConsentVisible()) return true;
                restoreEndOnLayout = false;
                scrollScheduled = false;
                if (decisionCard != null && decisionCard.getParent() == stream) {
                    streamScroll.scrollTo(0, Math.max(0, stream.getTop() + decisionCard.getTop() - style.dp(8)));
                } else {
                    scrollToEndFrame.run();
                }
                return true;
            }
        });
        streamScroll.invalidate();
    }

    private void scrollToEnd() {
        if (scrollScheduled) return;
        scrollScheduled = true;
        // The animation callback runs before layout. Wait for the new height of the
        // final answer, including any sources and confirmed file changes, before scrolling.
        streamScroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                streamScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                if (scrollScheduled) scrollToEndFrame.run();
                return true;
            }
        });
        streamScroll.invalidate();
    }

    private View divider() {
        View view = new View(getContext());
        view.setBackgroundColor(p.strokeFaint);
        return view;
    }

    private LinearLayout.LayoutParams dividerLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, style.dp(1)
        );
    }

    private LayoutParams match() {
        return new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        );
    }

    private LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
    }

    /** The 6 dp core indicator in the header. */
    private static final class StatusDot extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        StatusDot(Context context, int color) {
            super(context);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
        }

        void setColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float radius = Math.min(getWidth(), getHeight()) / 2f;
            canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, radius, paint);
        }
    }

    /** Slim rounded fill track for context usage and plan progress. */
    private static final class ContextMeterView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int trackColor;
        private int fillColor;
        private int percent;

        ContextMeterView(Context context, int trackColor, int fillColor) {
            super(context);
            this.trackColor = trackColor;
            this.fillColor = fillColor;
            paint.setStyle(Paint.Style.FILL);
        }

        void setProgress(int percent, int color) {
            this.percent = Math.max(0, Math.min(100, percent));
            this.fillColor = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float width = getWidth();
            float height = getHeight();
            float radius = height / 2f;
            paint.setColor(trackColor);
            canvas.drawRoundRect(0f, 0f, width, height, radius, radius, paint);
            if (percent <= 0) return;
            float fillWidth = Math.max(height, width * percent / 100f);
            paint.setColor(fillColor);
            canvas.drawRoundRect(0f, 0f, Math.min(width, fillWidth), height, radius, radius, paint);
        }
    }
}
