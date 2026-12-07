package com.ghatana.media.provider.aws;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;

import java.util.Map;

/** Installs the existing durable workspace/subscription projection store for the native subscriber. */
public final class PostgresqlMediaLifecycleProjectionStoreFactory
        implements MediaLifecycleProjectionStoreFactory {
    @Override public String factoryId() { return "postgresql-media-lifecycle-projection"; }

    @Override
    public Store create(Map<String, String> environment) {
        if (environment == null || environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").isBlank()) {
            return new UnavailableStore();
        }
        try {
            return new PostgresqlMediaLifecycleProjectionStore();
        } catch (RuntimeException unavailable) {
            return new UnavailableStore();
        }
    }

    private static final class UnavailableStore implements Store {
        private MediaLifecycleEventConsumer.ProjectionDisposition unavailable() {
            throw new IllegalStateException("PostgreSQL lifecycle projection store is unavailable");
        }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion, String eventRef) {
            return unavailable();
        }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
                String eventRef, String payloadFingerprint) {
            return unavailable();
        }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope scope,
                String subscriptionId, String aggregateType, String aggregateRef, long aggregateVersion,
                String eventRef, String payloadFingerprint) {
            return unavailable();
        }

        @Override public com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor identifierRedactor() {
            throw new IllegalStateException("PostgreSQL lifecycle projection redactor is unavailable");
        }

        @Override public boolean ready() { return false; }

        @Override public void close() { }
    }
}
