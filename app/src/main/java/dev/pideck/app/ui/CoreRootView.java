package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Parcelable;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.Locale;

import dev.pideck.app.R;
import dev.pideck.app.core.AgentMode;
import dev.pideck.app.core.IdleShutdown;
import dev.pideck.app.core.ModelLifecycle;
import dev.pideck.app.core.TarkhFiles;
import dev.pideck.app.core.UiLanguage;

/**
 * ЯДРО: which model runs, how the deck looks, and what maintenance is available.
 *
 * <p>This root replaces the MODEL MATRIX and CORE CONTROL dialogs. It renders descriptors handed
 * to it by the activity rather than reaching into preferences or the download manager itself, so
 * every decision about what a row means stays in one place outside the view layer.
 */
@SuppressLint("ViewConstructor")
public final class CoreRootView extends ScrollView {
    /** One selectable model profile. */
    public static final class ModelRow {
        public final String title;
        public final String meta;
        public final String state;
        public final int stateColor;
        public final boolean selected;
        public final boolean recommended;
        /** False when the phone cannot run the profile; details remain accessible. */
        public final boolean available;
        /** −1 when no download, verification or installation is running. */
        public final int progressPercent;
        public final String actionLabel;
        public final Runnable action;
        public final String secondaryLabel;
        public final Runnable secondary;
        public final Runnable details;
        public final ModelLifecycle.Stage stage;
        public final String measurement;
        public final boolean deleteSource;

        public ModelRow(
                String title,
                String meta,
                String state,
                int stateColor,
                boolean selected,
                boolean available,
                int progressPercent,
                String actionLabel,
                Runnable action,
                String secondaryLabel,
                Runnable secondary,
                Runnable details
        ) {
            this(
                    title, meta, state, stateColor, selected, false, available,
                    progressPercent, actionLabel, action, secondaryLabel, secondary, details,
                    ModelLifecycle.Stage.MISSING, "", false
            );
        }

        public ModelRow(
                String title,
                String meta,
                String state,
                int stateColor,
                boolean selected,
                boolean recommended,
                boolean available,
                int progressPercent,
                String actionLabel,
                Runnable action,
                String secondaryLabel,
                Runnable secondary,
                Runnable details,
                ModelLifecycle.Stage stage,
                String measurement,
                boolean deleteSource
        ) {
            this.deleteSource = deleteSource;
            this.stage = stage;
            this.measurement = measurement;
            this.title = title;
            this.meta = meta;
            this.state = state;
            this.stateColor = stateColor;
            this.selected = selected;
            this.recommended = recommended;
            this.available = available;
            this.progressPercent = progressPercent;
            this.actionLabel = actionLabel;
            this.action = action;
            this.secondaryLabel = secondaryLabel;
            this.secondary = secondary;
            this.details = details;
        }
    }

    /** A label/value pair in the СОСТОЯНИЕ section. */
    public static final class InfoRow {
        public final String label;
        public final String value;
        public final int color;

        public InfoRow(String label, String value, int color) {
            this.label = label;
            this.value = value;
            this.color = color;
        }
    }

    /** A tappable maintenance row. */
    public static final class ActionRow {
        public final String title;
        public final String subtitle;
        public final int color;
        public final Runnable action;

        public ActionRow(String title, String subtitle, int color, Runnable action) {
            this.title = title;
            this.subtitle = subtitle;
            this.color = color;
            this.action = action;
        }
    }

    /** Everything the core screen needs for one render pass. */
    public static final class State {
        public final List<ModelRow> models = new ArrayList<>();
        public boolean revealCatalog;
        public final List<InfoRow> info = new ArrayList<>();
        public final List<ActionRow> maintenance = new ArrayList<>();
        public String schemeId = Palette.SCHEME_NORD;
        public float textScale = 1f;
        public String stopCoreLabel = "";
        public Runnable onStopCore;
        public String accessProfileLabel = "";
        public String accessProfileNote = "";
        public final List<ActionRow> accessProfiles = new ArrayList<>();
        public ActionRow systemPrompt;
        public AgentMode agentMode = AgentMode.AGENT;
        public UiLanguage language = UiLanguage.RUSSIAN;
        public boolean maximumSpeed = true;
        public boolean autostartCore = false;
        public long coreIdleTimeoutMinutes = IdleShutdown.DEFAULT_TIMEOUT;
        public boolean thermalPacing = false;
        public int tarkhContext;
        public boolean tarkhAuto;
        public ActionRow calibration;
        public String noRecommendation = "";
        public boolean smartCompaction = true;
        /** Mirror of the checkbox on the consent screen. */
        public boolean askBeforeOverwrite = true;
    }

    public interface Listener {
        void onSchemeChosen(String schemeId);

        void onTextScaleChosen(float scale);

        void onAskBeforeOverwriteChanged(boolean askBeforeOverwrite);

        void onAgentModeChosen(AgentMode mode);

        void onMaximumSpeedChanged(boolean enabled);

        void onAutostartCoreChanged(boolean enabled);

        void onCoreIdleTimeoutChanged(long minutes);

