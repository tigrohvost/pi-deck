package dev.pideck.app.ui;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;

import dev.pideck.app.core.UiLanguage;

@RunWith(AndroidJUnit4.class)
public final class WebSourcesDeviceTest {
    @Test public void narrowCardsExposeIncompleteCoverageAndOnlyRealCitations() throws Exception {
        JSONArray pages = new JSONArray();
        for (int i = 1; i <= 3; i++) {
            pages.put(new JSONObject().put("url", "https://source.example/" + i)
                    .put("read", i == 2).put("title", "Document " + i)
                    .put("excerpt", "A long passage from the page. ".repeat(12)));
        }
        WebSources receipt = WebSources.parse(new JSONObject()
                .put("resultCount", 3).put("expectedCount", 2).put("attemptedCount", 2)
                .put("readCount", 1).put("partial", true).put("sources", pages));
        assertNotNull(receipt);
        ConsoleEntry call = ConsoleEntry.startTrace("op", "web", "web_research", "test")
                .withResult("1/2", "", ConsoleEntry.Outcome.PARTIAL, receipt);
        ConsoleEntry answer = new ConsoleEntry(ConsoleEntry.Channel.AGENT,
                "https://source.example/1 [link](https://source.example/2) https://unrelated.example/");
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.runOnMainSync(() -> {
            for (UiLanguage language : UiLanguage.values()) {
                for (Palette palette : List.of(Palette.nord(), Palette.deck())) {
                    DeckStyle style = new DeckStyle(context, palette, 1.3f);
                    LinearLayout footer = new LinearLayout(context);
                    footer.setOrientation(LinearLayout.VERTICAL);
                    WebSourcesView.attach(footer, style, language, List.of(call), answer);
                    assertEquals(1, footer.getChildCount());
                    ViewGroup card = (ViewGroup) footer.getChildAt(0);
                    View header = card.getChildAt(0);
                    assertTrue(header.getContentDescription().toString().contains(
                            language.pick("Неполная проверка", "Partial coverage")));
                    assertTrue(header.getContentDescription().toString().contains(
                            language.pick("в ответе 2", "cited 2")));
                    assertTrue(header.performClick());
                    footer.measure(View.MeasureSpec.makeMeasureSpec(style.dp(288), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    footer.layout(0, 0, footer.getMeasuredWidth(), footer.getMeasuredHeight());
                    assertTrue(header.getHeight() >= style.dp(48));
                    ViewGroup rows = (ViewGroup) card.getChildAt(1);
                    assertEquals(View.VISIBLE, rows.getVisibility());
                    assertEquals(3, rows.getChildCount());
                    for (int i = 0; i < rows.getChildCount(); i++) {
                        ViewGroup row = (ViewGroup) rows.getChildAt(i);
                        assertTrue(row.getHeight() >= style.dp(48));
                        assertTrue(row.getRight() <= rows.getWidth());
                        TextView state = (TextView) row.getChildAt(row.getChildCount() - 1);
                        assertEquals(i < 2, state.getText().toString().contains(
                                language.pick("ссылка в ответе", "cited")));
                        assertEquals(i == 1, state.getText().toString().startsWith(
                                language.pick("Прочитано", "Read")));
                        assertEquals(i == 1 ? 4 : 3, row.getChildCount());
                    }
                    assertTrue(header.performClick());
                    assertEquals(View.GONE, rows.getVisibility());
                    assertTrue(header.performClick());
                    assertEquals(3, rows.getChildCount());
                }
            }
        });
    }
}
