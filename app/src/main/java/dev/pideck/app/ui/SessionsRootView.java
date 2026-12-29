package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;


import dev.pideck.app.core.UiLanguage;

/**
 * СЕССИИ: what is on disk, and how to get back to it.
 *
 * <p>The list is filled from a Termux-side probe, so the view renders whatever descriptors the
 * activity managed to collect and says so plainly when it collected none.
 */
@SuppressLint("ViewConstructor")
public final class SessionsRootView extends ScrollView {
    /** One saved conversation. */
    public static final class SessionRow {
        final String id;
        public final String title;
        public final String question;
        public final String check;
        public final String meta;
        public final boolean current;
        /** Age marker used for older sessions. */
        public final boolean stale;
        public final Runnable open;
        /** Renames the session on this phone only. */
        public final Runnable rename;
        /** Moves an inactive session into the archive; null for the current one. */
        public final Runnable archive;

        public SessionRow(
                String title, String meta, boolean current, boolean stale, Runnable open
        ) {
            this(title, meta, current, stale, open, null, null);
        }

        public SessionRow(
                String title, String meta, boolean current, boolean stale, Runnable open,
                Runnable rename, Runnable archive
        ) {
            this("", title, "", "", meta, current, stale, open, rename, archive);
        }

        SessionRow(String id, String title, String question, String check, String meta, boolean current, boolean stale,
                   Runnable open, Runnable rename, Runnable archive) {
            this.id = id;
            this.title = title;
            this.question = question;
            this.check = check;
            this.meta = meta;
            this.current = current;
            this.stale = stale;
            this.open = open;
            this.rename = rename;
            this.archive = archive;
        }
    }

    /** A titled group of rows: «СЕГОДНЯ», «РАНЬШЕ». */
    public static final class Group {
        public final String label;
        public final List<SessionRow> rows = new ArrayList<>();

        public Group(String label) {
            this.label = label;
        }
    }

    public static final class State {
        public final List<Group> groups = new ArrayList<>();
        public String emptyNote = "";
        public String searchScope = "";
        public Runnable onLoadMore;
        public String footer = "";
        public String archiveLabel = "";
        public Runnable onArchive;
        public Runnable onNewSession;
        public Runnable onClear;
    }

    private final DeckStyle style;
    private final LinearLayout header, searchBar, list, actions, pagination;
    private final EditText search;
    private final TextView clear, noMatches, note, scope;
    private final UiLanguage language;
    private String lastSignature = "";