        void onThermalPacingChanged(boolean enabled);

        void onTarkhContextChanged(int tokens);

        void onSmartCompactionChanged(boolean enabled);

        void onLanguageChosen(UiLanguage language);
    }

    private final DeckStyle style;
    private final Listener listener;
    private final LinearLayout column;
    private final UiLanguage language;
    private String lastSignature = "";
    private final Set<String> open = new HashSet<>();
    private State current;
    private String selectedTitle;
    private boolean initialized;

    public CoreRootView(
            Context context,
            DeckStyle style,
            Listener listener,
            UiLanguage language
    ) {
        super(context);
        this.style = style;
        this.listener = listener;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        // Stable across Activity recreation when applying a new font, language or theme.
        setId(android.R.id.list);
        setVerticalScrollBarEnabled(true);
        setClipToPadding(false);
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(24));
        addView(column, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
    }

    @Override
    protected Parcelable onSaveInstanceState() {
        Bundle state = new Bundle();
        state.putParcelable("scroll", super.onSaveInstanceState());
        state.putStringArrayList("groups", new ArrayList<>(open));
        return state;
    }

    @Override
    protected void onRestoreInstanceState(Parcelable saved) {
        if (!(saved instanceof Bundle bundle)) {
            super.onRestoreInstanceState(saved);
            return;
        }
        open.clear();
        List<String> groups = bundle.getStringArrayList("groups");
        if (groups != null) open.addAll(groups);
        initialized = true;
        if (current != null) {
            lastSignature = "";
            render(current);
        }
        super.onRestoreInstanceState(bundle.getParcelable("scroll"));
    }

