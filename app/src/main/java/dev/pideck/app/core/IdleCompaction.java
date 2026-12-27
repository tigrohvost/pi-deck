package dev.pideck.app.core;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Main-thread only. Snapshots are observations. Only real UI activity resets the timer. */
public final class IdleCompaction {
    public static final long DELAY_MS = 30_000L;
    private final BiConsumer<Runnable, Long> post;
    private final Consumer<Runnable> remove;
    private final BooleanSupplier eligible;
    private final Runnable compact;
    private final Runnable callback = this::fire;
    private boolean pending;

    public IdleCompaction(BiConsumer<Runnable, Long> post, Consumer<Runnable> remove,
                          BooleanSupplier eligible, Runnable compact) {
        this.post = post;
        this.remove = remove;
        this.eligible = eligible;
        this.compact = compact;
    }

    public void refresh() {
        if (!eligible.getAsBoolean()) {
            cancel();
        } else if (!pending) {
            pending = true;
            post.accept(callback, DELAY_MS);
        }
    }

    public void interacted() {
        if (pending) {
            cancel();
            refresh();
        }
    }

    public void cancel() {
        if (pending) remove.accept(callback);
        pending = false;
    }

    private void fire() {
        if (!pending) return;
        pending = false;
        if (eligible.getAsBoolean()) compact.run();
    }
}
