package dev.pideck.app.core;

import static org.junit.Assert.*;
import org.junit.Test;

public final class IdleCompactionTest {
    private boolean allowed = true;
    private int runs;
    private int schedules;
    private Runnable pending;
    private final IdleCompaction timer = new IdleCompaction(
            (r, ms) -> {
                assertNull(pending);
                assertEquals(30_000L, ms.longValue());
                pending = r;
                schedules++;
            },
            r -> { assertSame(r, pending); pending = null; },
            () -> allowed, () -> runs++);

    private void fire() {
        Runnable work = pending;
        pending = null;
        work.run();
    }

    @Test public void telemetryNeverStarvesOrDuplicatesWork() {
        for (int n = 0; n < 100; n++) timer.refresh();
        assertEquals(1, schedules);
        assertEquals(0, runs);
        fire();
        assertEquals(1, runs);
        assertNull(pending);
    }

    @Test public void inputRestartsTheEntireIdleInterval() {
        timer.refresh();
        timer.interacted();
        assertEquals(2, schedules);
        assertEquals(0, runs);
        fire();
        assertEquals(1, runs);
    }

    @Test public void staleEligibilityCannotTakeOverForegroundWork() {
        timer.refresh();
        allowed = false;
        fire();
        assertEquals(0, runs);
        timer.refresh();
        assertNull(pending);
        allowed = true;
        timer.refresh();
        fire();
        assertEquals(1, runs);
    }

    @Test public void disablingAndStoppingCancelPendingWork() {
        timer.refresh();
        allowed = false;
        timer.refresh();
        assertNull(pending);
        allowed = true;
        timer.refresh();
        timer.cancel();
        timer.cancel();
        timer.interacted();
        assertNull(pending);
        assertEquals(0, runs);
    }
}
