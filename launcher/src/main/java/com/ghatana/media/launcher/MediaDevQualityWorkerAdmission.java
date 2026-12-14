package com.ghatana.media.launcher;

/** Keeps the single J-19 worker slot closed until every possibly live child is confirmed stopped. */
final class MediaDevQualityWorkerAdmission {
    private boolean held;
    private boolean workerMayOutliveInvocation;
    private boolean closed;

    synchronized boolean tryAcquire() {
        if (closed || held || workerMayOutliveInvocation) return false;
        held = true;
        return true;
    }

    synchronized void finish(boolean workerTerminationConfirmed) {
        if (!held) throw new IllegalStateException("the J-19 worker admission slot is not held");
        if (workerTerminationConfirmed) {
            held = false;
            workerMayOutliveInvocation = false;
        } else {
            workerMayOutliveInvocation = true;
        }
    }

    /** Called only after the supervisor has confirmed the previous process tree is dead. */
    synchronized void markReaped() {
        if (!workerMayOutliveInvocation) return;
        workerMayOutliveInvocation = false;
        held = false;
    }

    synchronized boolean workerMayOutliveInvocation() { return workerMayOutliveInvocation; }

    synchronized void close() { closed = true; }
}
