package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.InMemoryMediaHeadLedger;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/** Focused J-19 runtime cancellation tests that do not launch FFmpeg. */
class MediaDevQualityOptimizationCancellationTest {
    private static final String PRINCIPAL = "quality-cancel-owner";

    @Test
    void cancellationIsRegisteredWhileWorkspaceAuthorizationIsPreparingTheSearch() throws Exception {
        Path root = Files.createTempDirectory("media-dev-quality-cancel-preflight-");
        MediaRuntime mediaRuntime = MediaDevProjectRenderHttpTest.runtime(root, 1, 1);
        try (MediaDevRequestLedger ledger = MediaDevRequestLedger.inMemory()) {
            AtomicInteger processCalls = new AtomicInteger();
            MediaDevVideoRuntime.ProcessPort processPort = (command, dir, timeout, maxStdout, watched, watchedMax) -> {
                processCalls.incrementAndGet();
                throw new AssertionError("preflight cancellation must happen before invoking FFmpeg");
            };
            RightsConsentResolver rights = new RightsConsentResolver() {
                @Override public String resolverId() { return "unused-preflight-test-resolver"; }
                @Override public boolean ready() { return true; }
                @Override public Resolution resolve(ResolutionRequest request) {
                    return Resolution.unavailable(resolverId());
                }
            };
            MediaDevVideoRuntime video = new MediaDevVideoRuntime(mediaRuntime, Path.of("/unused/ffmpeg"),
                    Path.of("/unused/ffprobe"), rights, MediaDevProjectRenderRuntime.canonicalRegistrar(mediaRuntime),
                    ledger, processPort, null);
            MediaDevQualityOptimizationRuntime quality = new MediaDevQualityOptimizationRuntime(video, ledger,
                    new InMemoryMediaHeadLedger());
            try {
                String requestId = "cancel-during-preflight";
                String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, PRINCIPAL);
                CountDownLatch authorizationStarted = new CountDownLatch(1);
                CountDownLatch finishAuthorization = new CountDownLatch(1);
                var authority = new MediaDevProjectRenderRuntime.RegistrationAuthority(TENANT, PRINCIPAL, workspaceId,
                        MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                        MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                        null, null, null, null);
                MediaDevProjectRenderRuntime.DeadlineRegistrationAuthorityResolver authorityResolver =
                        (scope, deadline) -> {
                            assertThat(scope).isEqualTo(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
                            assertThat(deadline).isNotNull();
                            authorizationStarted.countDown();
                            try {
                                if (!finishAuthorization.await(10, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("the test did not release workspace authorization");
                                }
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("workspace authorization was interrupted", interrupted);
                            }
                            return authority;
                        };
                var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                        new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()), workspaceId, requestId,
                        authorityResolver);
                var request = new MediaDevQualityOptimizationRuntime.OptimizeRequest(requestId, "lineage-preflight",
                        "source-preflight", "source-version-preflight",
                        MediaDevQualityOptimizationRuntime.ComparisonBasis.SOURCE_RELATIVE_ENCODING_FIDELITY, null,
                        new MediaDevQualityOptimizationRuntime.Target(
                                MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY,
                                MediaDevQualityOptimizationRuntime.Metric.SSIM, 0.9, 0),
                        16, 40, 4);
                AtomicReference<Throwable> optimizeFailure = new AtomicReference<>();
                Thread optimizer = new Thread(() -> {
                    try {
                        quality.optimize(context, TENANT, PRINCIPAL, request, Duration.ofSeconds(30));
                    } catch (Throwable failure) {
                        optimizeFailure.set(failure);
                    }
                }, "j19-cancel-preflight-test");
                try {
                    optimizer.start();
                    assertThat(authorizationStarted.await(5, TimeUnit.SECONDS))
                            .as("workspace authorization is blocked before source lookup or encoding").isTrue();
                    assertThat(quality.cancel(TENANT, PRINCIPAL, requestId))
                            .as("the requestId is cancellable while preflight authorization is in progress").isTrue();
                } finally {
                    finishAuthorization.countDown();
                    optimizer.join(TimeUnit.SECONDS.toMillis(5));
                }
                assertThat(optimizer.isAlive()).as("the cancelled preflight completes").isFalse();
                assertThat(optimizeFailure.get()).isInstanceOf(
                        MediaDevQualityOptimizationRuntime.QualityCancelledException.class);
                assertThat(processCalls).as("preflight cancellation does not start FFmpeg").hasValue(0);
                assertThat(quality.cancel(TENANT, PRINCIPAL, requestId))
                        .as("the request is removed from the cancellation registry after completion").isFalse();
            } finally {
                quality.close();
            }
        } finally {
            mediaRuntime.close();
            deleteTree(root);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
