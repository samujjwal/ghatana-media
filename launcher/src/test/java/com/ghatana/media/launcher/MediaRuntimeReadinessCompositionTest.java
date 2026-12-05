package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRuntimeReadinessCompositionTest {
    @Test
    void fullProductStartupWaitsForHostWorkspaceAuthorizationBinding() throws Exception {
        Path root = Files.createTempDirectory("media-full-readiness-");
        MediaRuntimeConfig config = config(root, "production", false);
        MediaNativeLifecycleFeedService feed = unavailableWorkspaceFeed();
        MediaRuntime runtime = runtime(config, root, feed, true, true);
        try {
            assertThat(runtime.coreExecutionReady()).isTrue();
            assertThat(runtime.fullProductReady()).isFalse();
            assertThat(runtime.ready()).isFalse();
            assertThatThrownBy(() -> MediaLauncher.requireStartupReadiness(runtime))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Media Runtime dependencies are not ready");

            // MediaHttpHandler sets this only after it binds the membership and retained selection sources.
            feed.configureWorkspaceAuthorization(true);

            assertThat(runtime.fullProductReady()).isTrue();
            assertThatCode(() -> MediaLauncher.requireStartupReadiness(runtime)).doesNotThrowAnyException();
        } finally {
            runtime.close();
        }
    }

    @Test
    void missingAtomicLifecycleWriterPreventsCoreCompositionEvenInIsolatedDevelopment() throws Exception {
        Path root = Files.createTempDirectory("media-missing-writer-readiness-");
        MediaRuntime runtime = runtime(config(root, "dev", true), root,
                unavailableWorkspaceFeed(), false, false);
        try {
            assertThat(runtime.coreExecutionReady()).isFalse();
            assertThat(runtime.ready()).isFalse();
            assertThatThrownBy(() -> MediaRuntime.requireCoreExecutionReadiness(runtime))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("core dependencies are not ready");
        } finally {
            runtime.close();
        }
    }

    private static MediaRuntime runtime(
            MediaRuntimeConfig config, Path root, MediaNativeLifecycleFeedService feed,
            boolean writersReady, boolean productionEligible) {
        MediaArtifactStore artifacts = storeProxy(MediaArtifactStore.class,
                new LocalMediaRuntimeSupport.FileArtifactStore(root), writersReady, productionEligible,
                Map.of("supportsAtomicUploadStartedLifecycleEvent", writersReady,
                        "supportsAtomicArtifactCompletedLifecycleEvent", writersReady));
        MediaJobStore jobs = storeProxy(MediaJobStore.class,
                new LocalMediaRuntimeSupport.JobStore(), writersReady, productionEligible,
                Map.of("supportsAtomicAcceptedLifecycleEvent", writersReady,
                        "supportsAtomicCancellationRequestLifecycleIntent", writersReady));
        MediaStreamSessionStore streams = storeProxy(MediaStreamSessionStore.class,
                new LocalMediaRuntimeSupport.StreamStore(), writersReady, productionEligible,
                Map.of("supportsAtomicStreamOpenedLifecycleEvent", writersReady,
                        "supportsAtomicStreamClosedLifecycleEvent", writersReady));
        MediaProcessingProvider processor = providerProxy(
                MediaProcessingProvider.class, new LocalMediaRuntimeSupport.DiagnosticProcessor(), productionEligible);
        MediaStreamingProvider streamer = providerProxy(
                MediaStreamingProvider.class, new LocalMediaRuntimeSupport.DiagnosticStreamingProvider(), productionEligible);
        return new MediaRuntime(config, artifacts, jobs, streams, null,
                List.of(processor), List.of(streamer), feed);
    }

    private static MediaRuntimeConfig config(Path root, String profile, boolean isolatedDevelopment) {
        return new MediaRuntimeConfig(true, profile, 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 2,
                "production".equals(profile) ? "artifact-store" : "",
                "production".equals(profile) ? "job-store" : "",
                !"production".equals(profile), !"production".equals(profile), root,
                0, 1, 1, false, isolatedDevelopment);
    }

    private static MediaNativeLifecycleFeedService unavailableWorkspaceFeed() {
        Store store = new Store() {
            @Override public FeedPage pull(Scope scope, int limit, String cursor) {
                throw new AssertionError("read attempted by readiness probe");
            }
            @Override public Checkpoint readCheckpoint(Scope scope) {
                throw new AssertionError("checkpoint read attempted by readiness probe");
            }
            @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
                throw new AssertionError("ACK attempted by readiness probe");
            }
            @Override public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
                throw new AssertionError("alias read attempted by readiness probe");
            }
            @Override public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
                throw new AssertionError("terminal read attempted by readiness probe");
            }
            @Override public boolean ready() { return true; }
        };
        MediaNativeLifecycleFeedContracts.Policy policy = new MediaNativeLifecycleFeedContracts.Policy() {
            @Override public AuthorizationDecision authorize(Operation operation, Scope scope, String targetScope) {
                return new AuthorizationDecision(AuthorizationStatus.UNAVAILABLE, "");
            }
            @Override public boolean ready() { return true; }
            @Override public boolean workspaceAuthorizationReady() { return true; }
        };
        return new MediaNativeLifecycleFeedService(store, policy);
    }

    private static <T> T storeProxy(
            Class<T> contract, T delegate, boolean writersReady, boolean productionEligible,
            Map<String, Boolean> capabilityOverrides) {
        return contract.cast(Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[] {contract},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("durable")) return true;
                    if (method.getName().equals("productionEligible")) return productionEligible;
                    if (method.getName().equals("ready")) return true;
                    Boolean capability = capabilityOverrides.get(method.getName());
                    if (capability != null) return capability;
                    if (method.getName().startsWith("supportsAtomic")) return writersReady;
                    return invoke(delegate, method, arguments);
                }));
    }

    private static <T> T providerProxy(Class<T> contract, T delegate, boolean productionEligible) {
        return contract.cast(Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[] {contract},
                (proxy, method, arguments) -> method.getName().equals("productionEligible")
                        ? productionEligible : invoke(delegate, method, arguments)));
    }

    private static Object invoke(Object delegate, java.lang.reflect.Method method, Object[] arguments)
            throws Throwable {
        try {
            return method.invoke(delegate, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
