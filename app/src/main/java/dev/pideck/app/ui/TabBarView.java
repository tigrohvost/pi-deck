package dev.pideck.app.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.pideck.app.core.UiLanguage;

/** Three equal destinations. A single selection pill mirrors the accessible selected state. */
@SuppressLint("ViewConstructor")
public final class TabBarView extends LinearLayout {
    public interface Listener {
        void onTabSelected(int index);
    }

    /** Console, the stream of prompts, trace and answers. */
    public static final int TAB_CONSOLE = 0;
    /** Core: model, colour scheme, maintenance. */
    public static final int TAB_CORE = 1;
    /** Sessions on disk. */
    public static final int TAB_SESSIONS = 2;

    private final DeckStyle style;
    private final String[] labels;
    private final FrameLayout[] glyphPills = new FrameLayout[3];
    private final GlyphView[] glyphs = new GlyphView[3];
    private final TextView[] captions = new TextView[3];
    private int selected = TAB_CONSOLE;

    public TabBarView(
            Context context,
            DeckStyle style,
            Listener listener,
            UiLanguage language
    ) {
        super(context);
        this.style = style;
        UiLanguage selectedLanguage = language == null
                ? UiLanguage.RUSSIAN : language;
        labels = new String[]{
                selectedLanguage.pick("Консоль", "Console"),
                selectedLanguage.pick("Ядро", "Core"),
                selectedLanguage.pick("Сессии", "Sessions")
        };
        setOrientation(HORIZONTAL);
        setBackgroundColor(style.palette.background);

        for (int index = 0; index < labels.length; index++) {
            addView(buildTab(index, listener), new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        }
        setSelectedTab(TAB_CONSOLE);
    }

    private View buildTab(int index, Listener listener) {
        LinearLayout tab = new LinearLayout(getContext());
        tab.setOrientation(VERTICAL);
        tab.setGravity(Gravity.CENTER_HORIZONTAL);
        tab.setMinimumHeight(style.dp(60));
        tab.setPadding(0, style.dp(8), 0, style.dp(4));
        tab.setBackground(new RippleDrawable(
                ColorStateList.valueOf(Palette.withAlpha(style.palette.accent, 0x26)),
                null,
                style.round(0xFFFFFFFF, 8)
        ));

        FrameLayout pill = new FrameLayout(getContext());
        glyphPills[index] = pill;
        GlyphView glyph = new GlyphView(getContext(), index);
        glyphs[index] = glyph;
        int glyphSize = style.dp(22);
        pill.addView(glyph, new FrameLayout.LayoutParams(glyphSize, glyphSize, Gravity.CENTER));
        int pillWidth = style.dp(56);
        int pillHeight = style.dp(30);
        tab.addView(pill, new LayoutParams(pillWidth, pillHeight));

        TextView caption = style.monoLabel(labels[index], style.palette.muted);
        caption.setGravity(Gravity.CENTER);
        captions[index] = caption;
        LayoutParams captionLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        captionLp.topMargin = style.dp(4);
        tab.addView(caption, captionLp);

        style.clickable(tab, () -> {
            style.hapticTick(tab);
            listener.onTabSelected(index);
        });
        return tab;
    }

    public void setSelectedTab(int index) {
        selected = index;
        int activeFill = style.palette.fill(style.palette.accent, 0.14f, 0xFF);
        for (int i = 0; i < labels.length; i++) {
            boolean active = i == index;
            int color = active ? style.palette.accent : style.palette.muted;
            captions[i].setTextColor(color);
            glyphs[i].setColor(color);
            glyphPills[i].setBackground(active ? style.round(activeFill, 16) : null);
            // Colour alone does not reach TalkBack; the selected state is announced.
            View tab = (View) captions[i].getParent();
            if (tab != null) tab.setSelected(active);
        }
    }

    public int selectedTab() {
        return selected;
    }

    private static final class GlyphView extends View {
        private final int destination;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        GlyphView(Context context, int destination) {
            super(context);
            this.destination = destination;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(1.8f);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.scale(getWidth() / 24f, getHeight() / 24f);
            path.reset();
            switch (destination) {
                case TAB_CONSOLE -> {
                    canvas.drawRoundRect(2, 3.5f, 22, 20.5f, 4, 4, paint);
                    path.moveTo(6.5f, 8.5f);
                    path.lineTo(10, 12);
                    path.lineTo(6.5f, 15.5f);
                    canvas.drawLine(13, 15.5f, 17.5f, 15.5f, paint);
                }
                case TAB_CORE -> {
                    canvas.drawRoundRect(5, 5, 19, 19, 3, 3, paint);
                    canvas.drawRoundRect(9, 9, 15, 15, 1, 1, paint);
                    for (int pin = 9; pin <= 15; pin += 6) {
                        canvas.drawLine(pin, 2, pin, 5, paint);
                        canvas.drawLine(pin, 19, pin, 22, paint);
                        canvas.drawLine(2, pin, 5, pin, paint);
                        canvas.drawLine(19, pin, 22, pin, paint);
                    }
                }
                case TAB_SESSIONS -> {
                    canvas.drawArc(3, 3, 21, 21, 207, 313, false, paint);
                    path.moveTo(3, 3.5f);
                    path.lineTo(3, 8.5f);
                    path.lineTo(8, 8.5f);
                    path.moveTo(12, 7.5f);
                    path.lineTo(12, 12.5f);
                    path.lineTo(15.5f, 14.5f);
                }
            }
            canvas.drawPath(path, paint);
            canvas.restore();
        }
    }
}
