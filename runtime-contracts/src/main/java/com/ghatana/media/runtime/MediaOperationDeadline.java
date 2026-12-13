package com.ghatana.media.runtime;

import java.time.Duration;

/** A monotonic, caller-owned deadline for one synchronous Media operation. */
@FunctionalInterface
public interface MediaOperationDeadline {
    /** Remaining nanoseconds, computed from a monotonic clock. Zero or less means expired. */
    long remainingNanos();

    default long requireRemainingNanos() {
        long remaining = remainingNanos();
        if (remaining <= 0) throw new DeadlineExceededException();
        return remaining;
    }

    default Duration requireRemainingDuration() {
        return Duration.ofNanos(requireRemainingNanos());
    }

    /** Raised before an effect when a participant cannot start or continue within the caller's budget. */
    final class DeadlineExceededException extends RuntimeException {
        public DeadlineExceededException() {
            super("Media operation deadline elapsed", null, false, false);
        }
    }
}
