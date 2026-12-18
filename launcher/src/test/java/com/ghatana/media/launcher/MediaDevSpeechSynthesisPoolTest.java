package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationSource;
import com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalTtsException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaDevSpeechSynthesisPoolTest {
    private static final Duration BUDGET = Duration.ofSeconds(10);

    @Test void poolRequiresExplicitVerifiedCpuConfiguration() {
        assertThat(MediaDevSpeechSynthesisPool.fromEnvironment(null, Map.of())).isNull();
        assertThat(MediaDevSpeechSynthesisPool.fromEnvironment(null,
                Map.of(MediaDevSpeechSynthesisPool.WORKERS_ENV, "1"))).isNull();
        assertThatThrownBy(() -> MediaDevSpeechSynthesisPool.fromEnvironment(null,
                Map.of(MediaDevSpeechSynthesisPool.WORKERS_ENV, "3")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaDevSpeechSynthesisPool.fromEnvironment(null,
                Map.of(MediaDevSpeechSynthesisPool.WORKERS_ENV, "2")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void duplicateSlotsAreRejected() {
        var a = mock(LocalKokoroSynthesizer.class);
        var b = mock(LocalKokoroSynthesizer.class);
        try (var pool = new MediaDevSpeechSynthesisPool(List.of(a, b), null)) {
            assertThat(pool.capacity()).isEqualTo(2);
        }
        assertThatThrownBy(() -> new MediaDevSpeechSynthesisPool(List.of(a, a), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void slotsAreExclusiveBoundedAndReturnedAfterFailure() throws Exception {
        var first = mock(LocalKokoroSynthesizer.class);
        var second = mock(LocalKokoroSynthesizer.class);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var answer = new LocalKokoroSynthesizer.Synthesis(new byte[] {1}, 24_000, 1, "af_heart", "model", 1);
        org.mockito.stubbing.Answer<LocalKokoroSynthesizer.Synthesis> blocked = call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
            return answer;
        };
        when(first.synthesize(anyString(), anyString(), anyDouble(), any(), any())).thenAnswer(blocked);
        when(second.synthesize(anyString(), anyString(), anyDouble(), any(), any())).thenAnswer(blocked);
        try (var pool = new MediaDevSpeechSynthesisPool(List.of(first, second), null);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = callers.submit(() -> pool.synthesize("a", "af_heart", 1, BUDGET, CancellationToken.NEVER));
            var b = callers.submit(() -> pool.synthesize("b", "af_heart", 1, BUDGET, CancellationToken.NEVER));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> pool.synthesize("c", "af_heart", 1, BUDGET, CancellationToken.NEVER))
                        .isInstanceOfSatisfying(LocalTtsException.class,
                                failure -> assertThat(failure.code()).isEqualTo(LocalTtsException.Code.WORKER_BUSY));
            } finally {
                release.countDown();
            }
            assertThat(a.get(5, TimeUnit.SECONDS)).isSameAs(answer);
            assertThat(b.get(5, TimeUnit.SECONDS)).isSameAs(answer);
            var cancelled = new CancellationSource();
            cancelled.cancel();
            assertThatThrownBy(() -> pool.synthesize("cancelled", "af_heart", 1, BUDGET, cancelled))
                    .isInstanceOfSatisfying(LocalTtsException.class,
                            failure -> assertThat(failure.code()).isEqualTo(LocalTtsException.Code.CANCELLED));
            verify(first, never()).synthesize("cancelled", "af_heart", 1, BUDGET, cancelled);
            verify(second, never()).synthesize("cancelled", "af_heart", 1, BUDGET, cancelled);
            doThrow(new LocalTtsException(LocalTtsException.Code.PROCESS_FAILED, "fixture"))
                    .when(first).synthesize(anyString(), anyString(), anyDouble(), any(), any());
            doThrow(new LocalTtsException(LocalTtsException.Code.PROCESS_FAILED, "fixture"))
                    .when(second).synthesize(anyString(), anyString(), anyDouble(), any(), any());
            assertThatThrownBy(() -> pool.synthesize("failure", "af_heart", 1, BUDGET, CancellationToken.NEVER))
                    .isInstanceOf(LocalTtsException.class);
            doReturn(answer).when(first).synthesize(anyString(), anyString(), anyDouble(), any(), any());
            doReturn(answer).when(second).synthesize(anyString(), anyString(), anyDouble(), any(), any());
            // The failed slot is returned and both slots remain available.
            assertThat(pool.synthesize("next", "af_heart", 1, BUDGET, CancellationToken.NEVER)).isSameAs(answer);
            assertThat(pool.synthesize("last", "af_heart", 1, BUDGET, CancellationToken.NEVER)).isSameAs(answer);
        }
    }
}
