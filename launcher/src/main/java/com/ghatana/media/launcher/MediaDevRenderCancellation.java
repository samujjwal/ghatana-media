package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process-local cancellation for synchronous DEV render requests. Cancellation is accepted only before
 * artifact registration starts; after that point the caller must observe/reconcile the durable request.
 */
final class MediaDevRenderCancellation implements BoundedProcessRunner.CancellationToken {
    private static final int RUNNING = 0;
    private static final int CANCELLED = 1;
    private static final int COMMITTING = 2;

    enum CancelResult { REQUESTED, COMMITTING }

    private final AtomicInteger state = new AtomicInteger(RUNNING);

    CancelResult cancel() {
        while (true) {
            int current = state.get();
            if (current == CANCELLED) return CancelResult.REQUESTED;
            if (current == COMMITTING) return CancelResult.COMMITTING;
            if (state.compareAndSet(RUNNING, CANCELLED)) return CancelResult.REQUESTED;
        }
    }

    boolean beginCommit() {
        while (true) {
            int current = state.get();
            if (current == CANCELLED) return false;
            if (current == COMMITTING) return true;
            if (state.compareAndSet(RUNNING, COMMITTING)) return true;
        }
    }

    @Override
    public boolean isCancelled() {
        return state.get() == CANCELLED;
    }
}