    public void render(State state) {
        current = state;
        String signature = signature(state);
        if (!state.revealCatalog && signature.equals(lastSignature)) return;
        lastSignature = signature;

        ModelRow selected = null;
        ArrayList<ModelRow> others = new ArrayList<>();
        for (ModelRow model : state.models) {
            if (model.selected && selected == null) selected = model;
            else others.add(model);
        }
        String nextTitle = selected == null ? "" : selected.title;
        boolean switched = selectedTitle != null && !selectedTitle.equals(nextTitle);
        selectedTitle = nextTitle;
        if (switched) open.remove("models");
        if ((!initialized || switched) && (selected == null || !selected.available)) open.add("models");
        if (state.revealCatalog) {
            open.add("models");
            scrollTo(0, 0);
        }
        initialized = true;

        column.removeAllViews();
        TextView title = style.screenTitle(t("Ядро", "Core"));
        heading(title);
        column.addView(title, matchWidth());
        LinearLayout modelCard = card();
        if (selected != null) modelCard.addView(modelRow(selected, state.onStopCore), matchWidth());
        if (!others.isEmpty()) {
            StringBuilder alerts = new StringBuilder();
            for (ModelRow other : others) {
                if (other.progressPercent >= 0 || other.stateColor == style.palette.errorText
                        || other.stateColor == style.palette.warn
                        || other.stateColor == style.palette.accent) {
                    if (alerts.length() > 0) alerts.append("\n");
                    alerts.append(other.title).append(" · ").append(other.state);
                }
            }
            if (selected != null) modelCard.addView(hairline(), hairlineLp());
            String label = selected == null ? t("Выберите модель", "Choose a model")
                    : t("Другие модели", "Other models") + " (" + others.size() + ")";
            disclosure(modelCard, "models", label, alerts.toString(), list -> {
                for (ModelGroup group : ModelGroup.values()) {
                    boolean first = true;
                    for (ModelRow row : others) {
                        if (group != ModelGroup.of(row.stage)) continue;
                        if (first) {
                            TextView section = style.monoLabel(group.label(language), style.palette.accent);
                            heading(section);
                            section.setPadding(0, style.dp(12), 0, style.dp(2));
                            list.addView(section, matchWidth());
                            first = false;
                        } else {
                            list.addView(hairline(), hairlineLp());
                        }
                        list.addView(compactModel(row), matchWidth());
                    }
                }
            });
        }
        LinearLayout modeCard = card();
        addSettingBlock(modeCard, true, t("Режим работы", "Mode"),
                state.agentMode == AgentMode.AGENT
                        ? t("Работа с файлами и инструментами по профилю доступа.",
                            "Uses files and tools according to the access profile.")
                        : t("Ответы без вызова инструментов.", "Answers without tools."),
                segments(new String[]{t("Чат", "Chat"), t("Агент", "Agent")},
                        new AgentMode[]{AgentMode.CHAT, AgentMode.AGENT}, state.agentMode,
                        value -> listener.onAgentModeChosen((AgentMode) value)));
        if (state.tarkhContext > 0) {
            addSettingBlock(modeCard, false, t("Размер окна", "Context sizing"),
                    t("Сейчас ", "Now ") + state.tarkhContext / 1024 + "K · "
                        + t("авторежим выбирает 4–16K по замерам памяти при следующем холодном запуске.",
                            "auto selects 4–16K from memory samples on the next cold start."),
                    segments(new String[]{t("Авто", "Auto"), t("Вручную", "Manual")},
                            new Boolean[]{true, false}, state.tarkhAuto,
                            value -> listener.onTarkhContextChanged((Boolean) value ? 0 : state.tarkhContext)));
            // Retain smaller saved windows until their owners choose a new size.
            List<Integer> windows = TarkhFiles.CONTEXTS.subList(
                    TarkhFiles.CONTEXTS.indexOf(TarkhFiles.DEFAULT_CONTEXT), TarkhFiles.CONTEXTS.size());
            String note = t("Смена окна перезапустит ядро.", "Changing the window restarts the core.");
            if (state.tarkhAuto) note = t("Выбор размера отключит авторежим. ", "Picking a size disables auto. ") + note;
            addSettingBlock(modeCard, false, t("Контекст Qwen4", "Qwen4 context"),
                    note + t(" На 64K модель может упускать детали.", " At 64K the model may miss details."),
                    segments(windows.stream().map(n -> n / 1024 + "K").toArray(String[]::new),
                            windows.toArray(), state.tarkhAuto ? 0 : state.tarkhContext,
                            value -> listener.onTarkhContextChanged((Integer) value)));
        }

        if (!state.noRecommendation.isEmpty()) {
            TextView note = style.caption(state.noRecommendation);
            note.setTextColor(style.palette.warn);
            modeCard.addView(note, matchWidth());
        }
        if (state.maintenance.stream().anyMatch(a -> a.color == style.palette.errorText)) {
            LinearLayout urgent = card();
            for (ActionRow item : state.maintenance) {
                if (item.color == style.palette.errorText) urgent.addView(groupedActionItem(item));
            }
        }

        LinearLayout options = card();
        String profile = switch (state.accessProfileLabel) {
            case "CONFIRM CHANGES" -> t("С подтверждением", "Confirm changes");
            case "READ ONLY" -> t("Только чтение", "Read only");
            case "AUTONOMOUS" -> t("Автономный режим", "Autonomous") + " · " + state.accessProfileNote;
            default -> state.accessProfileLabel;
        };
        disclosure(options, "access", t("Доступ", "Access"), profile, box -> access(box, state));
        options.addView(hairline(), hairlineLp());
        disclosure(options, "power", t("Производительность", "Performance"),
                state.maximumSpeed ? t("Максимальная скорость", "Maximum speed") : t("Экономия энергии", "Battery saver"),
                box -> performance(box, state));
        if (state.systemPrompt != null) {
            options.addView(hairline(), hairlineLp());
            options.addView(groupedActionItem(state.systemPrompt));
        }
        options.addView(hairline(), hairlineLp());
        disclosure(options, "appearance", t("Вид и язык", "Appearance & language"),
                (state.language == UiLanguage.RUSSIAN ? "Русский" : "English")
                        + " · " + Math.round(100 * state.textScale) + "%", box -> appearance(box, state));

        if (!state.maintenance.isEmpty() || !state.info.isEmpty()) {
            LinearLayout service = card();
            if (state.maintenance.stream().anyMatch(a -> a.color != style.palette.errorText)) {
                disclosure(service, "tools", t("Обслуживание", "Maintenance"), "", box -> {
                    for (ActionRow action : state.maintenance) {
                        if (action.color == style.palette.errorText) continue;
                        if (box.getChildCount() > 0) box.addView(hairline(), hairlineLp());
                        box.addView(groupedActionItem(action));
                    }
                });
            }
            if (!state.info.isEmpty()) {
                if (service.getChildCount() > 0) service.addView(hairline(), hairlineLp());
                disclosure(service, "status", t("Состояние системы", "System status"), "", box -> {
                    for (InfoRow info : state.info) {
                        if (box.getChildCount() > 0) box.addView(hairline(), hairlineLp());
                        box.addView(infoRow(info));
                    }
                });
            }
        }
        // A normal state refresh retains ScrollView's own offset. A newly selected profile
        // moves up to the first card, so its Start or Install action should remain in sight.
        if (switched) scrollTo(0, 0);
    }

