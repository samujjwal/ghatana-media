package com.ghatana.media.production.review;

import static com.ghatana.media.production.review.ReviewContracts.*;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A {@link ReviewStore} that a host can open cases in at runtime. Case registration is idempotent for the
 * exact same reference and fails closed ({@link ReviewCaseMismatchException}) when an identity is reused for
 * a different subject or scope. The store never mints review authority; the host supplies the reference.
 */
public interface ManagedReviewStore extends ReviewStore, AutoCloseable {
    /** Registers an exact host-issued case; repeating the identical reference is a no-op. */
    void registerCase(ReviewCaseRef reviewCase);

    /** Reads back the exact registered reference, or empty when no such case exists for the tenant. */
    Optional<ReviewCaseRef> findCase(String tenantId, String reviewCaseId);

    /**
     * Internal effect boundary for a host-authorized decision with owner-resolved production lineage.
     * Implementations must serialize the canonical project-head comparison with the case append
     * and its receipt. An exact committed replay returns the historical receipt for reauthorized disclosure.
     */
    default StoreAppendResult appendProjectBackedDecision(Actor actor, ReviewCaseRef reviewCase, long expectedRevision,
                                                          String requestId, String fingerprint, Supplier<String> appendRecordId,
                                                          String authorityVersion, DecisionRecord decision, Instant createdAt,
                                                          ProducingProjectRevision producing) {
        throw new ReviewUnavailableException();
    }

    /** Observes the fixed producing revision after the host reauthorizes disclosure of the exact case. */
    default Currentness observeProjectBackedHead(Actor actor, ReviewCaseRef reviewCase,
                                                   ProducingProjectRevision producing) {
        return Currentness.UNKNOWN;
    }

    @Override void close();
}
