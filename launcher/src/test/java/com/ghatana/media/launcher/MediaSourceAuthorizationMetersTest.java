package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSourceAuthorizationMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MediaSourceAuthorizationMetersTest {
    private static final class Provider implements MediaSourceAuthorizationMetrics {
        Observer observer;
        @Override public Binding bind(Observer value) {
            observer = value;
            return () -> observer = null;
        }
    }

    @Test void exportsOnlyObservedStagesAndDetaches() {
        var registry = new SimpleMeterRegistry();
        try {
            var absent = new MediaSourceAuthorizationMeters(registry, null);
            assertThat(registry.getMeters()).isEmpty();
            absent.close();
            var provider = new Provider();
            var meters = new MediaSourceAuthorizationMeters(registry, provider);
            provider.observer.elapsed(MediaSourceAuthorizationMetrics.Stage.SOURCE_POLICY, 2_000_000);
            provider.observer.elapsed(MediaSourceAuthorizationMetrics.Stage.SOURCE_POLICY, -1);
            var policy = registry.get("media.source.authorization.duration").tag("stage", "source_policy").timer();
            assertThat(policy.count()).isEqualTo(1);
            assertThat(policy.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(2);
            assertThat(registry.get("media.source.authorization.duration").tag("stage", "issue").timer().count()).isZero();
            meters.close();
            assertThat(provider.observer).isNull();
        } finally { registry.close(); }
    }
}
