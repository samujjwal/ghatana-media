package com.ghatana.media.launcher;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaDevSpeechReadAdmissionTest {
    @Test void boundsConcurrentChecksAndReleasesAfterFailure() throws Exception {
        var admission = new MediaDevSpeechReadAdmission(2, Duration.ofSeconds(10));
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> admission.run(() -> {
                    int count = active.incrementAndGet();
                    peak.accumulateAndGet(count, Math::max);
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("check timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    } finally {
                        active.decrementAndGet();
                    }
                })));
            }
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(peak.get()).isEqualTo(2);
            } finally {
                release.countDown();
            }
            for (var result : results) result.get(5, TimeUnit.SECONDS);
        }
        assertThat(peak.get()).isEqualTo(2);
        assertThatThrownBy(() -> admission.run(() -> { throw new IllegalStateException("fixture"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(admission.call(() -> "released")).isEqualTo("released");
    }

    @Test void capacityTimeoutAndInterruptionFailClosed() throws Exception {
        var admission = new MediaDevSpeechReadAdmission(1, Duration.ofMillis(50));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> admission.run(() -> {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> admission.call(() -> "unreachable"))
                        .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                                failure -> assertThat(failure.code()).isEqualTo("SPEECH_STREAM_READ_CAPACITY"));
                Thread.currentThread().interrupt();
                try {
                    assertThatThrownBy(() -> admission.call(() -> "unreachable"))
                            .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    Thread.interrupted();
                }
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
        }
    }

    @Test void cancelledAndExpiredCallsDoNotWaitForOrUseAnAdmissionPermit() throws Exception {
        var admission = new MediaDevSpeechReadAdmission(1, Duration.ofSeconds(30));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var operations = new AtomicInteger();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> admission.run(() -> {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var cancelled = Context.current().withCancellation();
                var waiting = new CountDownLatch(1);
                var result = executor.submit(() -> cancelled.call(() -> {
                    waiting.countDown();
                    return admission.call(operations::incrementAndGet);
                }));
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                cancelled.cancel(null);
                assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(StatusRuntimeException.class)
                        .satisfies(failure -> assertThat(((StatusRuntimeException) failure.getCause())
                                .getStatus().getCode()).isEqualTo(Status.Code.CANCELLED));
                var expired = Context.current().withDeadlineAfter(100, TimeUnit.MILLISECONDS, timer);
                try {
                    assertThatThrownBy(() -> expired.call(() -> admission.call(operations::incrementAndGet)))
                            .isInstanceOfSatisfying(StatusRuntimeException.class,
                                    failure -> assertThat(failure.getStatus().getCode())
                                            .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
                } finally {
                    expired.cancel(null);
                }
                assertThat(operations).hasValue(0);
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
            assertThat(admission.call(operations::incrementAndGet)).isEqualTo(1);
        } finally {
            timer.shutdownNow();
        }
    }

    @Test void boundedLiveMembershipChecksNeverReuseAnAllowedDecision() throws Exception {
        var clock = new OidcTestSupport.TestClock();
        var key = OidcTestSupport.rsa("speech-membership-test");
        var config = OidcConfig.of(OidcTestSupport.ISSUER, OidcTestSupport.AUDIENCE, null);
        var verifier = new OidcAccessTokenVerifier(config,
                new OidcJwksCache(config, new OidcTestSupport.FakeIdp(
                        OidcTestSupport.jwks(key.toPublicJWK())), clock), clock);
        String token = OidcTestSupport.signRs256(key, OidcTestSupport.claims(clock.instant())
                .claim("realm_access", Map.of("roles", List.of("media:artifact:read", "media:artifact:create")))
                .build());
        var credential = MediaSecurityFilter.verifyGrpcOidcBearer(token, verifier);
        assertThat(credential).isNotNull();
        var gateway = mock(IdentityContinuationGateway.class);
        when(gateway.isEnabled()).thenReturn(true);
        var calls = new AtomicInteger();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var firstTwo = new CountDownLatch(2);
        var decision = new AtomicReference<>(AuthGatewayClient.MembershipDecision.ALLOWED);
        when(gateway.resolveMembership(any(), eq(token), eq("tenant-a"))).thenAnswer(call -> {
            AuthGatewayClient.WorkspaceMembershipResolveRequest request = call.getArgument(0);
            assertThat(request.workspaceId()).isEqualTo("workspace-a");
            assertThat(request.requestedScopes()).containsExactly(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
            int count = active.incrementAndGet();
            peak.accumulateAndGet(count, Math::max);
            int index = calls.incrementAndGet();
            try {
                if (index <= 2) {
                    firstTwo.countDown();
                    if (!firstTwo.await(5, TimeUnit.SECONDS)) throw new AssertionError("checks did not overlap");
                }
                var current = decision.get();
                if (current == AuthGatewayClient.MembershipDecision.UNKNOWN) return Optional.empty();
                return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(current,
                        current == AuthGatewayClient.MembershipDecision.ALLOWED ? "revision" : null,
                        current == AuthGatewayClient.MembershipDecision.ALLOWED ? request.requestedScopes() : List.of(),
                        current == AuthGatewayClient.MembershipDecision.ALLOWED ? clock.instant() : null,
                        current == AuthGatewayClient.MembershipDecision.ALLOWED ? clock.instant().plusSeconds(60) : null));
            } finally {
                active.decrementAndGet();
            }
        });
        var membership = new MediaSharedWorkspaceMembership(gateway, clock);
        var admission = new MediaDevSpeechReadAdmission(2, Duration.ofSeconds(10));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var expected : List.of(AuthGatewayClient.MembershipDecision.ALLOWED,
                    AuthGatewayClient.MembershipDecision.DENIED, AuthGatewayClient.MembershipDecision.UNKNOWN)) {
                decision.set(expected);
                var results = new ArrayList<java.util.concurrent.Future<MediaSharedWorkspaceMembership.DirectResolutionResult>>();
                for (int i = 0; i < 16; i++) {
                    results.add(executor.submit(() -> admission.call(() ->
                            membership.resolveCurrentSelectedWorkspaceResult(credential, "workspace-a",
                                    MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE, null))));
                }
                for (var result : results) {
                    var resolved = result.get(5, TimeUnit.SECONDS);
                    if (expected == AuthGatewayClient.MembershipDecision.ALLOWED) {
                        assertThat(resolved).isInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionAllowed.class);
                        var evidence = ((MediaSharedWorkspaceMembership.DirectResolutionAllowed) resolved).membership();
                        assertThat(evidence.consumeForOperation(credential.identity(), "workspace-a",
                                credential.identityEpoch(), MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE)).isTrue();
                        assertThat(evidence.consumeForOperation(credential.identity(), "workspace-a",
                                credential.identityEpoch(), MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE)).isFalse();
                    } else if (expected == AuthGatewayClient.MembershipDecision.DENIED) {
                        assertThat(resolved).isInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionDenied.class);
                    } else {
                        assertThat(resolved).isInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionUnavailable.class);
                    }
                }
            }
        }
        assertThat(peak).hasValue(2);
        assertThat(calls).hasValue(48);
    }
}
