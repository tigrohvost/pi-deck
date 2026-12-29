package dev.pideck.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public final class ConsoleEntryTest {
    @Test
    public void parallelToolsCompleteByOperationAndCallId() {
        ConsoleEntry first = ConsoleEntry.startTrace("turn", "one", "read", "file.txt");
        ConsoleEntry second = ConsoleEntry.startTrace("turn", "two", "read", "file.txt");
        ConsoleEntry previous = ConsoleEntry.startTrace("prior", "two", "read", "file.txt");
        List<ConsoleEntry> entries = List.of(previous, first, second);
        assertEquals(2, ConsoleEntry.pendingTrace(entries, "turn", "two", "read"));
        assertEquals(-1, ConsoleEntry.pendingTrace(entries, "turn", "two", "write"));
        assertEquals(-1, ConsoleEntry.pendingTrace(entries, "turn", "", "read"));
        ConsoleEntry done = second.withResult("done", "");
        assertFalse(done.runningTrace("turn"));
        assertEquals(second.time, done.time);
        assertEquals(-1, ConsoleEntry.pendingTrace(List.of(first, done), "turn", "two", "read"));
    }

    @Test
    public void callsWithoutIdsMatchTheOldestPendingToolWithTheSameVerb() {
        List<ConsoleEntry> entries = List.of(
                ConsoleEntry.startTrace("turn", "other", "read", "a"),
                ConsoleEntry.startTrace("turn", null, "grep", "b"),
                ConsoleEntry.startTrace("turn", "  ", "read", "c"),
                ConsoleEntry.startTrace("turn", "", "read", "d"));
        assertEquals(2, ConsoleEntry.pendingTrace(entries, "turn", null, "read"));
        assertEquals(-1, ConsoleEntry.pendingTrace(entries, "turn", "unknown", "read"));
    }

    @Test
    public void toolErrorsUseShortReadableMessagesAndPreserveUnicode() {
        assertEquals("No access", ConsoleEntry.toolFailure(
                "{\"error\":{\"message\":\" No\\naccess \"},\"content\":[{\"text\":\"other\"}]}", "failed"));
        assertEquals("Try again", ConsoleEntry.toolFailure(
                "{\"content\":[{}, {\"text\":\" Try\\tagain \"}]}", "failed"));
        assertEquals("Offline", ConsoleEntry.toolFailure("{\"details\":{\"error\":\"Offline\"}}", "failed"));
        assertEquals("failed", ConsoleEntry.toolFailure("{\"content\":", "failed"));
        assertEquals("failed", ConsoleEntry.toolFailure("{\"content\":[{\"text\":\"[raw]\"}]}", "failed"));
        assertEquals("🛠".repeat(240) + "…", ConsoleEntry.toolFailure("🛠".repeat(241), "failed"));
    }

    @Test
    public void completedAgentAnswerKeepsExactSpeed() {
        ConsoleEntry entry = new ConsoleEntry(
                ConsoleEntry.Channel.AGENT,
                "done",
                123L,
                "",
                "",
                18.75d,
                42L
        );

        assertTrue(entry.hasExactSpeed());
        assertEquals(18.75d, entry.tokensPerSecond, 0.0001d);
        assertEquals(42L, entry.outputTokens);
    }

    @Test
    public void nonAgentAndInvalidMetricsAreRejected() {
        ConsoleEntry system = new ConsoleEntry(
                ConsoleEntry.Channel.SYSTEM,
                "notice",
                123L,
                "",
                "",
                18.75d,
                42L
        );
        ConsoleEntry invalid = new ConsoleEntry(
                ConsoleEntry.Channel.AGENT,
                "done",
                123L,
                "",
                "",
                Double.NaN,
                42L
        );

        assertFalse(system.hasExactSpeed());
        assertFalse(invalid.hasExactSpeed());
    }
}
