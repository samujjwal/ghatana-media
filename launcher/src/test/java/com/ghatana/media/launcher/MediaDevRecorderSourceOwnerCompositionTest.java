package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevRecorderSourceOwnerProvider.CaptionSourceUse;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.internal.MediaCaptureFinalReceiptReader;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MediaDevRecorderSourceOwnerCompositionTest {
    private static final AtomicInteger LOADED_PORTS = new AtomicInteger();
    private static final CaptionSourceUse EXACT_CAPTION_USE = new CaptionSourceUse(
            "project", "revision", "timeline", "semantic-version", "clip", "recorder-render-purpose");
    private static final MediaDevRecorderSourceOwnerProvider.CaptureReceipts NO_CAPTURE =
            (attempt, receipt, artifact, principal, purpose) -> Optional.empty();

    @Test
    void installedCompositionRequiresOneReadyProviderAndCurrentRuntimePolicy(@TempDir Path root) throws Exception {
        var currentPolicy = new AtomicBoolean(false);
        var authority = mock(Authority.class);
        when(authority.ready()).thenAnswer(invocation -> currentPolicy.get());
        LOADED_PORTS.set(0);
        try (var projects = new MediaDevProjectTimelineRuntime(new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
             var runtime = runtime(root, authority)) {
            Map<String, String> environment = Map.of(
                    MediaDevProjectRenderRuntime.FFMPEG_ENV, root.resolve("fixture-ffmpeg").toString(),
                    MediaDevProjectRenderRuntime.FFPROBE_ENV, root.resolve("fixture-ffprobe").toString(),
                    MediaDevCompositeRenderRuntime.TEMP_ROOT_ENV, root.toString());

            var policyUnavailable = compose(root.resolve("policy-unavailable"), runtime, projects, environment, Ready.class);
            assertThat(LOADED_PORTS.get()).isZero();
            assertUnbound(policyUnavailable);

            currentPolicy.set(true);
            assertUnbound(compose(root.resolve("absent"), runtime, projects, environment));
            assertUnbound(compose(root.resolve("unavailable"), runtime, projects, environment, Unavailable.class));
            assertUnbound(compose(root.resolve("multiple"), runtime, projects, environment, Ready.class, Unavailable.class));
            assertThat(LOADED_PORTS.get()).isZero();

            var installed = compose(root.resolve("installed"), runtime, projects, environment, Ready.class);
            assertThat(LOADED_PORTS.get()).isOne();
            assertThatThrownBy(() -> installed.bindRecorderSourceOwners(NO_CAPTURE::find, null, null, null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("bound once");
            var reader = new AuthenticatedPrincipal("tenant", "principal", Instant.now(), AssuranceSource.DEV_ISSUED);
            var caption = mock(MediaArtifact.class);
            when(caption.metadata()).thenReturn(Map.of("recorderCaption", true));
            when(caption.artifactId()).thenReturn("registered-caption");
            installed.requireRecorderCaptionBinding(reader, EXACT_CAPTION_USE, "tenant", "principal", caption);
            var foreignRevision = new CaptionSourceUse("project", "different-revision", "timeline",
                    "semantic-version", "clip", "recorder-render-purpose");
            assertThatThrownBy(() -> installed.requireRecorderCaptionBinding(
                    reader, foreignRevision, "tenant", "principal", caption))
                    .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class);

        }
    }

    @Test
    void productionOwnerAdapterKeepsFileNarrationDeniedWithoutCurrentOwnerReadAndClosesCaptureReaderOnce(
            @TempDir Path root) {
        var authority = mock(Authority.class);
        when(authority.ready()).thenReturn(true);
        var closed = new AtomicBoolean();
        MediaCaptureFinalReceiptReader capture = new MediaCaptureFinalReceiptReader() {
            @Override public Optional<CaptureFinalizationReceipt> findFinalReceipt(CaptureAttemptIdentity attempt,
                    String receiptRef, MediaArtifactVersionReference artifact, AuthenticatedPrincipal reader,
                    String purposeRef, CurrentReaderRights currentRights) { return Optional.empty(); }
            @Override public boolean ready() { return true; }
            @Override public void close() { closed.set(true); }
        };
        try (var projects = new MediaDevProjectTimelineRuntime(new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
             var runtime = runtime(root, authority)) {
            var provider = new MediaRuntimeRecorderSourceOwnerProvider(runtime, projects, null,
                    () -> "ffmpeg version 8.1.2", capture);
            assertThat(provider.ready()).isTrue();
            var reader = new AuthenticatedPrincipal("tenant", "principal", Instant.now(), AssuranceSource.DEV_ISSUED);
            assertThat(provider.ports().narration().permits(reader, "project", "revision", "timeline-version",
                    "recorder-render-purpose", null, null, null, Instant.now())).isFalse();
            provider.close();
            provider.close();
            assertThat(closed).isTrue();
        }
    }

    private static void assertUnbound(MediaDevCompositeRenderRuntime composite) {
        composite.bindRecorderSourceOwners(NO_CAPTURE::find, null, null, null);
    }

    private static MediaDevCompositeRenderRuntime compose(Path serviceRoot, MediaRuntime runtime,
            MediaDevProjectTimelineRuntime projects, Map<String, String> environment, Class<?>... providers) throws Exception {
        if (providers.length > 0) {
            Path services = Files.createDirectories(serviceRoot.resolve("META-INF/services"));
            Files.writeString(services.resolve(MediaDevRecorderSourceOwnerProvider.class.getName()),
                    Arrays.stream(providers).map(Class::getName).collect(Collectors.joining("\n")));
        }
        Thread caller = Thread.currentThread();
        ClassLoader original = caller.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{serviceRoot.toUri().toURL()}, original)) {
            caller.setContextClassLoader(loader);
            return MediaDevCompositeRenderRuntime.compose(runtime, projects, environment, null, MediaDevRequestLedger.inMemory());
        } finally {
            caller.setContextClassLoader(original);
        }
    }

    private static MediaRuntime runtime(Path root, Authority authority) {
        var config = new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                Duration.ofSeconds(2), 2, "", "", true, false, root, 0, 4, 4);
        return new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false), new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(), List.of(), List.of(), authority, null, java.time.Clock.systemUTC());
    }

    public static final class Ready implements MediaDevRecorderSourceOwnerProvider {
        @Override public boolean ready() { return true; }
        @Override public Ports ports() {
            LOADED_PORTS.incrementAndGet();
            return new Ports(NO_CAPTURE, null, null, (reader, use, caption) ->
                    "tenant".equals(reader.tenantId()) && "principal".equals(reader.principalId())
                            && EXACT_CAPTION_USE.equals(use) && "registered-caption".equals(caption.artifactId()));
        }
    }

    public static final class Unavailable implements MediaDevRecorderSourceOwnerProvider {
        @Override public boolean ready() { return false; }
        @Override public Ports ports() {
            throw new AssertionError("unavailable user authority cannot supply recorder ports");
        }
    }
}
