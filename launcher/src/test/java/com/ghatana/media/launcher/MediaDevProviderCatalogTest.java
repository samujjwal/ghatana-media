package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalModelAdmission;
import com.ghatana.audio.video.vision.local.GroundingDinoDetector;
import com.ghatana.audio.video.vision.local.LocalVisionEngine;
import com.ghatana.audio.video.vision.local.LocalVisionRightsAuthority;
import com.ghatana.audio.video.vision.local.LocalVisionSidecarClient;
import com.ghatana.audiovideo.observability.MediaWorkflowMetrics.LocalProvider;
import com.ghatana.media.launcher.MediaDevProviderCatalog.Observation;
import com.ghatana.media.launcher.MediaDevProviderCatalog.Probe;
import com.ghatana.media.launcher.MediaDevProviderCatalog.State;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.MediaSttLanguageQualification;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * The DEV_ONLY provider catalog: bounded probing (TTL cache, single-flight refresh, concurrency cap, per-probe deadline),
 * production-like redaction and honest readiness from real checks (fake FFmpeg scripts, a loopback fake sidecar and a
 * FIXTURE_ONLY manifest tree). Nothing is READY from configuration alone.
 */
class MediaDevProviderCatalogTest {
    private static final String TOKEN = "fixture-only-token-0123456789abcdef";

    @TempDir
    Path tmp;

    // ----------------------------------------------------------------------------------- bounded probing

    @Test
    void hostReadinessUsesOnlyCurrentCanonicalDecisionsAndFailsClosed() {
        var snapshot = new AtomicReference<Map<String, Object>>(Map.of("ready", true,
                "coreExecutionReady", true, "fullProductReady", false, "privateDetail", "not exposed"));
        var catalog = new MediaDevProviderCatalog(List.of(), Duration.ZERO, 1, false, Clock.systemUTC(),
                Duration.ofSeconds(2), null, snapshot::get);
        try {
            assertThat(catalog.view()).containsEntry("hostReadiness", Map.of("state", "OBSERVED",
                    "startupReady", true, "coreExecutionReady", true, "fullProductReady", false,
                    "processingProviders", Map.of("state", "UNAVAILABLE")));
            snapshot.set(Map.of("ready", false, "coreExecutionReady", false, "fullProductReady", false));
            assertThat(catalog.view()).containsEntry("hostReadiness", Map.of("state", "OBSERVED",
                    "startupReady", false, "coreExecutionReady", false, "fullProductReady", false,
                    "processingProviders", Map.of("state", "UNAVAILABLE")));
            snapshot.set(Map.of("ready", true, "coreExecutionReady", false, "fullProductReady", true));
            assertThat(catalog.view()).containsEntry("hostReadiness", Map.of("state", "UNAVAILABLE"));
            snapshot.set(Map.of("ready", true));
            assertThat(catalog.view()).containsEntry("hostReadiness", Map.of("state", "UNAVAILABLE"));
        } finally {
            catalog.close();
        }
        var failed = new MediaDevProviderCatalog(List.of(), Duration.ZERO, 1, false, Clock.systemUTC(),
                Duration.ofSeconds(2), null, () -> { throw new IllegalStateException("unavailable"); });
        try {
            assertThat(failed.view()).containsEntry("hostReadiness", Map.of("state", "UNAVAILABLE"));
        } finally {
            failed.close();
        }
    }

    @Test
    void hostProviderSelectionProjectsOnlyCanonicalDecisionsAndRejectsInvalidRows() {
        var provider = Map.<String, Object>of("providerId", "local-whisper", "ready", true,
                "usable", false, "productionEligible", true, "boundary", "LOCAL",
                "capabilities", List.of("SPEECH_TO_TEXT"), "reason", "private diagnostic");
        var snapshot = Map.<String, Object>of("ready", true, "coreExecutionReady", true, "fullProductReady", false,
                "components", Map.of("processingProviders", List.of(provider)));
        var projected = MediaDevProviderCatalog.projectHostReadiness(snapshot);
        assertThat(projected).containsEntry("processingProviders", Map.of("state", "OBSERVED", "providers", List.of(
                Map.of("providerId", "local-whisper", "ready", true, "usable", false,
                        "productionEligible", true, "boundary", "LOCAL", "capabilities", List.of("SPEECH_TO_TEXT")))));
        assertThat(projected.toString()).doesNotContain("private diagnostic");

        var empty = Map.<String, Object>of("ready", true, "coreExecutionReady", true, "fullProductReady", false,
                "components", Map.of("processingProviders", List.of()));
        assertThat(MediaDevProviderCatalog.projectHostReadiness(empty)).containsEntry("processingProviders",
                Map.of("state", "OBSERVED", "providers", List.of()));
        var duplicate = Map.<String, Object>of("ready", true, "coreExecutionReady", true, "fullProductReady", false,
                "components", Map.of("processingProviders", List.of(provider, provider)));
        assertThat(MediaDevProviderCatalog.projectHostReadiness(duplicate)).containsEntry("processingProviders",
                Map.of("state", "UNAVAILABLE"));
        var inconsistent = Map.<String, Object>of("providerId", "local-whisper", "ready", false,
                "usable", true, "productionEligible", false, "boundary", "LOCAL", "capabilities", List.of("SPEECH_TO_TEXT"));
        var invalid = Map.<String, Object>of("ready", true, "coreExecutionReady", true, "fullProductReady", false,
                "components", Map.of("processingProviders", List.of(inconsistent)));
        assertThat(MediaDevProviderCatalog.projectHostReadiness(invalid)).containsEntry("processingProviders",
                Map.of("state", "UNAVAILABLE"));
    }

    @Test
    void hostAndProviderProbesCannotStarveEachOtherAtOneProviderWorker() {
        var never = new CountDownLatch(1);
        var blocked = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.QWEN; }
            @Override public String kind() { return "FIXTURE"; }
            @Override public Observation observe() {
                try { never.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                return Observation.of(State.READY, "FIXTURE");
            }
        };
        Map<String, Object> ready = Map.of("ready", true, "coreExecutionReady", true, "fullProductReady", true);
        var catalog = new MediaDevProviderCatalog(List.of(blocked), Duration.ZERO, 1, false, Clock.systemUTC(),
                Duration.ofMillis(400), null, () -> ready);
        try {
            var view = catalog.view();
            assertThat(view.get("hostReadiness")).isEqualTo(MediaDevProviderCatalog.projectHostReadiness(ready));
            assertThat(byId(view).get("qwen")).containsEntry("reason", "PROBE_TIMEOUT");
        } finally {
            catalog.close();
        }
        var fine = fixed(LocalProvider.WHISPER, Observation.of(State.READY, "VERIFIED_AND_PROBED"), new AtomicInteger());
        var hostBlocked = new MediaDevProviderCatalog(List.of(fine), Duration.ZERO, 1, false, Clock.systemUTC(),
                Duration.ofMillis(400), null, () -> {
                    try { never.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return ready;
                });
        try {
            var view = hostBlocked.view();
            assertThat(view.get("hostReadiness")).isEqualTo(Map.of("state", "UNAVAILABLE"));
            assertThat(byId(view).get("whisper")).containsEntry("state", "READY");
        } finally {
            hostBlocked.close();
            never.countDown();
        }
    }

