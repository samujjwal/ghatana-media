package com.ghatana.media.launcher;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.InMemoryMediaRequestLedger;
import com.ghatana.media.runtime.MediaRequestLedgerContracts;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Duration;
import java.time.Instant;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.*;

class MediaDevSpeechSynthesisAdmissionTest {
    @Test void revokedStockPurposeDuringLedgerClaimNeverReachesTheProvider(@TempDir Path directory) throws Exception {
        var runtime = mock(MediaRuntime.class);
        when(runtime.devAdmission()).thenReturn(new MediaDevRenderAdmission(new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 2, 2));
        var provider = mock(LocalKokoroTtsProvider.class);
        var synthesizer = mock(LocalKokoroSynthesizer.class);
        var install = mock(LocalModelInstall.class);
        var manifest = mock(LocalModelManifest.class);
        when(provider.ready()).thenReturn(true);
        when(provider.synthesizer()).thenReturn(synthesizer);
        when(provider.install()).thenReturn(install);
        when(provider.voices()).thenReturn(java.util.Set.of("af_heart"));
        when(synthesizer.voices()).thenReturn(java.util.Set.of("af_heart"));
        when(install.usable()).thenReturn(true);
        when(install.stillCurrent()).thenReturn(true);
        when(install.manifest()).thenReturn(manifest);
        when(manifest.verifiedLanguages()).thenReturn(java.util.Set.of("en"));
        var allowed = new AtomicBoolean(true);
        var gate = mock(MediaDevSpeechRuntime.SpeechRightsGate.class);
        when(gate.authorizeStock(any(), eq(install), eq("af_heart"), eq("en"), eq("media.dev.speech.synthesize.v1")))
                .thenAnswer(call -> allowed.get()
                        ? new MediaDevSpeechRuntime.SpeechRightsGate.Decision(
                                MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED, "", "grant-1")
                        : new MediaDevSpeechRuntime.SpeechRightsGate.Decision(
                                MediaDevSpeechRuntime.SpeechRightsGate.Outcome.DENIED, "RIGHTS_REVOKED", ""));
        var store = spy(new InMemoryMediaRequestLedger());
        doAnswer(call -> {
            Object claim = call.callRealMethod();
            allowed.set(false);
            return claim;
        }).when(store).claim(any(), anyString(), anyString(), any(Duration.class));
        var ledger = new MediaDevRequestLedger(store, Duration.ofMinutes(1), Duration.ZERO, false);
        var speech = new MediaDevSpeechRuntime(runtime, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                null, provider, gate, gate, RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(directory), ledger);
        var context = mock(MediaDevProjectRenderRuntime.RegistrationContext.class);
        when(context.tenantId()).thenReturn("tenant");
        when(context.principalId()).thenReturn("owner");
        when(context.requestId()).thenReturn("request");
        var request = new MediaDevSpeechRuntime.SynthesizeRequest("request", "Test text", "af_heart", 1);

        assertThatThrownBy(() -> speech.synthesize(context, "tenant", "owner", request))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class, failure -> {
                    assertThat(failure.code()).isEqualTo("RIGHTS_REVOKED");
                    assertThat(failure.noEffect()).isTrue();
                });
        verify(synthesizer, never()).synthesize(anyString(), anyString(), anyDouble(), any(), any());
        var key = new MediaRequestLedgerContracts.Key("tenant", "owner", MediaDevSpeechRuntime.LANE_SYNTHESIZE, "request");
        assertThat(store.find(key).orElseThrow().state()).isEqualTo(MediaRequestLedgerContracts.State.RELEASED);
    }

    @Test void cancelledStreamRetainsUnknownFenceAndCannotRedispatch() throws Exception {
        var context = Context.current().withCancellation();
        var cancellation = context.call(MediaDevSpeechRuntime::streamCancellation);
        var store = new InMemoryMediaRequestLedger();
        var ledger = new MediaDevRequestLedger(store, Duration.ofMinutes(1), Duration.ZERO, false);
        var dispatches = new AtomicInteger();
        String lane = MediaDevSpeechRuntime.LANE_SYNTHESIZE;
        String fingerprint = MediaDevRequestLedger.fingerprint("speech", "text");
        assertThat(cancellation.isCancelled()).isFalse();
        assertThatThrownBy(() -> ledger.run("tenant", "owner", lane, "request", fingerprint, outputs -> "replay", () -> {
            dispatches.incrementAndGet();
            context.cancel(null);
            MediaDevSpeechRuntime.requireSynthesisActive(cancellation, "request");
            return "unexpected";
        }, result -> java.util.List.of(), IllegalStateException::new))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class, failure -> {
                    assertThat(failure.code()).isEqualTo("SPEECH_OUTCOME_UNKNOWN");
                    assertThat(failure.noEffect()).isFalse();
                });
        var restarted = new MediaDevRequestLedger(store, Duration.ofMinutes(1), Duration.ZERO, false);
        assertThatThrownBy(() -> restarted.run("tenant", "owner", lane, "request", fingerprint, outputs -> "replay", () -> {
            dispatches.incrementAndGet();
            return "unexpected";
        }, result -> java.util.List.of(), IllegalStateException::new))
                .isInstanceOfSatisfying(MediaDevRequestLedger.LedgerRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("REQUEST_OUTCOME_UNKNOWN"));
        assertThat(dispatches.get()).isEqualTo(1);
        assertThat(store.find(new com.ghatana.media.runtime.MediaRequestLedgerContracts.Key("tenant", "owner",
                lane, "request")).orElseThrow().state())
                .isEqualTo(com.ghatana.media.runtime.MediaRequestLedgerContracts.State.UNKNOWN);
    }

    @Test void queuedSynthesisRechecksRevokedWorkspaceAuthorityBeforeModelOrLedgerUse(@TempDir Path directory)
            throws Exception {
        var runtime = mock(MediaRuntime.class);
        var gate = MediaDevSpeechRuntime.SpeechRightsGate.unavailable();
        var ledger = MediaDevRequestLedger.inMemory();
        var speech = new MediaDevSpeechRuntime(runtime,
                mock(MediaDevProjectRenderRuntime.OutputRegistrar.class), null, null, gate, gate,
                RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(directory), ledger);
        // Hold the same admission used by the runtime without starting a model.
        var field = MediaDevSpeechRuntime.class.getDeclaredField("synthesisStreamPreparations");
        field.setAccessible(true);
        var admission = (MediaDevSpeechSynthesisAdmission) field.get(speech);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var initiallyAuthorized = new CountDownLatch(1);
        var allowed = new AtomicBoolean(true);
        var principal = new AuthenticatedPrincipal("tenant", "owner", Instant.EPOCH);
        var context = new MediaDevProjectRenderRuntime.RegistrationContext(principal, "workspace", "request", scope -> {
            if (!allowed.get()) throw new SecurityException("workspace authority revoked");
            initiallyAuthorized.countDown();
            return new MediaDevProjectRenderRuntime.RegistrationAuthority("tenant", "owner", "workspace", scope,
                    MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                    null, null, null, null);
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> admission.call(Duration.ofSeconds(10), () -> {
                held.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return null;
            }));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                var queued = executor.submit(() -> speech.prepareSynthesisStream(context, "tenant", "owner",
                        new MediaDevSpeechRuntime.SynthesizeRequest("request", "A stock voice.", null, 1), false));
                assertThat(initiallyAuthorized.await(5, TimeUnit.SECONDS)).isTrue();
                allowed.set(false);
                release.countDown();
                assertThatThrownBy(() -> queued.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(SecurityException.class);
                assertThat(ledger.find("tenant", "owner", MediaDevSpeechRuntime.LANE_SYNTHESIZE, "request")).isEmpty();
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
        }
    }

    @Test void sixtyFourFreshPreparationsWaitWithoutIncreasingActiveModelCapacity() throws Exception {
        var admission = new MediaDevSpeechSynthesisAdmission(64, 2);
        var start = new CountDownLatch(1);
        var firstTwo = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var completed = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 64; i++) {
                results.add(executor.submit(() -> {
                    if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timed out");
                    return admission.call(Duration.ofSeconds(10), () -> {
                        int count = active.incrementAndGet();
                        peak.accumulateAndGet(count, Math::max);
                        firstTwo.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
                            return completed.incrementAndGet();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        } finally {
                            active.decrementAndGet();
                        }
                    });
                }));
            }
            start.countDown();
            try {
                assertThat(firstTwo.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(peak.get()).isEqualTo(2);
            } finally {
                release.countDown();
            }
            for (var result : results) assertThat(result.get(10, TimeUnit.SECONDS)).isPositive();
        }
        assertThat(completed.get()).isEqualTo(64);
        assertThat(peak.get()).isEqualTo(2);
    }

    @Test void capacityTimeoutCancellationAndFailureReleaseAllSlots() throws Exception {
        var admission = new MediaDevSpeechSynthesisAdmission(2, 1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> admission.call(Duration.ofSeconds(10), () -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return 1;
            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> admission.call(Duration.ofMillis(50), calls::incrementAndGet))
                        .isInstanceOf(MediaDevRenderAdmission.CapacityExhaustedException.class);
                var cancelled = Context.current().withCancellation();
                var waiting = new CountDownLatch(1);
                var result = executor.submit(() -> cancelled.call(() -> {
                    waiting.countDown();
                    return admission.call(Duration.ofSeconds(10), calls::incrementAndGet);
                }));
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                cancelled.cancel(null);
                assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(StatusRuntimeException.class)
                        .satisfies(failure -> assertThat(((StatusRuntimeException) failure.getCause())
                                .getStatus().getCode()).isEqualTo(Status.Code.CANCELLED));
                assertThat(calls.get()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThatThrownBy(() -> admission.call(Duration.ofSeconds(1), () -> {
            throw new IllegalStateException("fixture");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(admission.call(Duration.ofSeconds(1), calls::incrementAndGet)).isEqualTo(1);

        var single = new MediaDevSpeechSynthesisAdmission(1, 1);
        var held = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> single.call(Duration.ofSeconds(10), () -> {
                held.countDown();
                try {
                    if (!finish.await(5, TimeUnit.SECONDS)) throw new AssertionError("finish timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return 1;
            }));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> single.call(Duration.ofSeconds(1), calls::incrementAndGet))
                        .isInstanceOf(MediaDevRenderAdmission.CapacityExhaustedException.class);
            } finally {
                finish.countDown();
            }
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        }
    }
}
