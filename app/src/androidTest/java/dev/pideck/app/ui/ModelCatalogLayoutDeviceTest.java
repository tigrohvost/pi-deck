package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import dev.pideck.app.core.ModelLifecycle;
import dev.pideck.app.core.UiLanguage;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Proxy;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** Catalog navigation and narrow-screen actions, without changing installed models. */
@RunWith(AndroidJUnit4.class)
public final class ModelCatalogLayoutDeviceTest {
    @Test
    public void modelListOpensOnDemandAndStaysOpenAcrossProgressRefreshes() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            CoreRootView view = createView(instrumentation.getTargetContext(), UiLanguage.ENGLISH);
            CoreRootView.State state = state(UiLanguage.ENGLISH, null, null);
            view.render(state);
            assertNotNull(findText(view, "Installed model"));
            assertNotNull(findText(view, "Mode"));
            assertNull(findText(view, "Bonsai 2 9B"));
            assertNull(findText(view, "Balanced model"));
            expand(view, "Other models (2)");
            assertNotNull(findText(view, "Bonsai 2 9B"));
            assertNotNull(findText(view, "Balanced model"));
            state.maximumSpeed = !state.maximumSpeed;
            view.render(state);
            assertNotNull(findText(view, "Bonsai 2 9B"));
            assertNotNull(findText(view, "Balanced model"));
            assertNotNull(findText(view, "Installed model"));
        });
    }

    @Test
    public void installedRowsPrecedeDownloadsAndTappingOnlyOpensDetails() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            AtomicInteger actions = new AtomicInteger();
            AtomicInteger details = new AtomicInteger();
            CoreRootView view = createView(instrumentation.getTargetContext(), UiLanguage.ENGLISH);
            CoreRootView.State state = state(UiLanguage.ENGLISH, null, null);
            state.models.add(new CoreRootView.ModelRow("Local model", "1 GiB", "Ready", 0,
                    false, false, true, -1, "Select and start", actions::incrementAndGet,
                    "Delete source", actions::incrementAndGet, details::incrementAndGet,
                    ModelLifecycle.Stage.INSTALLED, "Last answer · 388 tok · 21.6 tok/s", true));
            view.render(state);
            expand(view, "Other models (3)");
            TextView local = findText(view, "On this phone");
            TextView catalog = findText(view, "Catalog");
            assertNotNull(local);
            assertNotNull(catalog);
            ViewGroup groups = (ViewGroup) local.getParent();
            assertEquals(catalog.getParent(), groups);
            assertTrue(groups.indexOfChild(local) < groups.indexOfChild(catalog));
            assertNotNull(findText(view, "Last answer · 388 tok · 21.6 tok/s"));
            assertNull(findText(view, "Delete source"));
            expand(view, "Local model");
            assertEquals(1, details.get());
            assertEquals(0, actions.get());
        });
    }

    @Test
    public void detailsButtonOpensDetailsWithoutCancellingTheDownload() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            AtomicInteger cancellations = new AtomicInteger();
            AtomicInteger details = new AtomicInteger();
            CoreRootView view = createView(instrumentation.getTargetContext(), UiLanguage.ENGLISH);
            view.render(state(UiLanguage.ENGLISH, cancellations::incrementAndGet,
                    details::incrementAndGet));
            View info = findDescription(view, "Details for Installed model");
            assertNotNull(info);
            assertTrue(info.performClick());
            assertEquals(1, details.get());
            assertEquals(0, cancellations.get());
            assertTrue(findText(view, "Cancel download").performClick());
            assertEquals(1, cancellations.get());
        });
    }

    @Test
    public void modelActionsWrapInsideCardsAt320DpAndLargestTextScale() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            Context context = instrumentation.getTargetContext();
            for (UiLanguage language : UiLanguage.values()) {
                CoreRootView view = createView(context, language);
                view.render(state(language, () -> { }, () -> { }));
                expand(view, language.pick("Производительность", "Performance"));
                float density = context.getResources().getDisplayMetrics().density;
                int width = Math.round(320 * density);
                int height = Math.round(800 * density);
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                view.layout(0, 0, width, height);
                assertFits(findText(view, language.pick("Отменить загрузку", "Cancel download")));
                assertFits(findText(view, language.pick("Подключить файл модели", "Attach model file")));
                TextView cancel = findText(view, language.pick("Отменить загрузку", "Cancel download"));
                TextView attach = findText(view, language.pick("Подключить файл модели", "Attach model file"));
                assertEquals(cancel.getParent(), attach.getParent());
                assertTrue(cancel.getBottom() <= attach.getTop());
                assertEquals(cancel.getWidth(), attach.getWidth());
                int touch = Math.round(48 * density);
                assertTrue(cancel.getHeight() >= touch && attach.getHeight() >= touch);
                TextView thirty = findText(view, "30");
                assertNotNull(thirty);
                ViewGroup idleChoices = (ViewGroup) thirty.getParent();
                assertEquals(5, idleChoices.getChildCount());
                assertNotNull(findText(idleChoices, language.pick("Нет", "Off")));
                for (int i = 0; i < idleChoices.getChildCount(); i++) {
                    TextView choice = (TextView) idleChoices.getChildAt(i);
                    assertFits(choice);
                    assertEquals(thirty.getTop(), choice.getTop());
                    assertEquals(thirty.getHeight(), choice.getHeight());
                    assertTrue(choice.getBottom() <= idleChoices.getHeight()
                            - idleChoices.getPaddingBottom());
                }
            }
        });
    }

    private static void expand(View root, String label) {
        View control = findText(root, label);
        assertNotNull(control);
        while (!control.isClickable() && control.getParent() instanceof View parent) control = parent;
        assertTrue(control.performClick());
    }

    private static View findDescription(View view, String value) {
        if (value.equals(view.getContentDescription())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findDescription(group.getChildAt(i), value);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void assertFits(TextView button) {
        assertNotNull(button);
        assertNotNull(button.getLayout());
        View parent = (View) button.getParent();
        assertTrue(button.getRight() <= parent.getWidth() - parent.getPaddingRight());
        assertEquals(button.getText().length(),
                button.getLayout().getLineEnd(button.getLayout().getLineCount() - 1));
        for (int line = 0; line < button.getLayout().getLineCount(); line++) {
            assertEquals(0, button.getLayout().getEllipsisCount(line));
            assertTrue(button.getLayout().getLineWidth(line) <= button.getLayout().getWidth() + 1);
        }
    }

    private static CoreRootView createView(Context context, UiLanguage language) {
        CoreRootView.Listener listener = (CoreRootView.Listener) Proxy.newProxyInstance(
                CoreRootView.Listener.class.getClassLoader(),
                new Class<?>[]{CoreRootView.Listener.class}, (proxy, method, args) -> null);
        return new CoreRootView(context, new DeckStyle(context, Palette.nord(), 1.3f),
                listener, language);
    }

    private static CoreRootView.State state(UiLanguage language, Runnable cancel, Runnable details) {
        CoreRootView.State state = new CoreRootView.State();
        state.language = language;
        state.models.add(new CoreRootView.ModelRow("Installed model", "906 MiB", "50%", 0,
                true, true, 50, language.pick("Отменить загрузку", "Cancel download"), cancel,
                language.pick("Подключить файл модели", "Attach model file"), () -> { }, details));
        state.models.add(new CoreRootView.ModelRow("Balanced model", "1.49 GiB", "Not downloaded", 0,
                false, true, -1, null, null, null, null, details));
        state.models.add(new CoreRootView.ModelRow("Bonsai 2 9B", "1.86 GiB", "Candidate", 0,
                false, true, -1, null, null, null, null, details));
        return state;
    }

    private static TextView findText(View view, String text) {
        if (view instanceof TextView label && text.toUpperCase(Locale.ROOT).equals(
                label.getText().toString().toUpperCase(Locale.ROOT))) return label;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = findText(group.getChildAt(i), text);
                if (result != null) return result;
            }
        }
        return null;
    }
}