    public SessionsRootView(Context context, DeckStyle style, UiLanguage language) {
        super(context);
        this.style = style;
        this.language = language == null ? UiLanguage.RUSSIAN : language;
        setVerticalScrollBarEnabled(false);
        setFillViewport(true);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(24));
        column.setFocusableInTouchMode(true);
        addView(column, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        column.addView(header, full(0));

        Palette p = style.palette;
        searchBar = new LinearLayout(context);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(style.outlined(p.cardFill, p.stroke, 16));
        search = new EditText(context);
        search.setBackground(null);
        search.setSingleLine(true);
        search.setTypeface(style.sansTypeface());
        search.setTextSize(15f * style.textScale());
        search.setHint(t("Поиск по названию", "Search by title"));
        search.setHintTextColor(p.textSecondary);
        search.setTextColor(p.text);
        search.setPadding(style.dp(16), style.dp(12), style.dp(12), style.dp(12));
        search.setMinimumHeight(style.dp(48));
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            return true;
        });
        searchBar.addView(search, flexible());
        clear = style.body("×");
        clear.setGravity(Gravity.CENTER);
        clear.setContentDescription(t("Очистить поиск", "Clear search"));
        style.clickable(clear, () -> search.setText(""));
        searchBar.addView(clear, new LinearLayout.LayoutParams(style.dp(48), style.dp(48)));
        column.addView(searchBar, full(16));
        scope = style.caption("");
        scope.setTextColor(p.textSecondary);
        column.addView(scope, full(6));
        list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        column.addView(list, full(0));
        noMatches = style.bodySecondary(t("Совпадений нет", "No matching sessions"));
        noMatches.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(noMatches, full(24));
        pagination = new LinearLayout(context);
        column.addView(pagination, full(12));
        note = style.bodySecondary("");
        column.addView(note, full(16));
        actions = new LinearLayout(context);
        actions.setGravity(Gravity.CENTER);
        column.addView(actions, 1, full(4));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) { filter(); }
        });
    }

    private LinearLayout.LayoutParams full(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = style.dp(top);
        return lp;
    }

    private LinearLayout.LayoutParams flexible() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private void hideKeyboard() {
        if (!search.hasFocus()) return;
        InputMethodManager ime = getContext().getSystemService(InputMethodManager.class);
        if (ime != null) ime.hideSoftInputFromWindow(search.getWindowToken(), 0);
        search.clearFocus();
    }

    @Override public void setVisibility(int visibility) {
        if (visibility != VISIBLE && search != null) hideKeyboard();
        super.setVisibility(visibility);
    }

    public void render(State state) {
        String signature = signature(state);
        if (signature.equals(lastSignature)) return;
        lastSignature = signature;
        header.removeAllViews();
        LinearLayout headings = new LinearLayout(getContext());
        headings.setOrientation(LinearLayout.VERTICAL);
        headings.addView(style.screenTitle(t("Сессии", "Sessions")), full(0));
        TextView summary = style.caption(state.footer);
        summary.setTextColor(style.palette.textSecondary);
        headings.addView(summary, full(4));
        header.addView(headings, flexible());
        if (state.onNewSession != null) {
            TextView create = style.primaryButton(t("+ Новая", "+ New"), () -> {
                hideKeyboard();
                state.onNewSession.run();
            });
            create.setContentDescription(t("Новая сессия", "New session"));
            create.setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12));
            create.setBackground(style.round(style.palette.accent, 16));
            header.addView(create);
        }

        // Keep the input attached even while Termux updates the rows.
        list.removeAllViews();
        for (Group group : state.groups) {
            for (SessionRow row : group.rows) if (row.current) list.addView(sessionRow(row));
        }
        for (Group group : state.groups) {
            TextView label = style.rowTitle(group.label);
            label.setTextColor(style.palette.textSecondary);
            if (android.os.Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
            list.addView(label, full(24));
            for (SessionRow row : group.rows) if (!row.current) list.addView(sessionRow(row));
        }
        searchBar.setVisibility(state.groups.isEmpty() ? GONE : VISIBLE);
        if (state.groups.isEmpty() && search.length() > 0) search.setText("");
        scope.setText(state.searchScope);
        scope.setVisibility(state.groups.isEmpty() || state.searchScope.isBlank() ? GONE : VISIBLE);
        pagination.removeAllViews();
        if (state.onLoadMore != null) {
            pagination.addView(style.inlineAction(t("Загрузить ещё сессии", "Load older sessions"),
                    style.palette.accent, () -> {
                        hideKeyboard();
                        state.onLoadMore.run();
                    }), full(0));
        }
        pagination.setVisibility(state.onLoadMore == null ? GONE : VISIBLE);
        note.setText(state.emptyNote);
        note.setVisibility(state.emptyNote.isEmpty() ? GONE : VISIBLE);
        actions.removeAllViews();
        // Bulk actions stay above the list and disappear while a filter is active.
        if (state.onArchive != null) {
            actions.addView(style.inlineAction(state.archiveLabel, style.palette.textSecondary,
                    () -> confirmArchive(state.onArchive)), flexible());
        }
        if (state.onClear != null) {
            TextView clearAll = style.inlineAction(t("Очистить все", "Clear all"),
                    style.palette.errorText, () -> {
                        hideKeyboard();
                        state.onClear.run(); // Activity confirms and checks for active turns.
                    });
            clearAll.setContentDescription(t("Очистить все сессии", "Clear all sessions"));
            actions.addView(clearAll, flexible());
        }
        filter();
    }

    private void confirmArchive(Runnable archiveAll) {
        hideKeyboard();
        DeckDialogs.show(new AlertDialog.Builder(getContext())
                .setTitle(t("Архивировать все сессии?", "Archive all sessions?"))
                .setMessage(t("Все сессии, включая текущую, переместятся в архив Termux. "
                                + "Они больше не будут доступны в этом списке.",
                        "All sessions, including the current one, will move to the Termux archive. "
                                + "They will no longer open from this list."))
                .setNegativeButton(t("Отмена", "Cancel"), null)
                .setPositiveButton(t("В архив", "Archive"), (d, w) -> archiveAll.run()), style);
    }

    private void filter() {
        String query = search.getText().toString().trim().toLowerCase(language.locale);
        clear.setVisibility(search.length() == 0 ? GONE : VISIBLE);
        boolean any = false;
        View heading = null;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (!(child.getTag() instanceof String title)) {
                heading = child;
                heading.setVisibility(GONE);
                continue;
            }
            boolean match = title.contains(query);
            child.setVisibility(match ? VISIBLE : GONE);
            if (match && heading != null) heading.setVisibility(VISIBLE);
            any |= match;
        }
        noMatches.setVisibility(!any && !query.isEmpty() ? VISIBLE : GONE);
        actions.setVisibility(query.isEmpty() && actions.getChildCount() > 0 ? VISIBLE : GONE);
    }

    private String signature(State state) {
        StringBuilder value = new StringBuilder()
                .append(state.searchScope).append('|').append(state.onLoadMore != null).append('|')
                .append(state.emptyNote).append('|')
                .append(state.footer).append('|')
                .append(state.archiveLabel).append('|')
                .append(state.onNewSession != null).append('|')
                .append(state.onClear != null).append('|')
                .append(state.onArchive != null);
        for (Group group : state.groups) {
            value.append('|').append(group.label);
            for (SessionRow row : group.rows) {
                value.append('|').append(row.id).append('|').append(row.title).append('|').append(row.meta)
                        .append('|').append(row.question).append('|').append(row.check)
                        .append('|').append(row.current).append('|').append(row.stale)
                        .append('|').append(row.open != null)
                        .append('|').append(row.rename != null)
                        .append('|').append(row.archive != null);
            }
        }
        return value.toString();
    }

    private View sessionRow(SessionRow row) {
        LinearLayout view = new LinearLayout(getContext());
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setTag(row.title.toLowerCase(language.locale));
        view.setPadding(style.dp(16), style.dp(12), style.dp(4), style.dp(12));
        view.setMinimumHeight(style.dp(64));
        Palette p = style.palette;
        view.setBackground(style.pressable(
                row.current ? p.surfaceTint(p.accent, 0.1f) : p.cardFill,
                p.cardFillHover, row.current ? p.accent : p.stroke, 16));
        Runnable open = row.open;
        if (row.current && getContext() instanceof DeckView.Listener listener) {
            open = () -> listener.onTabSelected(TabBarView.TAB_CONSOLE);
        }
        Runnable action = open;
        if (action != null) {
            style.clickable(view, () -> {
                hideKeyboard();
                style.hapticTick(view);
                action.run();
            });
        }
        LinearLayout text = new LinearLayout(getContext());
        text.setOrientation(LinearLayout.VERTICAL);
        if (row.current) text.addView(style.monoLabel(t("Текущая сессия", "Current session"), p.accent));
        TextView title = style.rowTitle(row.title);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (row.stale && !row.current) title.setTextColor(p.textSecondary);
        text.addView(title, full(row.current ? 4 : 0));
        if (!row.question.isBlank()) {
            TextView preview = style.bodySecondary(row.question);
            preview.setMaxLines(2);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(preview, full(4));
        }
        String status = SessionsScreen.checkLabel(row.check, language);
        if (!status.isEmpty()) {
            TextView check = style.caption(status);
            check.setTextColor(switch (row.check) {
                case "passed" -> p.ok;
                case "failed", "infra_error" -> p.errorText;
                default -> p.textSecondary;
            });
            text.addView(check, full(6));
        }
        TextView meta = style.caption(row.meta);
        meta.setTextColor(p.textSecondary);
        text.addView(meta, full(4));
        view.addView(text, flexible());

        if (row.rename != null || row.archive != null) {
            TextView more = style.cardTitle("•••");
            more.setGravity(Gravity.CENTER);
            more.setTextColor(p.textSecondary);
            more.setContentDescription(t("Действия с сессией ", "Session actions for ") + row.title);
            more.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(style.palette.stroke), null, style.round(p.text, 24)));
            style.clickable(more, () -> {
                style.hapticTick(more);
                showActions(more, row);
            });
            view.addView(more, new LinearLayout.LayoutParams(style.dp(48), style.dp(48)));
            view.setOnLongClickListener(ignored -> {
                style.hapticTick(view);
                showActions(more, row);
                return true;
            });
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = style.dp(row.current ? 16 : 8);
        view.setLayoutParams(lp);
        return view;
    }

    private void showActions(View anchor, SessionRow row) {
        hideKeyboard();
        PopupMenu menu = new PopupMenu(getContext(), anchor);
        if (row.rename != null) menu.getMenu().add(0, 1, 0, t("Переименовать", "Rename"));
        if (row.archive != null) menu.getMenu().add(0, 2, 1, t("В архив", "Archive"));
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1 && row.rename != null) row.rename.run();
            else if (item.getItemId() == 2 && row.archive != null) row.archive.run();
            else return false;
            return true;
        });
        menu.show();
    }

    private String t(String russian, String english) {
        return language.pick(russian, english);
    }
}
