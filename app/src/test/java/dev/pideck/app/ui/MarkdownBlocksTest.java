package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class MarkdownBlocksTest {
    @Test
    public void fencedCodeIsSeparatedFromProseWithItsLanguage() {
        List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse(
                "Исправил функцию:\n\n```python\ndef divide(a, b):\n    return a / b\n```\nГотово."
        );
        assertEquals(3, blocks.size());
        assertEquals(MarkdownBlocks.Kind.TEXT, blocks.get(0).kind);
        assertEquals("Исправил функцию:", blocks.get(0).text);
        assertEquals(MarkdownBlocks.Kind.CODE, blocks.get(1).kind);
        assertEquals("python", blocks.get(1).language);
        assertEquals("def divide(a, b):\n    return a / b", blocks.get(1).text);
        assertEquals("Готово.", blocks.get(2).text);
    }

    @Test
    public void anUnterminatedFenceStillRendersAsCode() {
        List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse("```\nls -la\n");
        assertEquals(1, blocks.size());
        assertEquals(MarkdownBlocks.Kind.CODE, blocks.get(0).kind);
        assertEquals("ls -la", blocks.get(0).text);
    }

    @Test
    public void aShorterOrDifferentFenceDoesNotCloseTheBlock() {
        List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse("````md\n```\ninner\n```\n````");
        assertEquals(1, blocks.size());
        assertEquals("```\ninner\n```", blocks.get(0).text);
    }

    @Test
    public void inlineMarkupIsRemovedAndRecordedAsSpans() {
        MarkdownBlocks.Inline inline = MarkdownBlocks.inline(
                "## Итог\n- файл `calc.py` **исправлен**\n* тест прошёл"
        );
        assertEquals("Итог\n• файл calc.py исправлен\n• тест прошёл", inline.text);
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.HEADING
                        && inline.text.substring(span.start, span.end).equals("Итог")));
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.CODE
                        && inline.text.substring(span.start, span.end).equals("calc.py")));
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.BOLD
                        && inline.text.substring(span.start, span.end).equals("исправлен")));
    }

    @Test
    public void plainTextAndLoneMarkersAreLeftAlone() {
        MarkdownBlocks.Inline inline = MarkdownBlocks.inline("2 * 3 = 6, a `b and **c");
        assertEquals("2 * 3 = 6, a `b and **c", inline.text);
        assertTrue(inline.spans.isEmpty());
        assertTrue(MarkdownBlocks.parse("").isEmpty());
        assertTrue(MarkdownBlocks.parse("\n\n").isEmpty());
    }

    @Test
    public void italicStrikeAndQuotesAreParsedWithoutDisturbingMath() {
        MarkdownBlocks.Inline inline = MarkdownBlocks.inline(
                "> цитата с *акцентом* и ~~устаревшим~~\nформула 2 * 3 * 4 и foo_bar*baz"
        );
        assertEquals(
                "цитата с акцентом и устаревшим\nформула 2 * 3 * 4 и foo_bar*baz",
                inline.text
        );
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.QUOTE
                        && inline.text.substring(span.start, span.end)
                        .equals("цитата с акцентом и устаревшим")));
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.ITALIC
                        && inline.text.substring(span.start, span.end).equals("акцентом")));
        assertTrue(inline.spans.stream().anyMatch(span ->
                span.kind == MarkdownBlocks.SpanKind.STRIKE
                        && inline.text.substring(span.start, span.end).equals("устаревшим")));
    }

    @Test public void rendersLfmMathOnlyForDisplayAndPreservesSpanOffsets() {
        String raw = "## BANANA\n- \\(\\frac{3!}{2!} = 3\\), \\(\\binom{4}{3} = 4\\).\n"
                + "**\\(3 \\times 4 = 12\\)** и `x = 12`";
        List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse(raw);
        assertEquals(raw, blocks.get(0).text);
        MarkdownBlocks.Inline result = MarkdownBlocks.inline(blocks.get(0).text);
        assertEquals("BANANA\n• 3! / 2! = 3, C(4, 3) = 4.\n3 × 4 = 12 и x = 12", result.text);
        assertTrue(result.spans.stream().anyMatch(span -> span.kind == MarkdownBlocks.SpanKind.BOLD
                && result.text.substring(span.start, span.end).equals("3 × 4 = 12")));
        assertTrue(result.spans.stream().anyMatch(span -> span.kind == MarkdownBlocks.SpanKind.CODE
                && result.text.substring(span.start, span.end).equals("x = 12")));
        assertEquals("1 / 2 × 3 / 4", MarkdownBlocks.inline("\\(\\frac{1}{2}\\times\\frac{3}{4}\\)").text);
        assertEquals("(a + b) / (c - d)", MarkdownBlocks.inline("\\(\\frac{a + b}{c - d}\\)").text);
    }

    @Test public void leavesMathInCodeAndOutsideExplicitDelimitersAlone() {
        String formula = "\\(3\\times4\\)";
        String plain = "\\frac{3!}{2!} and $3\\times4$";
        String source = plain + " `" + formula + "` " + formula + "\n~~~tex\n" + formula + "\n~~~";
        List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse(source);
        assertEquals(plain + " " + formula + " 3 × 4", MarkdownBlocks.inline(blocks.get(0).text).text);
        assertEquals(MarkdownBlocks.Kind.CODE, blocks.get(1).kind);
        assertEquals(formula, blocks.get(1).text);
    }

    @Test public void unsupportedAndTruncatedMathSurvivesVerbatim() {
        for (String text : List.of("\\(\\sqrt{2} \\times 4\\)", "\\(\\timesfoo\\)", "\\(x^{2}\\)",
                "\\(\\frac{a}{}\\)", "\\(\\frac{\\binom{4}{2}}{2}\\)", "\\(3 \\times 4",
                "\\\\(3\\times4\\\\)", "\\(" + "a".repeat(600) + "\\)", "\\(2\\frac{1}{3}\\)")) {
            assertEquals(text, MarkdownBlocks.inline(text).text);
        }
    }
}
