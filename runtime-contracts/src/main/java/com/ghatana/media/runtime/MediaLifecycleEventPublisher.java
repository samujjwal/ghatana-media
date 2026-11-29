package com.ghatana.media.runtime;

import java.util.Optional;

/**
 * Event Plane publication boundary for neutral Media lifecycle facts.
 *
 * @doc.type interface
 * @doc.purpose Define the Media Lifecycle Event Publisher contract
 * @doc.layer product
 * @doc.pattern Observer
 */
public interface MediaLifecycleEventPublisher extends AutoCloseable {
    String publisherId();
    boolean ready();
    boolean productionEligible();
    void publish(MediaLifecycleEvent event);
    default MediaLifecyclePublicationReceipt publishWithReceipt(MediaLifecycleEvent event) {
        publish(event);
        throw new MediaLifecyclePublicationOutcomeUnknownException(
                "Lifecycle publisher did not return an exact durable append receipt");
    }
    default MediaLifecyclePublicationReceipt publishWithReceipt(
            MediaLifecycleEvent event, boolean exactReadbackRequired) {
        if (exactReadbackRequired) {
            throw new MediaLifecyclePublicationOutcomeUnknownException(
                    "Lifecycle publisher cannot reconcile the prior append before replay");
        }
        return publishWithReceipt(event);
    }

    /**
     * Performs exact readback without publishing. Empty means the exact key is absent;
     * transport, malformed, and mismatched responses must remain indeterminate.
     */
    default Optional<MediaLifecyclePublicationReceipt> lookupExactReceipt(MediaLifecycleEvent event) {
        throw new MediaLifecyclePublicationOutcomeUnknownException(
                "Lifecycle publisher does not support read-only exact receipt lookup");
    }

    @Override default void close() { }
}
