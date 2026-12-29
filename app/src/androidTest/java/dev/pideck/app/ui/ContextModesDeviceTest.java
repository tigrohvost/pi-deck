package dev.pideck.app.ui;

import static org.junit.Assert.*;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import dev.pideck.app.core.UiLanguage;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the actual Core controls without loading weights or changing preferences. */
@RunWith(AndroidJUnit4.class)
public final class ContextModesDeviceTest {
    private static final int[] WINDOWS = {16384, 32768, 65536};

    @Test
    public void threeWindowsFitAndDispatchAtLargestTextSize() {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            for (UiLanguage lang : new UiLanguage[]{UiLanguage.RUSSIAN, UiLanguage.ENGLISH}) {
                AtomicInteger chosen = new AtomicInteger();
                CoreRootView root = create(context, lang, chosen);
                for (int current : WINDOWS) {
                    render(root, lang, current);
                    ViewGroup row = null;
                    int lastRight = 0;
                    for (int size : WINDOWS) {
                        String label = size / 1024 + "K";
                        TextView control = find(root, label);
                        assertNotNull(label, control);
                        if (row == null) row = (ViewGroup) control.getParent();
                        assertSame(row, control.getParent());
                        assertEquals(3, row.getChildCount());
                        assertEquals(size == current, control.isSelected());
                        assertEquals(1, control.getLineCount());
                        assertEquals(0, control.getLayout().getEllipsisCount(0));
                        int available = control.getWidth() - control.getTotalPaddingLeft()
                                - control.getTotalPaddingRight();
                        assertTrue(label, control.getPaint().measureText(label) <= available + 1);
                        assertTrue(control.getLeft() >= lastRight && control.getRight() <= row.getWidth());
                        lastRight = control.getRight();
                        if (size != current) {
                            chosen.set(0);
                            assertTrue(control.performClick());
                            assertEquals(size, chosen.get());
                        }
                    }
                }
            }
        });
    }

    @Test
    public void legacyWindowDoesNotSilentlySwitchAndOtherModelsHideTheControl() {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            AtomicInteger chosen = new AtomicInteger();
            CoreRootView root = create(context, UiLanguage.RUSSIAN, chosen);
            for (int old : new int[]{4096, 8192, 12288}) {
                render(root, UiLanguage.RUSSIAN, old);
                assertNull(find(root, old / 1024 + "K"));
                for (int size : WINDOWS) assertFalse(find(root, size / 1024 + "K").isSelected());
            }
            render(root, UiLanguage.RUSSIAN, 0);
            for (int size : WINDOWS) assertNull(find(root, size / 1024 + "K"));
            assertEquals(0, chosen.get());
        });
    }

    @Test public void automaticSizeCanBeEnabledAndAnExplicitSizeCancelsIt() {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            AtomicInteger chosen = new AtomicInteger(-1);
            CoreRootView root = create(instrumentation.getTargetContext(), UiLanguage.ENGLISH, chosen);
            render(root, UiLanguage.ENGLISH, 16384);
            assertTrue(find(root, "Manual").isSelected());
            assertTrue(find(root, "Auto").performClick());
            assertEquals(0, chosen.get());
            CoreRootView.State state = new CoreRootView.State();
            state.language = UiLanguage.ENGLISH;
            state.tarkhContext = 16384;
            state.tarkhAuto = true;
            root.render(state);
            assertTrue(find(root, "Auto").isSelected());
            assertFalse(find(root, "16K").isSelected());
            assertTrue(find(root, "16K").performClick());
            assertEquals(16384, chosen.get());
        });
    }

    private static CoreRootView create(Context context, UiLanguage lang, AtomicInteger chosen) {
        CoreRootView.Listener listener = (CoreRootView.Listener) Proxy.newProxyInstance(
                CoreRootView.Listener.class.getClassLoader(),
                new Class<?>[]{CoreRootView.Listener.class}, (proxy, method, args) -> {
                    if (method.getName().equals("onTarkhContextChanged")) chosen.set((Integer) args[0]);
                    return null;
                });
        float max = DeckStyle.TEXT_SCALES[DeckStyle.TEXT_SCALES.length - 1];
        return new CoreRootView(context, new DeckStyle(context, Palette.nord(), max), listener, lang);
    }

    private static void render(CoreRootView root, UiLanguage lang, int size) {
        CoreRootView.State state = new CoreRootView.State();
        state.tarkhContext = size;
        state.language = lang;
        state.textScale = DeckStyle.TEXT_SCALES[DeckStyle.TEXT_SCALES.length - 1];
        root.render(state);
        float density = root.getResources().getDisplayMetrics().density;
        root.measure(View.MeasureSpec.makeMeasureSpec(Math.round(360 * density), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(Math.round(800 * density), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getMeasuredWidth(), root.getMeasuredHeight());
    }

    private static TextView find(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView match = find(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }
}
