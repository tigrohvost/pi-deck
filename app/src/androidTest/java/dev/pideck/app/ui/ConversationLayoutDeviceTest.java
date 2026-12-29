package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import dev.pideck.app.core.GenerationSpeed;
import dev.pideck.app.core.UiLanguage;

/** Regression coverage for the narrow conversation layouts shown on a 360 dp handset. */
@RunWith(AndroidJUnit4.class)
public final class ConversationLayoutDeviceTest {
    private static final float MAX_TEXT_SCALE =
            DeckStyle.TEXT_SCALES[DeckStyle.TEXT_SCALES.length - 1];

    @Test
    public void singleStopRemainsPinnedWhenTypingAndQueuingAtEveryTextScale() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            float density = context.getResources().getDisplayMetrics().density;
            for (float scale : DeckStyle.TEXT_SCALES) {
                for (int widthDp : new int[]{320, 360, 412}) {
                    DeckView deck = new DeckView(context, noOpListener(), Palette.deck(),
                            scale, UiLanguage.RUSSIAN);
                    deck.hideBootPanel();
                    deck.setComposerAvailability(true, false);
                    deck.setBusy(true, "Готовлю ответ");
                    deck.setStopAvailable(true);
                    int width = Math.round(widthDp * density);
                    int height = Math.round(640 * density);
                    deck.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                    deck.layout(0, 0, width, height);
                    TextView stop = findText(deck, "Стоп");
                    assertNotNull(stop);
                    View parent = (View) stop.getParent();
                    String size = "scale=" + scale + ", width=" + widthDp;
                    assertTrue("Stop is clipped at the top: " + size,
                            stop.getTop() >= parent.getPaddingTop());
                    assertTrue("Stop is clipped at the bottom: " + size,
                            stop.getBottom() <= parent.getHeight() - parent.getPaddingBottom());
                    assertTrue(stop.getHeight() >= Math.round(48 * density));
                    assertEquals(null, findText(deck, "■"));
                    deck.restorePrompt("Ещё один запрос");
                    assertNotNull(findText(deck, "В очередь"));
                    assertEquals(View.VISIBLE, stop.getVisibility());
                    deck.setQueueCount(1);
                    assertNotNull(findText(deck, "В очереди · ✕"));
                    assertEquals(View.VISIBLE, stop.getVisibility());
                    assertTrue(stop.isEnabled());
                    deck.setBusy(false, "");
                }
            }
        });
    }

    @Test
    public void failureAndPendingCallRemainVisibleAfterRestoringEightRows() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            for (UiLanguage language : UiLanguage.values()) {
                TraceFeedView feed = new TraceFeedView(context,
                        new DeckStyle(context, Palette.deck(), MAX_TEXT_SCALE), language);
                for (int i = 1; i <= 8; i++) {
                    ConsoleEntry call = ConsoleEntry.startTrace("turn", "call" + i, "read", "file" + i);
                    feed.add(i == 8 ? call : i == 4
                            ? call.withResult("error", "No access", ConsoleEntry.Outcome.FAILED, null)
                            : call.withResult("done", "", ConsoleEntry.Outcome.DONE, null));
                }
                measureAt360Dp(context, feed);
                View expand = feed.getChildAt(0);
                assertEquals(View.VISIBLE, expand.getVisibility());
                for (int i = 1; i <= 8; i++) {
                    assertEquals(i == 4 || i == 8 ? View.VISIBLE : View.GONE, feed.getChildAt(i).getVisibility());
                }
                assertTrue(expand.performClick());
                for (int i = 1; i <= 8; i++) assertEquals(View.VISIBLE, feed.getChildAt(i).getVisibility());
                assertTrue(expand.performClick());
                feed.add(ConsoleEntry.startTrace("turn", "retry", "read", "file4")
                        .withResult("done", "", ConsoleEntry.Outcome.DONE, null));
                assertNotNull(findText(feed, language.pick("Повтор удался", "Retry passed")));
                assertNotNull(findText(feed, "No access"));
            }
        });
    }

    @Test
    public void toolAfterPreambleIsAttachedToFinalAnswerAndSurvivesRestore() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            DeckView deck = new DeckView(instrumentation.getTargetContext(), noOpListener(),
                    Palette.deck(), MAX_TEXT_SCALE, UiLanguage.RUSSIAN);
            deck.hideBootPanel();
            deck.addEntry(new ConsoleEntry(ConsoleEntry.Channel.USER, "Создай файл"));
            deck.appendStreaming("Сейчас создам.");
            deck.startTrace("a", "b", "write", "result.txt");
            assertTrue(deck.completeTrace("a", "b", "write", "готово", "", ConsoleEntry.Outcome.DONE, null));
            deck.finishStreaming("Готово.");
            assertEquals(ConsoleEntry.Channel.AGENT, deck.entries().get(2).channel);
            for (int i = 0; i < 2; i++) {
                assertTrue(findText(deck, "Изменения файлов · 1  ▾").performClick());
                assertNotNull(findText(deck, "Записан · result.txt"));
                assertNotNull(findText(deck, "Скопировать путь и открыть Termux"));
                deck.setEntries(deck.entries());
            }
        });
    }

    @Test
    public void truncatedAnswersRemainVisibleAcrossRetryFailureAndRestore() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            DeckView deck = new DeckView(context, noOpListener(), Palette.deck(),
                    MAX_TEXT_SCALE, UiLanguage.RUSSIAN);
            deck.hideBootPanel();
            deck.addEntry(new ConsoleEntry(ConsoleEntry.Channel.USER, "Поищи новости"));
            deck.appendStreaming("Первый фрагмент");
            deck.retainIncompleteStreaming("Первый фрагмент");
            deck.appendStreaming("Второй фрагмент");
            deck.retainIncompleteStreaming("Второй фрагмент");
            deck.discardStreaming();
            deck.addEntry(new ConsoleEntry(ConsoleEntry.Channel.ERROR, "Достигнут лимит вывода"));
            assertNotNull(findText(deck, "Первый фрагмент"));
            assertNotNull(findText(deck, "Второй фрагмент"));
            assertNotNull(findText(deck, "Повторить запрос"));
            List<ConsoleEntry> saved = deck.entries();
            assertEquals(4, saved.size());
            assertEquals(ConsoleEntry.Channel.INCOMPLETE, saved.get(1).channel);
            assertEquals(ConsoleEntry.Channel.INCOMPLETE, saved.get(2).channel);
            deck.setEntries(saved);
            measureAt360Dp(context, deck);
            assertNotNull(findText(deck, "Первый фрагмент"));
            assertNotNull(findText(deck, "Второй фрагмент"));
            assertNotNull(findText(deck, "Незавершённый ответ · достигнут лимит вывода"));
        });
    }

    @Test
    public void newSessionAndHistoryManagementHaveSeparateTargetsAtLargestTextScale() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            for (UiLanguage language : UiLanguage.values()) {
                SessionsRootView root = new SessionsRootView(context,
                        new DeckStyle(context, Palette.deck(), MAX_TEXT_SCALE), language);
                SessionsRootView.State state = new SessionsRootView.State();
                int[] clicks = {0, 0};
                state.onNewSession = () -> clicks[0]++;
                state.onClear = () -> clicks[1]++;
                root.render(state);
                measureAt360Dp(context, root);
                View create = findDescription(root, language.pick("Новая сессия", "New session"));
                String label = language.pick("Очистить все", "Clear all");
                View manage = findText(root, label);
                assertNotNull(create);
                assertNotNull(manage);
                int target = Math.round(48f * context.getResources().getDisplayMetrics().density);
                for (View action : List.of(create, manage)) {
                    Rect bounds = boundsIn(root, action);
                    assertTrue(bounds.left >= 0 && bounds.right <= root.getWidth());
                    assertTrue(action.getWidth() >= target && action.getHeight() >= target);
                    assertTrue(action.hasOnClickListeners());
                }
                assertTrue(create.performClick());
                assertEquals(1, clicks[0]);
                assertEquals(0, clicks[1]);
                assertTrue(manage.performClick());
                assertEquals(1, clicks[1]);
                state.onClear = null;
                root.render(state);
                assertEquals(null, findText(root, label));
            }
        });
    }

    @Test
    public void answerMetricsAndIconsShareOneRowAtLargestTextScale() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        AtomicReference<DeckView> deckRef = new AtomicReference<>();
        AtomicReference<TextView> rateRef = new AtomicReference<>();
        AtomicReference<View> copyRef = new AtomicReference<>();
        AtomicReference<View> shareRef = new AtomicReference<>();

        instrumentation.runOnMainSync(() -> {
            DeckView deck = new DeckView(
                    context, noOpListener(), Palette.deck(), MAX_TEXT_SCALE, UiLanguage.RUSSIAN
            );
            deck.hideBootPanel();
            deck.setEntries(List.of(new ConsoleEntry(
                    ConsoleEntry.Channel.AGENT,
                    "Погода в Москве на завтра.",
                    System.currentTimeMillis(),
                    "",
                    "",
                    7.3d,
                    78L
            )));
            measureAt360Dp(context, deck);

            String rate = GenerationSpeed.exact(7.3d, 78L)
                    .label(UiLanguage.RUSSIAN.locale, UiLanguage.RUSSIAN);
            deckRef.set(deck);
            rateRef.set(findText(deck, rate));
            copyRef.set(findDescription(deck, "Копировать ответ"));
            shareRef.set(findDescription(deck, "Поделиться ответом"));
        });

        DeckView deck = deckRef.get();
        TextView rate = rateRef.get();
        View copy = copyRef.get();
        View share = shareRef.get();
        assertNotNull(rate);
        assertNotNull(copy);
        assertNotNull(share);

        Rect rateBounds = boundsIn(deck, rate);
        Rect copyBounds = boundsIn(deck, copy);
        Rect shareBounds = boundsIn(deck, share);
        assertTrue(copy instanceof ImageButton);
        assertTrue(share instanceof ImageButton);
        assertTrue(Math.abs(rateBounds.centerY() - copyBounds.centerY()) <= 1);
        assertEquals(copyBounds.centerY(), shareBounds.centerY());
        assertTrue(rateBounds.right <= copyBounds.left);
        assertTrue(copyBounds.right <= shareBounds.left);
        assertTrue(shareBounds.right <= deck.getWidth());
        assertEquals(0, rate.getLayout().getEllipsisCount(0));
        int target = Math.round(48f * context.getResources().getDisplayMetrics().density);
        assertTrue(copy.getWidth() >= target && copy.getHeight() >= target);
        assertTrue(share.getWidth() >= target && share.getHeight() >= target);
    }

    @Test
    public void toolTargetsFitAndDetailsKeepTheOriginalArguments() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            float density = context.getResources().getDisplayMetrics().density;
            for (UiLanguage language : UiLanguage.values()) {
                for (Palette palette : List.of(Palette.deck(), Palette.nord())) {
                    for (boolean web : new boolean[]{false, true}) {
                        TraceFeedView trace = new TraceFeedView(context,
                                new DeckStyle(context, palette, MAX_TEXT_SCALE), language);
                        String tool = web ? "web_research" : "weather";
                        String raw = web ? "{\"request\":\"https://example.com/\",\"maxSources\":1}"
                                : "{\"location\": \"Москва\"}";
                        String title = web ? language.pick("Чтение страницы", "Reading page")
                                : language.pick("Прогноз погоды", "Weather forecast");
                        String target = web ? "example.com" : "Москва";
                        trace.add(tool, raw, "");
                        assertNotNull(findText(trace, language.pick("В работе", "Running")));
                        trace.completeLast("готово");
                        int width = Math.round(316f * density);
                        trace.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                        trace.layout(0, 0, width, trace.getMeasuredHeight());

                        TextView verb = findText(trace, title);
                        TextView argument = findText(trace, target);
                        TextView detail = findText(trace, language.pick("Готово", "Done"));
                        TextView rawDetails = findText(trace, tool + "\n" + raw);
                        assertNotNull(rawDetails);
                        assertEquals(View.GONE, rawDetails.getVisibility());
                        for (TextView label : List.of(verb, argument, detail)) {
                            assertNotNull(label.getLayout());
                            for (int line = 0; line < label.getLineCount(); line++) {
                                assertEquals(0, label.getLayout().getEllipsisCount(line));
                            }
                        }
                        Rect subject = boundsIn(trace, argument);
                        Rect status = boundsIn(trace, detail);
                        assertTrue(boundsIn(trace, verb).bottom <= subject.top);
                        assertTrue(subject.right <= status.left);
                        assertTrue(status.right <= trace.getWidth());
                        View toggle = (View) detail.getParent();
                        assertTrue(toggle.getHeight() >= Math.round(48 * density));
                        assertTrue(toggle.getContentDescription().toString().contains(target));
                        assertTrue(toggle.performClick());
                        assertEquals(View.VISIBLE, rawDetails.getVisibility());
                        assertTrue(rawDetails.isTextSelectable());
                        assertTrue(toggle.performClick());
                        assertEquals(View.GONE, rawDetails.getVisibility());
                    }
                }
            }
        });
    }

    @Test
    public void codeAnswersRenderAsBlocksWithTouchSizedActions() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        AtomicReference<DeckView> deckRef = new AtomicReference<>();
        AtomicReference<TextView> codeRef = new AtomicReference<>();
        AtomicReference<TextView> proseRef = new AtomicReference<>();
        AtomicReference<View> shareRef = new AtomicReference<>();

        instrumentation.runOnMainSync(() -> {
            DeckView deck = new DeckView(
                    context, noOpListener(), Palette.deck(), MAX_TEXT_SCALE, UiLanguage.RUSSIAN
            );
            deck.hideBootPanel();
            deck.setEntries(List.of(new ConsoleEntry(
                    ConsoleEntry.Channel.AGENT,
                    "Исправил **деление**:\n\n```python\ndef divide(a, b):\n    return a / b\n```",
                    System.currentTimeMillis()
            )));
            measureAt360Dp(context, deck);
            deckRef.set(deck);
            codeRef.set(findText(deck, "def divide(a, b):\n    return a / b"));
            proseRef.set(findText(deck, "Исправил деление:"));
            shareRef.set(findDescription(deck, "Поделиться ответом"));
        });

        assertNotNull("fenced code was not rendered as its own block", codeRef.get());
        assertNotNull("bold markers were left in the prose", proseRef.get());
        assertNotNull(shareRef.get());
        float density = context.getResources().getDisplayMetrics().density;
        assertTrue(shareRef.get().getHeight() >= Math.round(48f * density) - 1);
    }

    private static void measureAt360Dp(Context context, View view) {
        float density = context.getResources().getDisplayMetrics().density;
        int width = Math.round(360f * density);
        int height = Math.round(800f * density);
        view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        );
        view.layout(0, 0, width, height);
    }

    private static Rect boundsIn(ViewGroup root, View descendant) {
        Rect bounds = new Rect(0, 0, descendant.getWidth(), descendant.getHeight());
        root.offsetDescendantRectToMyCoords(descendant, bounds);
        return bounds;
    }

    private static TextView findText(View view, String expected) {
        if (view instanceof TextView text && expected.contentEquals(text.getText())) return text;
        if (!(view instanceof ViewGroup group)) return null;
        for (int index = 0; index < group.getChildCount(); index++) {
            TextView found = findText(group.getChildAt(index), expected);
            if (found != null) return found;
        }
        return null;
    }

    private static View findDescription(View view, String expected) {
        if (expected.contentEquals(view.getContentDescription() == null
                ? "" : view.getContentDescription())) return view;
        if (!(view instanceof ViewGroup group)) return null;
        for (int index = 0; index < group.getChildCount(); index++) {
            View found = findDescription(group.getChildAt(index), expected);
            if (found != null) return found;
        }
        return null;
    }

    private static DeckView.Listener noOpListener() {
        return (DeckView.Listener) Proxy.newProxyInstance(
                DeckView.Listener.class.getClassLoader(),
                new Class<?>[]{DeckView.Listener.class},
                (proxy, method, arguments) -> null
        );
    }
}
