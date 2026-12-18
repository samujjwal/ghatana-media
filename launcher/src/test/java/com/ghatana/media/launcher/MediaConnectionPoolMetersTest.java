package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaConnectionPoolMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MediaConnectionPoolMetersTest {
    private static final class Provider implements MediaConnectionPoolMetrics {
        Observer observer;
        @Override public Pool pool() { return Pool.POSTGRESQL_RUNTIME; }
        @Override public Binding bind(Observer value) {
            observer = value;
            return () -> observer = null;
        }
    }

    @Test void exportsActualObservationsAndUnbindsOnClose() {
        var registry = new SimpleMeterRegistry();
        try {
            var provider = new Provider();
            var meters = new MediaConnectionPoolMeters(registry, List.of(provider));
            provider.observer.checkoutNanos(2_000_000);
            provider.observer.usageMillis(3);
            provider.observer.timeout();
            assertThat(registry.get("media.postgresql.pool.checkout.duration").timer()
                    .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(2);
            assertThat(registry.get("media.postgresql.pool.usage.duration").timer()
                    .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(3);
            assertThat(registry.get("media.postgresql.pool.checkout.timeouts").counter().count()).isEqualTo(1);
            meters.close();
            meters.close();
            assertThat(provider.observer).isNull();
        } finally { registry.close(); }
    }

    @Test void absentOrUnavailablePoolDoesNotPublishSyntheticMetrics() {
        var unavailable = new MediaConnectionPoolMetrics() {
            @Override public Pool pool() { return Pool.POSTGRESQL_RUNTIME; }
            @Override public Binding bind(Observer observer) { return Binding.NONE; }
        };
        var registry = new SimpleMeterRegistry();
        try {
            new MediaConnectionPoolMeters(registry, List.of()).close();
            assertThat(registry.getMeters()).isEmpty();
            new MediaConnectionPoolMeters(registry, List.of(unavailable)).close();
            assertThat(registry.getMeters()).isEmpty();
        } finally { registry.close(); }
    }
}
