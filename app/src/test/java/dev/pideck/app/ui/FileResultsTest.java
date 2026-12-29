package dev.pideck.app.ui;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class FileResultsTest {
    private static ConsoleEntry call(String id, String verb, String path) {
        return ConsoleEntry.startTrace("turn", id, verb, path);
    }
    private static final ConsoleEntry ANSWER = new ConsoleEntry(ConsoleEntry.Channel.AGENT, "Result");
    private static final ConsoleEntry WRITE = call("1", "write", "app/labels.json");
    private static final ConsoleEntry DONE = WRITE.withResult("done", "", ConsoleEntry.Outcome.DONE, null);

    @Test public void argumentsCannotBecomeFileTargets() {
        assertEquals("app/labels.json", FileResults.target("{\"path\":\"app/labels.json\",\"content\":\"secret\"}"));
        assertEquals("", FileResults.target("{\"path\":\"missing end"));
        assertEquals("", FileResults.target("{\"command\":\"rm x\"}"));
        assertEquals("", FileResults.target("{\"path\":\"a\\nb\"}"));
    }

    @Test public void attemptsAndFailuresAreNeverWrittenFiles() {
        for (ConsoleEntry entry : List.of(WRITE,
                WRITE.withResult("done", ""),
                WRITE.withResult("error", "I/O error", ConsoleEntry.Outcome.FAILED, null),
                WRITE.withResult("denied", "", ConsoleEntry.Outcome.CANCELLED, null),
                WRITE.withResult("unknown", "", ConsoleEntry.Outcome.UNVERIFIED, null))) {
            assertTrue(FileResults.changes(List.of(entry), ANSWER).isEmpty());
        }
        assertSame(DONE, FileResults.changes(List.of(DONE), ANSWER).get(WRITE.text));
    }

    @Test public void latestDeletionSupersedesPriorWriteAndDoesNotLeakToNextTurn() {
        ConsoleEntry deleted = call("2","delete", WRITE.text).withResult("done","",ConsoleEntry.Outcome.DONE,null);
        assertSame(deleted, FileResults.changes(List.of(DONE,deleted),ANSWER).get(WRITE.text));
        assertTrue(FileResults.changes(List.of(DONE, new ConsoleEntry(ConsoleEntry.Channel.USER,"Next")),
                ANSWER).isEmpty());
        assertTrue(FileResults.changes(List.of(DONE, ConsoleEntry.startTrace("new","n","read","X")),
                ANSWER).isEmpty());
    }

    @Test public void previewNeedsUniqueActiveMatchingFile() {
        String abs = "/home/data/app/labels.json";
        assertSame(WRITE, FileResults.match(List.of(WRITE), abs));
        assertNull(FileResults.match(List.of(DONE), abs));
        assertNull(FileResults.match(List.of(WRITE,call("2","edit",WRITE.text)), abs));
        assertNull(FileResults.match(List.of(WRITE),"/other/labels.json"));
    }

    @Test public void testsBeforeAnEditCannotVerifyTheNewFile() {
        ConsoleEntry test = call("2", "run_tests", "suite")
                .withResult("passed", "", ConsoleEntry.Outcome.DONE, null);
        var language = dev.pideck.app.core.UiLanguage.ENGLISH;
        assertTrue(FileResults.verification(List.of(test, DONE), ANSWER, language).startsWith("No confirmed"));
        assertEquals("Verification · passed", FileResults.verification(List.of(DONE, test), ANSWER, language));
    }

    @Test public void onlyKnownSuccessCanCollapse() {
        assertTrue(DONE.canCollapse());
        assertTrue(WRITE.withResult("Готово", "").canCollapse());
        assertFalse(WRITE.canCollapse());
        assertFalse(WRITE.withResult("done", "Problem").canCollapse());
        assertFalse(WRITE.withResult("Нет результата", "").canCollapse());
        assertFalse(WRITE.withResult("done", "", ConsoleEntry.Outcome.PARTIAL, null).canCollapse());
        assertFalse(WRITE.withResult("done", "", ConsoleEntry.Outcome.FAILED, null).canCollapse());
        assertFalse(WRITE.withResult("done", "", ConsoleEntry.Outcome.CANCELLED, null).canCollapse());
    }
}
