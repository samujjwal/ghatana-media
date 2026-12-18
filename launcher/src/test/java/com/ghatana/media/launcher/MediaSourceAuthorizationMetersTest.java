package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Request;
import com.ghatana.media.runtime.MediaSourceAuthorizationMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MediaSourceAuthorizationMetersTest {
    private static class Policy implements Authority {
        @Override public String authorityId() { return "fixture"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return true; }
        @Override public Decision resolve(Request request, AuthenticatedPrincipal principal) {
            throw new AssertionError("metrics must not evaluate policy");
        }
        @Override public Decision revalidate(Request request, Evidence evidence, AuthenticatedPrincipal principal) {
            throw new AssertionError("metrics must not evaluate policy");
        }
    }

    private static final class Provider extends Policy implements MediaSourceAuthorizationMetrics {
        Observer observer;
        @Override public Binding bind(Observer value) {
            observer = value;
            return () -> observer = null;
        }
    }

    @Test void rightsGateKeepsOptionalTimingsWithoutExposingTheUnderlyingAuthority() {
        var registry = new SimpleMeterRegistry();
        try {
            var unobserved = MediaRightsConsentComposition.compose(new Policy(), Map.of(), true, Clock.systemUTC());
            try (var ignored = new MediaSourceAuthorizationMeters(registry, unobserved.authority())) {
                assertThat(registry.getMeters()).isEmpty();
            }
            var provider = new Provider();
            var gated = MediaRightsConsentComposition.compose(provider, Map.of(), true, Clock.systemUTC()).authority();
            assertThat(gated.ready()).isFalse();
            assertThat(MediaRightsConsentComposition.metricsFor(gated)).isNotInstanceOf(Authority.class);
            try (var ignored = new MediaSourceAuthorizationMeters(registry, gated)) {
                provider.observer.elapsed(MediaSourceAuthorizationMetrics.Stage.SOURCE_READ, 1_000_000);
                assertThat(registry.get("media.source.authorization.duration")
                        .tag("stage", "source_read").timer().count()).isEqualTo(1);
                assertThat(gated.ready()).isFalse();
            }
            assertThat(provider.observer).isNull();
        } finally { registry.close(); }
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