    private void performance(LinearLayout perfCard, State state) {
        if (state.calibration != null) perfCard.addView(groupedActionItem(state.calibration));
        addSettingBlock(
                perfCard,
                state.calibration == null,
                t("Энергопрофиль", "Power profile"),
                t(
                        "В режиме скорости экран не гаснет во время ответа.",
                        "Maximum speed keeps the screen awake while the model answers."
                ),
                segments(
                        new String[]{t("Скорость", "Speed"), t("Экономия", "Battery saver")},
                        new Boolean[]{Boolean.TRUE, Boolean.FALSE},
                        state.maximumSpeed,
                        value -> listener.onMaximumSpeedChanged((Boolean) value)
                )
        );
        addSettingBlock(
                perfCard,
                false,
                t("Запуск ядра", "Core startup"),
                t(
                        "При автозапуске модель загружается сразу при входе.",
                        "Autostart loads the model when you open the app."
                ),
                segments(
                        new String[]{t("Автозапуск", "Autostart"), t("По запросу", "On demand")},
                        new Boolean[]{Boolean.TRUE, Boolean.FALSE},
                        state.autostartCore,
                        value -> listener.onAutostartCoreChanged((Boolean) value)
                )
        );
        addSettingBlock(
                perfCard,
                false,
                t("Выгрузка при простое, мин", "Idle unload, minutes"),
                t(
                        "Авто ждёт 10 минут, а при заполнении окна от 40% — 30 минут.",
                        "Auto waits 10 minutes, or 30 when the context is at least 40% full."
                ),
                segments(
                        new String[]{t("Авто", "Auto"), "5", "10", "30", t("Нет", "Off")},
                        new Long[]{IdleShutdown.ADAPTIVE, 5L, 10L, 30L, IdleShutdown.NEVER},
                        state.coreIdleTimeoutMinutes,
                        value -> listener.onCoreIdleTimeoutChanged((Long) value)
                )
        );
        addSettingBlock(
                perfCard,
                false,
                t("Термоконтроль", "Thermal pacing"),
                t(
                        "При нагреве можно отложить запуск на срок до 60 секунд.",
                        "Waits up to 60s for clocks to recover on a hot phone before dispatching."
                ),
                segments(
                        new String[]{t("Подождать", "Wait"), t("Сразу", "Immediately")},
                        new Boolean[]{Boolean.TRUE, Boolean.FALSE},
                        state.thermalPacing,
                        value -> listener.onThermalPacingChanged((Boolean) value)
                )
        );
        addSettingBlock(
                perfCard,
                false,
                t("Сжатие в простое", "Idle compaction"),
                t(
                        "При заполнении окна на 55% агент может кратко пересказать историю.",
                        "When the context is 55% full the agent can summarize the history."
                ),
                segments(
                        new String[]{t("Авто", "Auto"), t("Вручную", "Manual")},
                        new Boolean[]{Boolean.TRUE, Boolean.FALSE},
                        state.smartCompaction,
                        value -> listener.onSmartCompactionChanged((Boolean) value)
                )
        );
    }

    private void appearance(LinearLayout lookCard, State state) {
        addSettingBlock(
                lookCard,
                true,
                t("Язык", "Language"),
                null,
                segments(
                        new String[]{"Русский", "English"},
                        new UiLanguage[]{UiLanguage.RUSSIAN, UiLanguage.ENGLISH},
                        state.language,
                        value -> listener.onLanguageChosen((UiLanguage) value)
                )
        );
        addSettingBlock(
                lookCard,
                false,
                t("Цветовая схема", "Colour scheme"),
                null,
                schemeSegments(state.schemeId)
        );
        Float[] scaleValues = new Float[DeckStyle.TEXT_SCALES.length];
        String[] scaleLabels = new String[DeckStyle.TEXT_SCALES.length];
        for (int i = 0; i < DeckStyle.TEXT_SCALES.length; i++) {
            scaleValues[i] = DeckStyle.TEXT_SCALES[i];
            scaleLabels[i] = Math.round(100 * DeckStyle.TEXT_SCALES[i]) + "%";
        }
        addSettingBlock(
                lookCard,
                false,
                t("Размер текста", "Text size"),
                null,
                segments(
                        scaleLabels,
                        scaleValues,
                        DeckStyle.normalizeScale(state.textScale),
                        value -> listener.onTextScaleChosen((Float) value)
                )
        );
    }

    private void access(LinearLayout accessCard, State state) {
        addSettingBlock(
                accessCard,
                true,
                t("Перезапись внешних файлов", "Overwrite files created elsewhere"),
                null,
                segments(
                        new String[]{t("Спросить", "Ask"), t("Без запроса", "Don’t ask")},
                        new Object[]{Boolean.TRUE, Boolean.FALSE},
                        state.askBeforeOverwrite,
                        value -> listener.onAskBeforeOverwriteChanged((Boolean) value)
                )
        );
        if (!state.accessProfiles.isEmpty()) {
            accessCard.addView(hairline(), hairlineLp());
            TextView profile = style.rowTitle(state.accessProfileLabel);
            profile.setPadding(0, style.dp(12), 0, style.dp(4));
            if (state.accessProfileLabel.contains("AUTONOMOUS")) profile.setTextColor(style.palette.warn);
            accessCard.addView(profile, matchWidth());
            TextView note = style.bodySecondary(state.accessProfileNote);
            note.setPadding(0, 0, 0, style.dp(12));
            accessCard.addView(note, matchWidth());
            for (ActionRow item : state.accessProfiles) {
                accessCard.addView(hairline(), hairlineLp());
                accessCard.addView(groupedActionItem(item));
            }
        }
    }

