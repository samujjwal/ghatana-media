package com.ghatana.audio.video.infrastructure.messaging;

import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;

import java.util.Map;

/** Provider-owned durable projection resources installed by the native lifecycle subscriber. */
public interface MediaLifecycleProjectionStoreFactory {
    String factoryId();

    Store create(Map<String, String> environment);

    interface Store extends MediaLifecycleEventConsumer.ProjectionStore, AutoCloseable {
        MediaLifecycleIdentifierRedactor identifierRedactor();

        boolean ready();

        @Override
        void close();
    }
}