    private static Probe fixed(LocalProvider provider, Observation observation, AtomicInteger calls) {
        return new Probe() {
            @Override public LocalProvider provider() { return provider; }
            @Override public String kind() { return "FIXTURE"; }
            @Override public Observation observe() { calls.incrementAndGet(); return observation; }
        };
    }

    private static MediaDevProviderCatalog catalog(List<Probe> probes, Duration ttl, int concurrency,
                                                   boolean productionLike, Duration deadline) {
        return new MediaDevProviderCatalog(probes, ttl, concurrency, productionLike, Clock.systemUTC(), deadline, null);
    }

    @Test
    void languageQualificationRequiresCurrentExactProfileEvidence() {
        var now = java.time.Instant.parse("2026-12-17T12:00:00Z");
        var profile = new MediaSpeechToTextAdmission.Profile("whisper", "v1", "profile", "v2",
                "sha256:" + "a".repeat(64), MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED,
                Set.of("en-US", "ne"), true, MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND,
                "fixture:profile");
        var en = new MediaSttLanguageQualification.Entry("en-US", MediaSttLanguageQualification.Status.QUALIFIED,
                "profile", "v2", profile.configurationDigest(), "fixture:en", now.minusSeconds(5), now.plusSeconds(5));
        var wrong = new MediaSttLanguageQualification.Entry("ne", MediaSttLanguageQualification.Status.QUALIFIED,
                "profile", "wrong", profile.configurationDigest(), "fixture:wrong", now.minusSeconds(5), now.plusSeconds(5));
        var registry = new MediaSttLanguageQualification.Registry(List.of(en, wrong));
        var partial = MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1", registry, now);
        assertThat(partial.languages()).containsExactly("en-US");
        assertThat(partial.autoQualified()).isFalse();
        assertThat(partial.validUntil()).isEqualTo(now.plusSeconds(5));
        assertThat(MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "wrong", registry, now).languages())
                .isEmpty();
        assertThat(MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1", registry, now.plusSeconds(5))
                .languages()).isEmpty();
        assertThat(MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1", registry, now.minusSeconds(6))
                .languages()).isEmpty();
        var ne = new MediaSttLanguageQualification.Entry("ne", MediaSttLanguageQualification.Status.QUALIFIED,
                "profile", "v2", profile.configurationDigest(), "fixture:ne", now.minusSeconds(5), now.plusSeconds(8));
        var full = MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1",
                new MediaSttLanguageQualification.Registry(List.of(en, ne)), now);
        assertThat(full.languages()).containsExactly("en-US", "ne");
        assertThat(full.autoQualified()).isTrue();
        assertThat(full.validUntil()).isEqualTo(now.plusSeconds(5));
        var withdrawn = new MediaSttLanguageQualification.Entry("en-US", MediaSttLanguageQualification.Status.NOT_QUALIFIED,
                "profile", "v2", profile.configurationDigest(), "fixture:withdrawal", now.plusSeconds(2), now.plusSeconds(3));
        var history = new MediaSttLanguageQualification.Registry(List.of(en, withdrawn));
        var before = MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1", history, now);
        assertThat(before.validUntil()).isEqualTo(now.plusSeconds(2));
        assertThat(MediaDevProviderCatalog.qualifiedLanguages(profile, "whisper", "v1", history, now.plusSeconds(2))
                .languages()).isEmpty();
    }

    @Test
    void catalogRefreshesAtQualificationExpiryBeforeItsNormalTtl() {
        var now = new AtomicReference<>(java.time.Instant.parse("2026-12-17T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public java.time.Instant instant() { return now.get(); }
        };
        var expires = now.get().plusSeconds(2);
        var calls = new AtomicInteger();
        Probe probe = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.WHISPER; }
            @Override public String kind() { return "SPEECH_TO_TEXT"; }
            @Override public Observation observe() {
                calls.incrementAndGet();
                var builder = new Observation.Builder();
                boolean current = clock.instant().isBefore(expires);
                builder.extras.put("qualityQualification", current ? "QUALIFIED" : "NOT_QUALIFIED");
                builder.extras.put("qualifiedLanguageTags", current ? List.of("en-US") : List.of());
                if (current) builder.extras.put("qualityQualificationValidUntil", expires.toString());
                return builder.build(State.READY, "VERIFIED_AND_PROBED", "");
            }
        };
        var catalog = new MediaDevProviderCatalog(List.of(probe), Duration.ofSeconds(30), 1, false,
                clock, Duration.ofSeconds(5), null);
        try {
            assertThat(catalog.view()).containsEntry("cacheTtlSeconds", 2L);
            now.set(expires);
            assertThat(catalog.view()).containsEntry("cacheTtlSeconds", 30L);
            assertThat(calls).hasValue(2);
        } finally {
            catalog.close();
        }
    }

    @Test
    void anObservationIsServedFromTheCacheUntilTheTtlExpires() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        MediaDevProviderCatalog catalog = catalog(List.of(fixed(LocalProvider.WHISPER,
                Observation.of(State.READY, "VERIFIED_AND_PROBED"), calls)), Duration.ofMillis(300), 2, false,
                Duration.ofSeconds(5));
        Map<String, Object> first = catalog.view();
        catalog.view();
        catalog.view();
        assertThat(calls).hasValue(1);
        assertThat(catalog.refreshCount()).isEqualTo(1);
        Thread.sleep(350);
        Map<String, Object> later = catalog.view();
        assertThat(calls).hasValue(2);
        assertThat(later.get("checkedAt")).isNotEqualTo(first.get("checkedAt"));
        catalog.close();
    }

    @Test
    void missingObservationAndExpiredReadyDoNotPublishOrCacheReadiness() {
        AtomicInteger calls = new AtomicInteger();
        Probe slow = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.FLORENCE; }
            @Override public String kind() { return "VISION"; }
            @Override public Observation observe() {
                try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Observation.of(State.READY, "VERIFIED_AND_PROBED");
            }
        };
        var catalog = catalog(List.of(fixed(LocalProvider.WHISPER, null, calls), slow),
                Duration.ofMillis(20), 2, false, Duration.ofSeconds(2));
        try {
            var rows = byId(catalog.view());
            assertThat(rows.get("whisper")).containsEntry("state", "UNAVAILABLE").containsEntry("reason", "PROBE_FAILED");
            assertThat(rows.get("florence")).containsEntry("state", "UNAVAILABLE").containsEntry("reason", "OBSERVATION_EXPIRED");
            catalog.view();
            assertThat(calls).hasValue(2);
        } finally { catalog.close(); }
    }

    @Test
    void concurrentCallersShareOneRefreshAndTheProbeConcurrencyIsCapped() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        List<Probe> probes = new ArrayList<>();
        for (LocalProvider provider : LocalProvider.values()) {
            probes.add(new Probe() {
                @Override public LocalProvider provider() { return provider; }
                @Override public String kind() { return "FIXTURE"; }
                @Override public Observation observe() {
                    calls.incrementAndGet();
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                    try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    active.decrementAndGet();
                    return Observation.of(State.READY, "VERIFIED_AND_PROBED");
                }
            });
        }
        MediaDevProviderCatalog catalog = catalog(probes, Duration.ofSeconds(30), 2, false, Duration.ofSeconds(5));
        ExecutorService callers = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Map<String, Object>>> results = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            results.add(callers.submit(() -> { go.await(); return catalog.view(); }));
        }
        go.countDown();
        for (Future<Map<String, Object>> result : results) assertThat(result.get(30, TimeUnit.SECONDS)).isNotNull();
        callers.shutdownNow();
        assertThat(catalog.refreshCount()).as("16 simultaneous callers share one refresh").isEqualTo(1);
        assertThat(calls).as("each provider probed once").hasValue(LocalProvider.values().length);
        assertThat(maxActive.get()).as("probe concurrency cap").isLessThanOrEqualTo(2);
        catalog.close();
    }

    @Test
    void aProbeThatExceedsItsDeadlineIsUnavailableAndDoesNotBlockTheOthers() {
        CountDownLatch never = new CountDownLatch(1);
        Probe hung = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.QWEN; }
            @Override public String kind() { return "FIXTURE"; }
            @Override public Observation observe() {
                try { never.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Observation.of(State.READY, "NEVER");
            }
        };
        Probe fine = fixed(LocalProvider.WHISPER, Observation.of(State.READY, "VERIFIED_AND_PROBED"), new AtomicInteger());
        Probe broken = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.KOKORO; }
            @Override public String kind() { return "FIXTURE"; }
            @Override public Observation observe() { throw new IllegalStateException("fixture failure"); }
        };
        MediaDevProviderCatalog catalog = catalog(List.of(hung, fine, broken), Duration.ofSeconds(30), 3, false,
                Duration.ofMillis(400));
        Map<String, Object> view = catalog.view();
        Map<String, Map<String, Object>> byId = byId(view);
        assertThat(byId.get("qwen")).containsEntry("state", "UNAVAILABLE").containsEntry("reason", "PROBE_TIMEOUT");
        assertThat(byId.get("whisper")).containsEntry("state", "READY");
        assertThat(byId.get("kokoro")).containsEntry("state", "UNAVAILABLE").containsEntry("reason", "PROBE_FAILED");
        never.countDown();
        catalog.close();
    }

    @Test
    void interruptedWaiterCannotReuseAnExpiredReadySnapshot() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        Probe probe = new Probe() {
            @Override public LocalProvider provider() { return LocalProvider.WHISPER; }
            @Override public String kind() { return "FIXTURE"; }
            @Override public Observation observe() {
                if (calls.incrementAndGet() == 1) return Observation.of(State.READY, "VERIFIED_AND_PROBED");
                refreshStarted.countDown();
                try {
                    releaseRefresh.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return Observation.of(State.UNAVAILABLE, "FIXTURE_UNAVAILABLE");
            }
        };

        var catalog = catalog(List.of(probe), Duration.ZERO, 1, false, Duration.ofSeconds(5));
        try (var refresher = Executors.newSingleThreadExecutor()) {
            assertThat(byId(catalog.view()).get("whisper")).containsEntry("state", "READY");
            Future<Map<String, Object>> refresh = refresher.submit(catalog::view);
            try {
                assertThat(refreshStarted.await(2, TimeUnit.SECONDS)).isTrue();
                CountDownLatch waiterEntered = new CountDownLatch(1);
                var result = new CompletableFuture<Boolean>();
                Thread waiter = Thread.startVirtualThread(() -> {
                    waiterEntered.countDown();
                    try {
                        assertThatThrownBy(catalog::view).isInstanceOf(MediaDevProviderCatalog.CatalogBusyException.class);
                        result.complete(Thread.currentThread().isInterrupted());
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                });
                assertThat(waiterEntered.await(2, TimeUnit.SECONDS)).isTrue();
                waiter.interrupt();
                assertThat(result.get(2, TimeUnit.SECONDS)).isTrue();
            } finally {
                releaseRefresh.countDown();
            }
            assertThat(byId(refresh.get(2, TimeUnit.SECONDS)).get("whisper")).containsEntry("state", "UNAVAILABLE");
            assertThat(calls).hasValue(2);
        } finally {
            catalog.close();
        }
    }

    @Test
    void simultaneousHungProbesShareOneDeadlineAndPreserveCompletedObservations() {
        CountDownLatch release = new CountDownLatch(1);
        List<Probe> probes = new ArrayList<>();
        for (LocalProvider provider : List.of(LocalProvider.WHISPER, LocalProvider.KOKORO,
                LocalProvider.FLORENCE, LocalProvider.QWEN)) {
            probes.add(new Probe() {
                @Override public LocalProvider provider() { return provider; }
                @Override public String kind() { return "FIXTURE"; }
                @Override public Observation observe() {
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return Observation.of(State.UNAVAILABLE, "FIXTURE_RELEASED");
                }
            });
        }
        probes.add(fixed(LocalProvider.FFMPEG, Observation.of(State.READY, "VERIFIED_AND_PROBED"), new AtomicInteger()));

        var catalog = catalog(probes, Duration.ofSeconds(30), probes.size(), false, Duration.ofMillis(500));
        try {
            long started = System.nanoTime();
            var entries = byId(catalog.view());
            var elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertThat(elapsed).as("one 500 ms deadline, with scheduler margin").isLessThan(Duration.ofMillis(1_500));
            for (LocalProvider provider : List.of(LocalProvider.WHISPER, LocalProvider.KOKORO,
                    LocalProvider.FLORENCE, LocalProvider.QWEN)) {
                assertThat(entries.get(provider.label())).containsEntry("state", "UNAVAILABLE")
                        .containsEntry("reason", "PROBE_TIMEOUT");
            }
            assertThat(entries.get("ffmpeg")).containsEntry("state", "READY");
        } finally {
            release.countDown();
            catalog.close();
        }
    }

    @Test
    void viewNeverClaimsProductionEligibilityOrExposesPathsAndProductionLikeOmitsDeviceNames() {
        Observation observation = new Observation(State.READY, "VERIFIED_AND_PROBED", "", "model", "rev", "MIT", true,
                "notice", Map.of("weightsSha256", "a".repeat(64)), java.util.Set.of("en"), java.util.Set.of(),
                MediaDevProviderCatalog.device("GPU", "Quadro RTX 5000", "torch 2.9"), Map.of("runtimeVersion", "v1"));
        Probe probe = fixed(LocalProvider.FLORENCE, observation, new AtomicInteger());
        Map<String, Object> dev = catalog(List.of(probe), Duration.ofSeconds(5), 1, false, Duration.ofSeconds(5)).view();
        Map<String, Object> prod = catalog(List.of(probe), Duration.ofSeconds(5), 1, true, Duration.ofSeconds(5)).view();
        assertThat(dev).containsEntry("productionEligible", false);
        Map<String, Object> devEntry = byId(dev).get("florence");
        assertThat(devEntry).containsEntry("productionEligible", false).containsEntry("fallback", "NONE");
        assertThat(String.valueOf(devEntry.get("device"))).contains("Quadro RTX 5000");
        assertThat(devEntry).containsKey("runtime");
        Map<String, Object> prodEntry = byId(prod).get("florence");
        assertThat(String.valueOf(prodEntry.get("device"))).doesNotContain("Quadro").doesNotContain("torch");
        assertThat(prodEntry).doesNotContainKey("runtime");
        assertThat(String.valueOf(dev) + prod).doesNotContain("/home/").doesNotContain("/tmp/").doesNotContain(TOKEN);
        assertThat(String.valueOf(dev.get("fallbackPolicy"))).startsWith("NONE");
    }

    @Test
    void observationCallbackReceivesEveryProviderOnceAndANullViewBusyIsTyped() {
        List<MediaDevProviderCatalog.Entry> seen = new ArrayList<>();
        MediaDevProviderCatalog catalog = new MediaDevProviderCatalog(List.of(
                fixed(LocalProvider.WHISPER, Observation.of(State.NOT_ADMITTED, "MODEL_DIGEST_MISMATCH"), new AtomicInteger())),
                Duration.ofSeconds(30), 1, false, Clock.systemUTC(), Duration.ofSeconds(2), seen::add);
        catalog.view();
        catalog.view();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).observation().state()).isEqualTo(State.NOT_ADMITTED);
        assertThatThrownBy(() -> catalog(List.of(), Duration.ofSeconds(1), 0, false, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // --------------------------------------------------------------------------------------- FFmpeg probe

    private Path fakeTool(String name, String version, boolean withEncoders) throws IOException {
        Path script = tmp.resolve(name);
        String encoders = withEncoders
                ? " V....D libx264              libx264 H.264\\n A....D aac                  AAC\\n S..... mov_text             MOV text\\n"
                : " V....D mpeg4                MPEG-4\\n";
        Files.writeString(script, "#!/bin/sh\n"
                + "case \"$1\" in\n"
                + "  -version) echo \"" + name + " version " + version + " fixture\"; "
                + "echo \"configuration: --enable-gpl --enable-version3 --enable-libx264\";;\n"
                + "  -hide_banner) printf \"Encoders:\\n ------\\n" + encoders + "\";;\n"
                + "  *) exit 3;;\n"
                + "esac\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }

    @Test
    void ffmpegReadinessComesFromRealToolRunsAndFollowsTheBinaryThroughOutageAndRecovery() throws Exception {
        Path ffmpeg = fakeTool("ffmpeg", "7.0.2", true);
        Path ffprobe = fakeTool("ffprobe", "7.0.2", true);
        Map<String, String> env = Map.of(MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg.toString(),
                MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe.toString());
        Probe probe = new MediaDevProviderCatalog.FfmpegProbe(env);

        Observation ready = probe.observe();
        assertThat(ready.state()).isEqualTo(State.READY);
        assertThat(ready.reason()).isEqualTo("VERIFIED_AND_PROBED");
        assertThat(ready.licenseSpdx()).isEqualTo("GPL-3.0-or-later");
        assertThat(ready.revision()).isEqualTo("7.0.2");
        assertThat(ready.digests()).containsKeys("ffmpegSha256", "ffprobeSha256");
        assertThat(ready.device()).containsEntry("kind", "CPU");

        Path moved = tmp.resolve("ffmpeg.away");
        Files.move(ffmpeg, moved);
        Observation outage = probe.observe();
        assertThat(outage.state()).isEqualTo(State.UNAVAILABLE);
        assertThat(outage.reason()).isEqualTo("FFMPEG_BINARY_MISSING");

        Files.move(moved, ffmpeg);
        assertThat(probe.observe().state()).as("recovers once the binary is back").isEqualTo(State.READY);

        Files.delete(ffprobe);
        assertThat(probe.observe().reason()).isEqualTo("FFPROBE_BINARY_MISSING");
    }

    @Test
    void ffmpegToolchainIsUnavailableWhenBothConfiguredPathsReportTheEncoderIdentity() throws Exception {
        Path ffmpeg = fakeTool("ffmpeg", "7.0.2", true);
        Path expectedProbePath = tmp.resolve("ffprobe");
        Files.copy(ffmpeg, expectedProbePath);
        var probe = new MediaDevProviderCatalog.FfmpegProbe(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg.toString(),
                MediaDevProjectRenderRuntime.FFPROBE_ENV, expectedProbePath.toString()));

        Observation misconfigured = probe.observe();
        assertThat(misconfigured.state()).isEqualTo(State.UNAVAILABLE);
        assertThat(misconfigured.reason()).isEqualTo("TOOL_OUTPUT_UNRECOGNIZED");

        fakeTool("ffprobe", "7.0.2", false);
        assertThat(probe.observe().state()).isEqualTo(State.READY);
    }

    @Test
    void ffmpegWithoutTheRequiredEncodersOrWithoutConfigurationIsNeverReady() throws Exception {
        assertThat(new MediaDevProviderCatalog.FfmpegProbe(Map.of()).observe())
                .satisfies(o -> { assertThat(o.state()).isEqualTo(State.UNAVAILABLE); assertThat(o.reason()).isEqualTo("NOT_CONFIGURED"); });
        Path ffmpeg = fakeTool("ffmpeg", "7.0.2", false);
        Path ffprobe = fakeTool("ffprobe", "7.0.2", false);
        Observation o = new MediaDevProviderCatalog.FfmpegProbe(Map.of(MediaDevProjectRenderRuntime.FFMPEG_ENV,
                ffmpeg.toString(), MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe.toString())).observe();
        assertThat(o.state()).isEqualTo(State.UNAVAILABLE);
        assertThat(o.reason()).isEqualTo("ENCODER_UNAVAILABLE");
        // A relative path is never resolved through PATH.
        assertThat(new MediaDevProviderCatalog.FfmpegProbe(Map.of(MediaDevProjectRenderRuntime.FFMPEG_ENV, "ffmpeg",
                MediaDevProjectRenderRuntime.FFPROBE_ENV, "ffprobe")).observe().reason()).isEqualTo("NOT_CONFIGURED");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "MEDIA_DEV_REAL_CATALOG_FFMPEG", matches = "true")
    void realHostToolchainReadinessDoesNotQualifyMissingModelsOrProductionUse() throws Exception {
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe"));
        var catalog = catalog(List.of(new MediaDevProviderCatalog.FfmpegProbe(Map.of(
                        MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg.toString(),
                        MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe.toString())),
                new MediaDevProviderCatalog.WhisperProbe(null, Map.of()),
                new MediaDevProviderCatalog.KokoroProbe(null),
                new MediaDevProviderCatalog.VisionProbe(LocalProvider.FLORENCE, "VISION", null, false)),
                Duration.ofSeconds(5), 3, false, Duration.ofSeconds(12));
        try {
            var view = catalog.view();
            assertThat(view).containsEntry("scope", "DEV_ONLY").containsEntry("productionEligible", false);
            var providers = byId(view);
            var tool = providers.get("ffmpeg");
            assertThat(tool).containsEntry("state", "READY").containsEntry("productionEligible", false)
                    .containsEntry("fallback", "NONE");
            assertThat(tool.get("digests")).isEqualTo(Map.of(
                    "ffmpegSha256", sha256(Files.readAllBytes(ffmpeg)),
                    "ffprobeSha256", sha256(Files.readAllBytes(ffprobe))));
            for (String id : List.of("whisper", "kokoro", "florence")) {
                assertThat(providers.get(id)).containsEntry("state", "UNAVAILABLE")
                        .containsEntry("productionEligible", false).containsEntry("fallback", "NONE");
            }
        } finally {
            catalog.close();
        }
    }

    @Test
    void ffmpegLicenceIsDerivedFromTheBinaryConfigurationLine() {
        assertThat(MediaDevProviderCatalog.FfmpegProbe.spdxFromConfiguration("")).isEqualTo("NOASSERTION");
        assertThat(MediaDevProviderCatalog.FfmpegProbe.spdxFromConfiguration("configuration:"))
                .isEqualTo("NOASSERTION");
        assertThat(MediaDevProviderCatalog.FfmpegProbe.spdxFromConfiguration("configuration: --enable-gpl"))
                .isEqualTo("GPL-2.0-or-later");
        assertThat(MediaDevProviderCatalog.FfmpegProbe.spdxFromConfiguration("configuration: --enable-gpl --enable-nonfree"))
                .isEqualTo("LicenseRef-FFmpeg-nonfree");
        assertThat(MediaDevProviderCatalog.FfmpegProbe.spdxFromConfiguration("configuration: --enable-shared"))
                .isEqualTo("LGPL-2.1-or-later");
    }

    @Test
    void workerDiagnosticsCannotExposePathsOrClaimAnUnknownDevice() {
        var identity = new Observation.Builder();
        identity.voices = Set.of("af_heart");
        var ready = MediaDevProviderCatalog.KokoroProbe.observeHealth(identity, """
                {"status":"UP","verified":true,"voices":["af_heart"],"device":"cuda-invalid",
                 "cudaDevice":"/private/token","torch":"https://private.example/token",
                 "deviceNote":"/private/secret"}
                """, 1, Set.of("af_heart"));
        assertThat(ready.device()).containsEntry("kind", "UNREPORTED").containsEntry("reported", false);
        assertThat(ready.extras().toString()).doesNotContain("/private", "https://");
        var refused = MediaDevProviderCatalog.KokoroProbe.observeHealth(new Observation.Builder(), """
                {"status":"REFUSED","reason":"/private/secret"}
                """, 1, Set.of("af_heart"));
        assertThat(refused.detail()).isEmpty();
        assertThat(MediaDevProviderCatalog.device("GPU", "/private/secret", "https://private.example"))
                .containsEntry("name", "").containsEntry("runtimeVersion", "");
    }

    // --------------------------------------------------------------------------------------- vision probe

    /** Writes FIXTURE_ONLY files plus a matching directory manifest; the "weights" are a few bytes, never a model. */
    private static Path modelDir(Path parent, String name, String modelId, String role, String spdx) throws IOException {
        Path dir = Files.createDirectory(parent.resolve(name));
        byte[] weights = ("FIXTURE_ONLY weights for " + name).getBytes(StandardCharsets.UTF_8);
        byte[] license = ("FIXTURE_ONLY licence text " + spdx).getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("model.safetensors"), weights);
        Files.write(dir.resolve("LICENSE"), license);
        String fileSet = sha256(("LICENSE:" + sha256(license) + "\nmodel.safetensors:" + sha256(weights) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        String manifest = "{\"schemaVersion\":\"ghatana.media.local-model-manifest.v1\",\"modelId\":\"" + modelId
                + "\",\"role\":\"" + role + "\",\"sourceUrl\":\"https://example.invalid/fixture\",\"revision\":\""
                + "a".repeat(40) + "\",\"spdxLicense\":\"" + spdx + "\",\"licenseFile\":{\"path\":\"LICENSE\","
                + "\"sha256\":\"" + sha256(license) + "\",\"source\":\"fixture\"},\"files\":["
                + entry("LICENSE", license) + "," + entry("model.safetensors", weights)
                + "],\"fileSetSha256\":\"" + fileSet + "\",\"remoteCode\":{\"required\":false,\"files\":[]},"
                + "\"runtime\":{\"kind\":\"fixture\",\"quantization\":\"none\"},\"ownerDecision\":{\"quote\":\""
                + LocalModelManifest.OWNER_DECISION_QUOTE + "\",\"decidedOn\":\"2026-11-14\",\"channel\":\"user chat\","
                + "\"licenseNote\":\"" + LocalModelManifest.OWNER_LICENSE_STATEMENT + "\"},\"attribution\":\"fixture\","
                + "\"obligations\":[]}";
        Files.writeString(dir.resolve(LocalModelManifest.DIRECTORY_MANIFEST_FILE), manifest);
        return dir;
    }

    private static String entry(String path, byte[] bytes) {
        return "{\"path\":\"" + path + "\",\"sha256\":\"" + sha256(bytes) + "\",\"sizeBytes\":" + bytes.length + "}";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A loopback sidecar stand-in whose health answer can be changed or whose port can be closed and reopened. */
    private static final class FakeSidecar implements AutoCloseable {
        final int port;
        final AtomicInteger delayMillis = new AtomicInteger();
        final AtomicReference<String> body = new AtomicReference<>(
                "{\"status\":\"UP\",\"floren2Loaded\":true,\"qwenLoaded\":false,\"device\":\"cuda:0\","
                        + "\"deviceInfo\":{\"kind\":\"GPU\",\"name\":\"Fixture GPU\",\"torch\":\"fixture\"}}");
        private HttpServer server;

        FakeSidecar() throws IOException {
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            start();
        }

        void start() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            server.createContext("/v1/health", exchange -> {
                try { Thread.sleep(delayMillis.get()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
        }

        void stop() { server.stop(0); }

        @Override public void close() { server.stop(0); }
    }

    private static LocalVisionEngine engine(FakeSidecar sidecar, Path florence, Path qwen) {
        LocalVisionSidecarClient client = new LocalVisionSidecarClient(URI.create("http://127.0.0.1:" + sidecar.port),
                TOKEN, Duration.ofSeconds(30));
        return new LocalVisionEngine(client,
                new LocalModelAdmission(florence, LocalVisionEngine.FLORENCE_MODEL_ID, "VISION", "MIT"),
                new LocalModelAdmission(qwen, LocalVisionEngine.QWEN_MODEL_ID, "MULTIMODAL_QA", "Apache-2.0"),
                LocalVisionRightsAuthority.unavailable());
    }

    private static String modelHealth(Path dir, String modelId) throws IOException {
        String digest = sha256(Files.readAllBytes(dir.resolve(LocalModelManifest.DIRECTORY_MANIFEST_FILE)));
        return "{\"modelId\":\"" + modelId + "\",\"revision\":\"" + "a".repeat(40)
                + "\",\"manifestSha256\":\"" + digest + "\"}";
    }

    @Test
    void oversizedVisionHealthIsCancelledBeforeTheResponseCompletes() throws Exception {
        var finish = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/health", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[2 * 1024 * 1024 + 1]);
                exchange.getResponseBody().flush();
                try { finish.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        });
        server.start();
        try {
            var client = new LocalVisionSidecarClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    TOKEN, Duration.ofSeconds(10));
            var observation = client.health(Duration.ofSeconds(4));
            assertThat(observation.state()).isEqualTo(LocalVisionSidecarClient.Health.State.UNREACHABLE);
            assertThat(observation.body()).isEmpty();
        } finally {
            finish.countDown();
            server.stop(0);
        }
    }

    @Test
    void visionReadinessFollowsTheSidecarThroughOutageAndRecoveryWithTheDeviceItReports() throws Exception {
        Path florence = modelDir(tmp, "florence", LocalVisionEngine.FLORENCE_MODEL_ID, "VISION", "MIT");
        Path qwen = modelDir(tmp, "qwen", LocalVisionEngine.QWEN_MODEL_ID, "MULTIMODAL_QA", "Apache-2.0");
        try (FakeSidecar sidecar = new FakeSidecar()) {
            String models = "\"florenceModel\":" + modelHealth(florence, LocalVisionEngine.FLORENCE_MODEL_ID)
                    + ",\"qwenModel\":" + modelHealth(qwen, LocalVisionEngine.QWEN_MODEL_ID);
            String goodHealth = "{\"status\":\"UP\",\"floren2Loaded\":true,\"qwenLoaded\":false,"
                    + "\"deviceInfo\":{\"kind\":\"GPU\",\"name\":\"Fixture GPU\",\"torch\":\"fixture\"}," + models + "}";
            sidecar.body.set(goodHealth);
            LocalVisionEngine engine = engine(sidecar, florence, qwen);
            Probe florenceProbe = new MediaDevProviderCatalog.VisionProbe(LocalProvider.FLORENCE, "VISION", engine, false);

            Observation ready = florenceProbe.observe();
            assertThat(ready.state()).isEqualTo(State.READY);
            assertThat(ready.device()).containsEntry("kind", "GPU").containsEntry("name", "Fixture GPU");
            assertThat(ready.licenseSpdx()).isEqualTo("MIT");
            assertThat(ready.digests()).containsKey("fileSetSha256");
            assertThat(ready.extras()).containsEntry("modelLoaded", true)
                    .containsEntry("qualityQualification", "NOT_QUALIFIED");

            sidecar.body.set("{\"status\":\"UP\",\"floren2Loaded\":false,\"qwenLoaded\":true," + models + "}");
            Observation unloaded = florenceProbe.observe();
            assertThat(unloaded.state()).isEqualTo(State.DEGRADED);
            assertThat(unloaded.reason()).isEqualTo("MODEL_NOT_LOADED");
            assertThat(unloaded.extras()).containsEntry("modelLoaded", false);
            assertThat(new MediaDevProviderCatalog.VisionProbe(LocalProvider.QWEN, "MULTIMODAL_QA", engine, true)
                    .observe().state()).isEqualTo(State.READY);
            for (String invalid : List.of("null", "{}", "not JSON", "{\"status\":\"DOWN\",\"floren2Loaded\":true}",
                    "{\"status\":\"DOWN\",\"status\":\"UP\",\"floren2Loaded\":true}", goodHealth + "{}")) {
                sidecar.body.set(invalid);
                assertThat(engine.sidecarHealthy()).isFalse();
                assertThat(florenceProbe.observe().state()).isEqualTo(State.UNAVAILABLE);
            }
            sidecar.body.set("{\"status\":\"UP\",\"floren2Loaded\":\"true\"}");
            assertThat(florenceProbe.observe().reason()).isEqualTo("SIDECAR_HEALTH_MALFORMED");
            sidecar.body.set("{\"status\":\"UP\",\"floren2Loaded\":true}");
            assertThat(florenceProbe.observe().reason()).isEqualTo("SIDECAR_MODEL_IDENTITY_MISSING");
            sidecar.body.set("{\"status\":\"UP\",\"floren2Loaded\":true,\"florenceModel\":"
                    + modelHealth(qwen, LocalVisionEngine.QWEN_MODEL_ID) + "}");
            assertThat(florenceProbe.observe().reason()).isEqualTo("SIDECAR_MODEL_IDENTITY_MISMATCH");
            sidecar.body.set(goodHealth.replace(sha256(Files.readAllBytes(
                    florence.resolve(LocalModelManifest.DIRECTORY_MANIFEST_FILE))), "b".repeat(64)));
            assertThat(florenceProbe.observe().state()).isEqualTo(State.NOT_ADMITTED);
            sidecar.body.set(goodHealth);
            sidecar.stop();
            Observation down = florenceProbe.observe();
            assertThat(down.state()).isEqualTo(State.UNAVAILABLE);
            assertThat(down.reason()).isEqualTo("SIDECAR_UNREACHABLE");

            sidecar.start();
            assertThat(florenceProbe.observe().state()).isEqualTo(State.READY);

            // Degraded: the process answers but not within the probe's budget (hung or saturated).
            sidecar.delayMillis.set(5_000);
            Observation slow = florenceProbe.observe();
            assertThat(slow.state()).isEqualTo(State.DEGRADED);
            assertThat(slow.reason()).isEqualTo("SIDECAR_HEALTH_TIMEOUT");
            sidecar.delayMillis.set(0);
            assertThat(florenceProbe.observe().state()).isEqualTo(State.READY);

            // The qualified weights are swapped after admission: withdrawn, with the digest cause kept.
            Files.writeString(florence.resolve("model.safetensors"), "tampered after admission");
            Observation withdrawn = florenceProbe.observe();
            assertThat(withdrawn.state()).isEqualTo(State.WITHDRAWN);
            assertThat(withdrawn.reason()).isEqualTo("MODEL_FILES_CHANGED");
            assertThat(withdrawn.detail()).isEqualTo(LocalModelAdmission.NOT_ADMITTED_DIGEST);
        }
    }

    @Test
    void visionModelThatWasNeverAdmittedIsNotAdmittedWithTheStableReasonAndAbsentEngineIsUnavailable() throws Exception {
        Path florence = modelDir(tmp, "florence", LocalVisionEngine.FLORENCE_MODEL_ID, "VISION", "MIT");
        Files.writeString(florence.resolve("model.safetensors"), "tampered before admission");
        Path missing = tmp.resolve("no-qwen-here");
        try (FakeSidecar sidecar = new FakeSidecar()) {
            LocalVisionEngine engine = engine(sidecar, florence, missing);
            Observation bad = new MediaDevProviderCatalog.VisionProbe(LocalProvider.FLORENCE, "VISION", engine, false).observe();
            assertThat(bad.state()).isEqualTo(State.NOT_ADMITTED);
            assertThat(bad.reason()).isEqualTo(LocalModelAdmission.NOT_ADMITTED_DIGEST);
            Observation absent = new MediaDevProviderCatalog.VisionProbe(LocalProvider.QWEN, "MULTIMODAL_QA", engine, true).observe();
            assertThat(absent.state()).isEqualTo(State.NOT_ADMITTED);
            assertThat(absent.reason()).isEqualTo(LocalModelAdmission.NOT_ADMITTED_MANIFEST_MISSING);
        }
        Observation none = new MediaDevProviderCatalog.VisionProbe(LocalProvider.FLORENCE, "VISION", null, false).observe();
        assertThat(none.state()).isEqualTo(State.UNAVAILABLE);
        assertThat(none.reason()).isEqualTo("NOT_CONFIGURED");
    }

    @Test
    void kokoroHealthCannotOfferVoicesOfADeadOrReplacedWorker() {
        for (boolean restarted : List.of(false, true)) {
            var worker = org.mockito.Mockito.mock(com.ghatana.tts.local.LocalKokoroWorker.class);
            org.mockito.Mockito.when(worker.running()).thenReturn(true, restarted);
            org.mockito.Mockito.when(worker.startCount()).thenReturn(1, 2);
            org.mockito.Mockito.when(worker.healthJson()).thenReturn("""
                    {"status":"UP","verified":true,"voices":["af_heart"]}
                    """);
            var identity = new Observation.Builder();
            identity.voices = Set.of("af_heart");
            var result = MediaDevProviderCatalog.KokoroProbe.probeWorker(identity, worker, identity.voices);
            assertThat(result.state()).isEqualTo(State.UNAVAILABLE);
            assertThat(result.reason()).isEqualTo(restarted ? "WORKER_CHANGED_DURING_PROBE" : "WORKER_NOT_RUNNING");
            assertThat(result.voices()).isEmpty();
        }
    }

    @Test
    void kokoroHealthMustVerifyTheExactManifestVoiceInventoryBeforeReadiness() {
        Set<String> voices = Set.of("af_heart", "am_michael");
        for (String invalid : List.of(
                """
                {"status":"UP","verified":true}
                """,
                """
                {"status":"UP","verified":true,"voices":["af_heart","am_other"]}
                """,
                """
                {"status":"UP","verified":true,"voices":["af_heart","af_heart"]}
                """,
                """
                {"status":"UP","verified":true,"voices":["af_heart",12]}
                """,
                """
                {"status":"UP","verified":false,"voices":["af_heart","am_michael"]}
                """)) {
            var identity = new Observation.Builder();
            identity.voices = voices;
            Observation observed = MediaDevProviderCatalog.KokoroProbe.observeHealth(identity, invalid, 1, voices);
            assertThat(observed.state()).isEqualTo(State.NOT_ADMITTED);
            assertThat(observed.reason()).isEqualTo("WORKER_INVENTORY_NOT_VERIFIED");
            assertThat(observed.voices()).isEmpty();
        }
        var identity = new Observation.Builder();
        identity.voices = voices;
        Observation ready = MediaDevProviderCatalog.KokoroProbe.observeHealth(identity, """
                {"status":"UP","verified":true,"voices":["am_michael","af_heart"]}
                """, 1, voices);
        assertThat(ready.state()).isEqualTo(State.READY);
        assertThat(ready.voices()).isEqualTo(voices);
    }

    @Test
    void kokoroVerifiesFullWorkerInventoryButOnlyOffersTheConfiguredVoiceSubset() {
        Set<String> manifestVoices = Set.of("af_heart", "ef_dora");
        var identity = new Observation.Builder();
        identity.voices = Set.of("af_heart");
        identity.languages = MediaDevSpeechRuntime.offeredVoiceLanguages(Set.of("en", "es"), identity.voices);
        Observation ready = MediaDevProviderCatalog.KokoroProbe.observeHealth(identity, """
                {"status":"UP","verified":true,"voices":["ef_dora","af_heart"]}
                """, 1, manifestVoices);
        assertThat(ready.state()).isEqualTo(State.READY);
        assertThat(ready.voices()).containsExactly("af_heart");
        assertThat(ready.languages()).containsExactly("en");

        var invalidSelection = new Observation.Builder();
        invalidSelection.voices = Set.of("unverified_voice");
        invalidSelection.languages = Set.of("en");
        Observation refused = MediaDevProviderCatalog.KokoroProbe.observeHealth(invalidSelection, """
                {"status":"UP","verified":true,"voices":["ef_dora","af_heart"]}
                """, 1, manifestVoices);
        assertThat(refused.state()).isEqualTo(State.NOT_ADMITTED);
        assertThat(refused.voices()).isEmpty();
        assertThat(refused.languages()).isEmpty();
    }

    @Test
    void kokoroPolicyCompatibilityUsesTheRecordedManifestAndDevFence() throws Exception {
        Path example = Path.of("../config/model-runtimes/kokoro-82m.manifest.example.json");
        if (!Files.exists(example)) example = Path.of("config/model-runtimes/kokoro-82m.manifest.example.json");
        LocalModelManifest manifest = LocalModelManifest.read(example);
        assertThat(MediaDevProviderCatalog.KokoroProbe.manifestVoiceInventory(manifest)).contains("af_heart");
        Set<String> offered = Set.of("af_heart", "am_michael", "unknown");
        assertThat(MediaDevProviderCatalog.KokoroProbe.compatibleVoices(true, manifest, offered))
                .containsExactly("af_heart", "am_michael");
        assertThat(MediaDevProviderCatalog.KokoroProbe.compatibleVoices(false, manifest, offered)).isEmpty();
        assertThat(MediaDevProviderCatalog.KokoroProbe.compatibleVoices(true, null, offered)).isEmpty();
    }

    @Test
    void speechProvidersThatAreNotComposedAreUnavailableNotReady() {
        assertThat(new MediaDevProviderCatalog.WhisperProbe(null, Map.of()).observe().state()).isEqualTo(State.UNAVAILABLE);
        assertThat(new MediaDevProviderCatalog.KokoroProbe(null).observe().reason()).isEqualTo("NOT_CONFIGURED");
    }

    @Test
    void whisperCatalogReportsSelectedModelAndItsUnqualifiedStatus() throws Exception {
        Path executable = Files.writeString(tmp.resolve("whisper-cli"), "fixture");
        assertThat(executable.toFile().setExecutable(true)).isTrue();
        var manifest = mock(LocalModelManifest.class);
        var install = mock(LocalModelInstall.class);
        var stt = mock(LocalWhisperCppSttProvider.class);
        var runner = mock(LocalWhisperCppRunner.class);
        when(stt.install()).thenReturn(install);
        when(install.state()).thenReturn(LocalModelInstall.State.VERIFIED);
        when(install.stillCurrent()).thenReturn(true);
        when(install.manifestSha256()).thenReturn("b".repeat(64));
        when(install.manifest()).thenReturn(manifest);
        when(manifest.modelId()).thenReturn("openai/whisper-tiny multilingual");
        when(manifest.source()).thenReturn(new LocalModelManifest.Source("fixture", "tiny-revision"));
        when(manifest.license()).thenReturn(new LocalModelManifest.License("MIT", "fixture", "2026-12-16"));
        when(manifest.attribution()).thenReturn(new LocalModelManifest.Attribution(true, "fixture"));
        when(manifest.admission()).thenReturn(new LocalModelManifest.Admission("DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY", false));
        when(manifest.verifiedLanguages()).thenReturn(Set.of("en"));
        when(manifest.first(LocalModelManifest.FileRole.WEIGHTS)).thenReturn(
                new LocalModelManifest.FileEntry(LocalModelManifest.FileRole.WEIGHTS, "weights.bin", "a".repeat(64), 1));
        when(manifest.runtime()).thenReturn(new LocalModelManifest.RuntimeBinding("whisper.cpp", "v1.9.6", "rev",
                LocalModelManifest.sha256(executable)));
        when(stt.runner()).thenReturn(runner);
        when(stt.ready()).thenReturn(true);
        when(stt.streamConfigurationDigest()).thenReturn("c".repeat(64));
        when(stt.speechToTextProfile()).thenReturn(java.util.Optional.of(new MediaSpeechToTextAdmission.Profile(
                "whisper-cpp-local", "v1.9.6", "whisper-tiny-cpp-local", "tiny-revision", "sha256:" + "a".repeat(64),
                MediaSpeechToTextAdmission.ProfileQualification.NOT_QUALIFIED, Set.of("en"), false,
                MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND, "")));
        when(runner.probe(any())).thenReturn(new BoundedProcessRunner.Result(BoundedProcessRunner.End.EXITED, 0,
                new byte[0], 0, ""));
        var observed = new MediaDevProviderCatalog.WhisperProbe(stt,
                Map.of(LocalWhisperCppSttProvider.ENV_WHISPER_BIN, executable.toString())).observe();
        assertThat(observed.state()).isIn(State.READY, State.DEGRADED);
        assertThat(observed.modelId()).isEqualTo("openai/whisper-tiny multilingual");
        assertThat(observed.extras()).containsEntry("qualityQualification", "NOT_QUALIFIED")
                .containsEntry("artifactAdmission", "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY");
        assertThat(observed.extras()).doesNotContainKey("devStreamModelConfigurationSha256");
        var stream = new MediaDevProviderCatalog.WhisperProbe(stt, Map.of(
                LocalWhisperCppSttProvider.ENV_WHISPER_BIN, executable.toString(),
                "MEDIA_DEV_SPEECH_STREAM_ENABLED", "true")).observe();
        assertThat(stream.extras()).containsEntry("devStreamModelConfigurationSha256", "c".repeat(64));
        verify(runner, times(2)).probe(any());
    }

    @Test
    void dinoCatalogRequiresExactAuthenticatedHealthIdentityAndNeverClaimsQualification() throws Exception {
        assertThat(new MediaDevProviderCatalog.DinoProbe(null).observe().reason()).isEqualTo("NOT_CONFIGURED");
        try (FakeSidecar sidecar = new FakeSidecar()) {
            var client = new LocalVisionSidecarClient(URI.create("http://127.0.0.1:" + sidecar.port), TOKEN,
                    Duration.ofSeconds(5));
            var probe = new MediaDevProviderCatalog.DinoProbe(new GroundingDinoDetector(client, "dog"));
            sidecar.body.set("{\"status\":\"UP\",\"groundingDino\":{\"qualification\":\"DEV_ONLY\"}}");
            assertThat(probe.observe().state()).isEqualTo(State.NOT_ADMITTED);
            sidecar.body.set(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(
                    Map.of("status", "UP", "groundingDino", GroundingDinoDetector.IDENTITY)));
            var ready = probe.observe();
            assertThat(ready.state()).isEqualTo(State.READY);
            assertThat(ready.modelId()).isEqualTo(GroundingDinoDetector.IDENTITY.get("modelId"));
            assertThat(ready.extras()).containsEntry("qualityQualification", "NOT_QUALIFIED")
                    .containsEntry("targetClass", "dog");
            sidecar.body.set("{\"status\":\"UP\",\"groundingDino\":{\"qualification\":\"DEV_ONLY\"}}");
            assertThat(probe.observe().state()).isEqualTo(State.WITHDRAWN);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> byId(Map<String, Object> view) {
        Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        for (Map<String, Object> provider : (List<Map<String, Object>>) view.get("providers")) {
            out.put(String.valueOf(provider.get("providerId")), provider);
        }
        return out;
    }
}