    private String signature(State state) {
        StringBuilder value = new StringBuilder()
                .append(state.schemeId).append('|')
                .append(state.textScale).append('|')
                .append(state.agentMode).append('|')
                .append(state.language).append('|')
                .append(state.maximumSpeed).append('|')
                .append(state.autostartCore).append('|')
                .append(state.coreIdleTimeoutMinutes).append('|')
                .append(state.thermalPacing).append('|')
                .append(state.tarkhContext).append('|').append(state.tarkhAuto).append('|')
                .append(state.noRecommendation).append('|')
                .append(state.smartCompaction).append('|')
                .append(state.askBeforeOverwrite).append('|')
                .append(state.accessProfileLabel).append('|')
                .append(state.accessProfileNote).append('|')
                .append(state.stopCoreLabel).append(state.onStopCore != null);
        if (state.calibration != null) {
            value.append('|').append(state.calibration.subtitle).append('|').append(state.calibration.action != null);
        }
        if (state.systemPrompt != null) {
            value.append('|').append(state.systemPrompt.title)
                    .append('|').append(state.systemPrompt.subtitle).append(state.systemPrompt.color);
        }
        for (ModelRow row : state.models) {
            value.append('|').append(row.title).append('|').append(row.meta)
                    .append('|').append(row.state).append('|').append(row.selected)
                    .append('|').append(row.recommended).append('|').append(row.stage)
                    .append('|').append(row.measurement).append('|').append(row.deleteSource)
                    .append('|').append(row.available).append('|').append(row.progressPercent)
                    .append('|').append(row.stateColor)
                    .append('|').append(row.actionLabel).append('|').append(row.action != null)
                    .append('|').append(row.secondaryLabel).append('|').append(row.secondary != null)
                    .append('|').append(row.details != null);
        }
        for (ActionRow row : state.accessProfiles) {
            value.append('|').append(row.title).append('|').append(row.subtitle).append(row.color).append(row.action != null);
        }
        for (ActionRow row : state.maintenance) {
            value.append('|').append(row.title).append('|').append(row.subtitle).append(row.color).append(row.action != null);
        }
        for (InfoRow row : state.info) {
            value.append('|').append(row.label).append('|').append(row.value)
                    .append('|').append(row.color);
        }
        return value.toString();
    }

    private String t(String russian, String english) {
        return language.pick(russian, english);
    }

    private void heading(View view) {
        if (android.os.Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
    }

    private static final View.AccessibilityDelegate BUTTON = new View.AccessibilityDelegate() {
        @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo node) {
            super.onInitializeAccessibilityNodeInfo(host, node);
            node.setClassName(android.widget.Button.class.getName());
        }
    };

