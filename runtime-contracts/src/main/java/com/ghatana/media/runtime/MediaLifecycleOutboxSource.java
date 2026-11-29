package com.ghatana.media.runtime;

import java.time.Instant;

/** Durable lifecycle outbox drain discovered by the Media runtime. */
public interface MediaLifecycleOutboxSource extends AutoCloseable {
    record MetricsSnapshot(long overdueClaims, long unknownOutcomes, boolean unknownOutcomesSupported) {
        public MetricsSnapshot {
            if (overdueClaims < 0 || unknownOutcomes < 0) {
                throw new IllegalArgumentException("Outbox metric counts must be nonnegative");
            }
        }
    }

    /** Publishes at most {@code limit} rows and returns confirmed acknowledgements. */
    int publishConfirmed(MediaLifecycleEventPublisher publisher, int limit);

    /**
     * Reconciles previously quarantined ambiguous outcomes using exact readback only.
     * Implementations must never publish or re-arm a row from this path.
     */
    default int reconcileUnknown(MediaLifecycleEventPublisher publisher, int limit) {
        return 0;
    }

    /**
     * Counts unpublished, non-dead-lettered rows whose durable claim lease has expired.
     * Implementations without a read-only aggregate query keep this unsupported so callers
     * can report unknown instead of interpreting a missing measurement as zero.
     */
    default long countOverdueClaims(Instant now) {
        throw new UnsupportedOperationException("Durable outbox lease counts are not supported");
    }

    /** Counts durable append outcomes that remain unknown, independent of lease expiry. */
    default long countUnknownOutcomes() {
        throw new UnsupportedOperationException("Durable outbox unknown-outcome counts are not supported");
    }

    /** Reads compatible outbox gauges together when the implementation can share one store query. */
    default MetricsSnapshot metricsSnapshot(Instant now) {
        long overdue = countOverdueClaims(now);
        try {
            return new MetricsSnapshot(overdue, countUnknownOutcomes(), true);
        } catch (UnsupportedOperationException unsupportedUnknownCount) {
            return new MetricsSnapshot(overdue, 0, false);
        }
    }

    @Override default void close() { }
}