    private static final View.AccessibilityDelegate OPTION = new View.AccessibilityDelegate() {
        @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo node) {
            super.onInitializeAccessibilityNodeInfo(host, node);
            node.setClassName(android.widget.RadioButton.class.getName());
            node.setCheckable(true);
            node.setChecked(host.isSelected());
        }
    };

    private LinearLayout vertical() {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private LinearLayout card() {
        LinearLayout card = vertical();
        card.setBackground(style.round(style.palette.cardFill, 16));
        card.setPadding(style.dp(16), style.dp(4), style.dp(16), style.dp(4));
        LinearLayout.LayoutParams lp = matchWidth();
        lp.topMargin = style.dp(12);
        column.addView(card, lp);
        return card;
    }

    private void disclosure(LinearLayout parent, String key, String label, String summary,
                            Consumer<LinearLayout> build) {
        LinearLayout header = new LinearLayout(getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBaselineAligned(false);
        header.setMinimumHeight(style.dp(52));
        header.setPadding(0, style.dp(12), 0, style.dp(12));
        header.setBackground(new RippleDrawable(ColorStateList.valueOf(style.palette.stroke),
                null, style.round(0xFFFFFFFF, 12)));
        LinearLayout copy = vertical();
        TextView title = style.rowTitle(label);
        if (key.equals("models")) title.setTextColor(style.palette.accent);
        copy.addView(title, matchWidth());
        TextView note = style.caption(summary);
        note.setTextColor(key.equals("models") ? style.palette.warn : style.palette.textSecondary);
        note.setPadding(0, style.dp(4), 0, 0);
        copy.addView(note, matchWidth());
        header.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View arrow = new Chevron(getContext(), style);
        header.addView(arrow, new LinearLayout.LayoutParams(style.dp(24), style.dp(24)));
        header.setAccessibilityDelegate(BUTTON);
        parent.addView(header, matchWidth());
        LinearLayout body = vertical();
        parent.addView(body, matchWidth());
        Runnable update = () -> {
            boolean expanded = open.contains(key);
            if (expanded && body.getChildCount() == 0) {
                LinearLayout items = vertical();
                build.accept(items);
                body.addView(hairline(), hairlineLp());
                body.addView(items, matchWidth());
            }
            boolean showSummary = !expanded && !summary.isEmpty();
            note.setVisibility(showSummary ? VISIBLE : GONE);
            arrow.setRotation(expanded ? -90 : 90);
            body.setVisibility(expanded ? VISIBLE : GONE);
            header.setContentDescription(label + (showSummary ? ", " + summary : "")
                    + (expanded ? t(", развернуто, свернуть", ", expanded, collapse")
                                : t(", свернуто, развернуть", ", collapsed, expand")));
        };
        style.clickable(header, () -> {
            style.hapticTick(header);
            if (!open.add(key)) open.remove(key);
            update.run();
        });
        update.run();
    }

    private void addSettingBlock(
            LinearLayout card,
            boolean first,
            String title,
            String caption,
            View control
    ) {
        if (!first) card.addView(hairline(), hairlineLp());
        LinearLayout block = new LinearLayout(getContext());
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, style.dp(12), 0, style.dp(12));

        TextView name = style.rowTitle(title);
        heading(name);
        block.addView(name, matchWidth());
        if (control instanceof LinearLayout choices) {
            for (int i = 0; i < choices.getChildCount(); i++) {
                View option = choices.getChildAt(i);
                CharSequence label = option instanceof TextView text ? text.getText() : option.getContentDescription();
                option.setContentDescription(title + ", " + label);
                option.setAccessibilityDelegate(OPTION);
            }
        }
        if (caption != null && !caption.isEmpty()) {
            TextView note = style.caption(caption);
            note.setTextColor(style.palette.textSecondary);
            LinearLayout.LayoutParams noteLp = matchWidth();
            noteLp.topMargin = style.dp(4);
            block.addView(note, noteLp);
        }
        LinearLayout.LayoutParams controlLp = matchWidth();
        controlLp.topMargin = style.dp(8);
        block.addView(control, controlLp);
        card.addView(block, matchWidth());
    }

    private enum ModelGroup {
        READY, PREPARING, CATALOG;

        static ModelGroup of(ModelLifecycle.Stage stage) {
            return switch (stage) {
                case INSTALLED, ACTIVE -> READY;
                case DOWNLOADING, VERIFYING, INSTALLING, INCOMING, VERIFIED -> PREPARING;
                default -> CATALOG;
            };
        }

        String label(UiLanguage language) {
            return switch (this) {
                case READY -> language.pick("На телефоне", "On this phone");
                case PREPARING -> language.pick("Подготовка", "Setup");
                case CATALOG -> language.pick("Каталог", "Catalog");
            };
        }
    }

    /** A row never starts a download, cancels it, or deletes its source on the first tap. */
    private View compactModel(ModelRow model) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.dp(56));
        row.setPadding(0, style.dp(10), 0, style.dp(10));
        LinearLayout copy = vertical();
        copy.addView(style.rowTitle(model.title), matchWidth());
        String meta = (model.recommended ? t("Рекомендуем · ", "Recommended · ") : "") + model.meta;
        TextView info = style.monoMeta(meta, style.palette.textSecondary);
        info.setPadding(0, style.dp(3), 0, 0);
        copy.addView(info, matchWidth());
        boolean status = model.stage != ModelLifecycle.Stage.INSTALLED
                && model.stage != ModelLifecycle.Stage.MISSING;
        if (status || !model.measurement.isEmpty()) {
            String value = status ? model.state : model.measurement;
            TextView note = style.monoMeta(value, !status ? style.palette.ok :
                    model.stateColor == style.palette.muted ? style.palette.textSecondary : model.stateColor);
            note.setPadding(0, style.dp(3), 0, 0);
            copy.addView(note, matchWidth());
        }
        if (model.progressPercent >= 0) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, style.dp(4));
            lp.topMargin = style.dp(6);
            copy.addView(new ProgressBarView(getContext(), style, model.progressPercent), lp);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        if (model.details != null) {
            row.addView(new Chevron(getContext(), style), new LinearLayout.LayoutParams(style.dp(24), style.dp(24)));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(style.palette.stroke),
                    null, style.round(0xffffffff, 10)));
            row.setContentDescription(t("Подробнее о модели ", "Details for ") + model.title
                    + ", " + meta + ", " + model.state
                    + (model.measurement.isEmpty() ? "" : ", " + model.measurement));
            row.setAccessibilityDelegate(BUTTON);
            style.clickable(row, () -> {
                style.hapticTick(row);
                model.details.run();
            });
        }
        return row;
    }

    private View modelRow(ModelRow model, Runnable stop) {
        LinearLayout row = vertical();
        row.setPadding(0, style.dp(4), 0, style.dp(12));
        LinearLayout head = new LinearLayout(getContext());
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setMinimumHeight(style.dp(48));
        LinearLayout name = vertical();
        if (model.recommended || model.selected) {
            String role = model.selected ? t("Выбранная модель", "Selected model") : "";
            if (model.recommended) role += (role.isEmpty() ? "" : " · ") + t("Рекомендуем", "Recommended");
            TextView label = style.monoLabel(role, style.palette.accent);
            label.setPadding(0, style.dp(8), 0, style.dp(4));
            name.addView(label, matchWidth());
        }
        TextView title = model.selected ? style.cardTitle(model.title) : style.rowTitle(model.title);
        heading(title);
        name.addView(title, matchWidth());
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // Details are separate from every action, including cancellation and source deletion.
        if (model.details != null) {
            ImageButton info = new ImageButton(getContext());
            info.setImageResource(R.drawable.ic_info);
            info.setImageTintList(ColorStateList.valueOf(style.palette.textSecondary));
            info.setContentDescription(t("Подробнее о модели ", "Details for ") + model.title);
            info.setTooltipText(t("Подробнее о модели", "Model details"));
            info.setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14));
            info.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(style.palette.stroke), null,
                    style.round(0xffffffff, 24)));
            style.clickable(info, () -> {
                style.hapticTick(info);
                model.details.run();
            });
            head.addView(info, new LinearLayout.LayoutParams(style.dp(48), style.dp(48)));
        }
        row.addView(head, matchWidth());
        TextView meta = style.caption(model.meta);
        meta.setTextColor(style.palette.textSecondary);
        meta.setPadding(0, style.dp(4), 0, 0);
        row.addView(meta, matchWidth());
        if (!model.measurement.isEmpty()) {
            TextView sample = style.monoMeta(model.measurement, style.palette.accent);
            sample.setPadding(0, style.dp(5), 0, 0);
            row.addView(sample, matchWidth());
        }
        if (!model.state.isEmpty()) {
            TextView status = style.bodySecondary(model.state.substring(0, 1).toUpperCase(Locale.ROOT)
                    + model.state.substring(1));
            status.setTextColor(model.stateColor == style.palette.muted
                    ? style.palette.textSecondary : model.stateColor);
            status.setPadding(0, style.dp(8), 0, 0);
            row.addView(status, matchWidth());
        }
        if (model.progressPercent >= 0) {
            ProgressBarView bar = new ProgressBarView(getContext(), style, model.progressPercent);
            bar.setContentDescription(model.title + ", " + model.progressPercent + "%");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, style.dp(4));
            lp.topMargin = style.dp(8);
            row.addView(bar, lp);
        }
        if (model.actionLabel != null) {
            addModelAction(row, model, model.actionLabel, model.action, true, model.available, style.palette.accent);
        }
        if (stop != null) {
            addModelAction(row, model, t("Остановить ядро", "Stop core"), stop, false, true, style.palette.accent);
        }
        if (model.secondaryLabel != null && !model.deleteSource) {
            addModelAction(row, model, model.secondaryLabel, model.secondary,
                    false, true, style.palette.textSecondary);
        }
        return row;
    }

    private void addModelAction(LinearLayout row, ModelRow model, String label, Runnable action,
                                boolean primary, boolean available, int color) {
        boolean enabled = available && action != null;
        Runnable run = enabled ? action : () -> { };
        TextView button = primary && model.selected ? style.primaryButton(label, run)
                : style.outlinedButton(label, color, run);
        button.setEnabled(enabled);
        if (!enabled) button.setAlpha(0.55f);
        button.setContentDescription(label + ", " + model.title);
        button.setAccessibilityDelegate(BUTTON);
        button.setMinHeight(style.dp(48));
        LinearLayout.LayoutParams lp = matchWidth();
        lp.topMargin = style.dp(8);
        row.addView(button, lp);
    }

    private View groupedActionItem(ActionRow action) {
        LinearLayout row = buildActionRowContent(action);
        row.setPadding(style.dp(2), style.dp(12), style.dp(2), style.dp(12));
        row.setBackground(new RippleDrawable(
                ColorStateList.valueOf(Palette.withAlpha(style.palette.accent, 0x20)),
                null,
                style.round(0xFFFFFFFF, 10)
        ));
        return row;
    }

    private LinearLayout buildActionRowContent(ActionRow action) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
        row.setAccessibilityDelegate(BUTTON);
        row.setContentDescription(action.title + (action.subtitle == null ? "" : ", " + action.subtitle));
        if (action.action != null) style.clickable(row, () -> {
            style.hapticTick(row);
            action.action.run();
        });

        LinearLayout textCol = new LinearLayout(getContext());
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = style.rowTitle(action.title);
        title.setTextColor(action.color);
        textCol.addView(title);
        if (action.subtitle != null && !action.subtitle.isEmpty()) {
            TextView subtitle = style.caption(action.subtitle);
            subtitle.setTextColor(style.palette.textSecondary);
            LinearLayout.LayoutParams subtitleLp = matchWidth();
            subtitleLp.topMargin = style.dp(4);
            textCol.addView(subtitle, subtitleLp);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        if (action.action != null) row.addView(new Chevron(getContext(), style),
                new LinearLayout.LayoutParams(style.dp(24), style.dp(24)));
        return row;
    }

    private View infoRow(InfoRow info) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, style.dp(10), 0, style.dp(10));
        TextView label = style.caption(info.label);
        label.setTextColor(style.palette.textSecondary);
        TextView value = style.bodySecondary(info.value);
        value.setTextColor(info.color == style.palette.muted ? style.palette.textSecondary : info.color);
        value.setGravity(Gravity.END);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f
        ));
        row.addView(value, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f
        ));
        return row;
    }

    private interface SegmentChosen {
        void accept(Object value);
    }

    private View schemeSegments(String currentSchemeId) {
        Palette nord = Palette.nord();
        Palette deck = Palette.deck();
        String[] labels = {"Nord", "Deck"};
        String[] ids = {Palette.SCHEME_NORD, Palette.SCHEME_DECK};
        Palette[] previews = {nord, deck};

        LinearLayout group = new LinearLayout(getContext());
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setBaselineAligned(false);
        group.setBackground(style.round(style.palette.background, 14));
        group.setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4));

        for (int index = 0; index < labels.length; index++) {
            boolean active = ids[index].equals(currentSchemeId);
            LinearLayout seg = new LinearLayout(getContext());
            seg.setOrientation(LinearLayout.HORIZONTAL);
            seg.setSelected(active);
            seg.setContentDescription(labels[index]);
            seg.setGravity(Gravity.CENTER);
            seg.setMinimumHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
            seg.setPadding(style.dp(8), style.dp(10), style.dp(8), style.dp(10));
            if (active) {
                seg.setBackground(style.round(style.palette.accent, 10));
            } else {
                seg.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(Palette.withAlpha(style.palette.accent, 0x20)),
                        null,
                        style.round(0xFFFFFFFF, 10)
                ));
            }
            seg.addView(new SwatchView(
                    getContext(),
                    previews[index].background,
                    previews[index].accent,
                    active ? style.palette.background : style.palette.stroke
            ), new LinearLayout.LayoutParams(style.dp(14), style.dp(14)));

            TextView label = style.monoButton(
                    labels[index],
                    active ? style.palette.background : style.palette.textSecondary
            );
            LinearLayout.LayoutParams labelLp = wrap();
            labelLp.leftMargin = style.dp(8);
            seg.addView(label, labelLp);

            String id = ids[index];
            if (!active) {
                style.clickable(seg, () -> {
                    style.hapticTick(seg);
                    listener.onSchemeChosen(id);
                });
            }
            group.addView(seg, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            ));
        }
        return group;
    }

    private View segments(
            String[] labels,
            Object[] values,
            Object current,
            SegmentChosen chosen
    ) {
        LinearLayout group = new LinearLayout(getContext());
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setBaselineAligned(false);
        group.setBackground(style.round(style.palette.background, 14));
        group.setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4));
        boolean dense = labels.length >= 4;
        for (int index = 0; index < labels.length; index++) {
            boolean active = values[index].equals(current);
            TextView segment = style.monoButton(
                    labels[index], active ? style.palette.background : style.palette.textSecondary
            );
            segment.setGravity(Gravity.CENTER);
            segment.setSelected(active);
            segment.setLetterSpacing(0);
            if (dense) segment.setTextSize(12 * style.textScale());
            segment.setPadding(style.dp(dense ? 2 : 4), style.dp(8), style.dp(dense ? 2 : 4), style.dp(8));
            segment.setMinHeight(style.dp(DeckStyle.MIN_TOUCH_DP));
            if (active) {
                segment.setBackground(style.round(style.palette.accent, 10));
            } else {
                segment.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(Palette.withAlpha(style.palette.accent, 0x20)),
                        null,
                        style.round(0xFFFFFFFF, 10)
                ));
            }
            Object value = values[index];
            if (!active) {
                style.clickable(segment, () -> {
                    style.hapticTick(segment);
                    chosen.accept(value);
                });
            }
            group.addView(segment, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            ));
        }
        return group;
    }

    private View hairline() {
        View view = new View(getContext());
        view.setBackgroundColor(style.palette.strokeFaint);
        return view;
    }

    private LinearLayout.LayoutParams hairlineLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, style.dp(1)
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

    /** Dual-tone palette swatch for the NORD / DECK switcher. */
    private static final class SwatchView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int bg;
        private final int accent;
        private final int border;

        SwatchView(Context context, int bg, int accent, int border) {
            super(context);
            this.bg = bg;
            this.accent = accent;
            this.border = border;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float r = Math.min(getWidth(), getHeight()) / 2f;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            canvas.drawCircle(cx, cy, r - 1f, paint);
            paint.setColor(accent);
            canvas.drawCircle(cx, cy, r * 0.45f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(border);
            canvas.drawCircle(cx, cy, r - 1f, paint);
        }
    }

    private static final class Chevron extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);

        Chevron(Context context, DeckStyle style) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            pen.setColor(style.palette.textSecondary);
            pen.setStrokeWidth(style.dpf(1.75f));
            pen.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() / 2f;
            float y = getHeight() / 2f;
            float d = x / 3f;
            canvas.drawLine(x - d / 2, y - d, x + d / 2, y, pen);
            canvas.drawLine(x + d / 2, y, x - d / 2, y + d, pen);
        }
    }

    /** Rounded 4 dp progress track; no platform widget, so it carries no theme of its own. */
    private static final class ProgressBarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final DeckStyle style;
        private final int percent;

        ProgressBarView(Context context, DeckStyle style, int percent) {
            super(context);
            this.style = style;
            this.percent = Math.max(0, Math.min(100, percent));
            paint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float radius = getHeight() / 2f;
            paint.setColor(style.palette.background);
            canvas.drawRoundRect(0f, 0f, getWidth(), getHeight(), radius, radius, paint);
            if (percent <= 0) return;
            float fillWidth = Math.max(getHeight(), getWidth() * percent / 100f);
            paint.setColor(style.palette.accent);
            canvas.drawRoundRect(0f, 0f, Math.min(getWidth(), fillWidth), getHeight(), radius, radius, paint);
        }
    }
}
