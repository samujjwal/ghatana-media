package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Opt-in native lifecycle subscriber using an allowlisted OIDC service client or protected token file. */
final class MediaNativeLifecycleSubscriberWorker implements AutoCloseable {
    static final String ENABLED_ENV = "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED";
    static final String WORKSPACE_ENV = "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID";
    static final String PAGE_SIZE_ENV = "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_PAGE_SIZE";
    static final String POLL_INTERVAL_ENV = "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_POLL_INTERVAL_MS";

    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 100;
    private static final long DEFAULT_POLL_INTERVAL_MILLIS = 5_000;
    private static final long MIN_POLL_INTERVAL_MILLIS = 1_000;
    private static final long MAX_POLL_INTERVAL_MILLIS = 300_000;

    private final MediaNativeLifecycleFeedService feed;
    private final MediaNativeLifecycleSubscriberService subscriber;
    private final MediaJobWorkloadDelegation.WorkerTokenSource tokenSource;
    private final MediaNativeLifecycleWorkloadScopes workloadScopes;
    private final String workspaceId;
    private final int pageSize;
    private final Duration pollInterval;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ScheduledExecutorService scheduler;

    MediaNativeLifecycleSubscriberWorker(
            MediaNativeLifecycleFeedService feed,
            MediaNativeLifecycleSubscriberService subscriber,
            MediaJobWorkloadDelegation.WorkerTokenSource tokenSource,
            MediaNativeLifecycleWorkloadScopes workloadScopes,
            String workspaceId,
            int pageSize,
            Duration pollInterval) {
        this.feed = Objects.requireNonNull(feed, "feed");
        this.subscriber = Objects.requireNonNull(subscriber, "subscriber");
        this.tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        this.workloadScopes = Objects.requireNonNull(workloadScopes, "workloadScopes");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.pageSize = pageSize;
        this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
    }

    static Optional<MediaNativeLifecycleSubscriberWorker> compose(
            Map<String, String> environment,
            MediaNativeLifecycleFeedService feed,
            MediaNativeLifecycleSubscriberService subscriber,
            IdentityContinuationGateway gateway) {
        Objects.requireNonNull(environment, "environment");
        if (!enabled(environment)) return Optional.empty();

        String workspaceId = required(environment, WORKSPACE_ENV, 128);
        int pageSize = boundedInt(environment, PAGE_SIZE_ENV, DEFAULT_PAGE_SIZE, 1, MAX_PAGE_SIZE);
        long pollMillis = boundedLong(environment, POLL_INTERVAL_ENV, DEFAULT_POLL_INTERVAL_MILLIS,
                MIN_POLL_INTERVAL_MILLIS, MAX_POLL_INTERVAL_MILLIS);
        MediaJobWorkloadDelegation.WorkerTokenSource tokenSource = tokenSourceFromEnvironment(environment)
                .orElseThrow(() -> new IllegalArgumentException(
                        ENABLED_ENV + " requires a client-credentials source or "
                                + MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV));
        OidcAccessTokenVerifier verifier = OidcAccessTokenVerifier.fromEnvironment(environment, Clock.systemUTC())
                .orElseThrow(() -> new IllegalArgumentException(
                        ENABLED_ENV + " requires configured Media OIDC verification"));
        if (gateway == null || !safeEnabled(gateway) || !tokenSource.ready()) {
            throw new IllegalStateException("enabled lifecycle subscriber requires Shared auth and a ready token source");
        }
        MediaNativeLifecycleWorkloadScopes scopes =
                new MediaNativeLifecycleWorkloadScopes(gateway, verifier, Clock.systemUTC());
        if (!scopes.ready()) {
            throw new IllegalStateException("enabled lifecycle subscriber requires current Shared membership resolution");
        }
        if (feed == null || subscriber == null) {
            throw new IllegalStateException("enabled lifecycle subscriber requires a composed feed and projection consumer");
        }

        // A standalone worker process has no HTTP host to mark its current Shared resolver as installed.
        feed.configureWorkloadAuthorization(true);
        MediaNativeLifecycleSubscriberWorker worker = new MediaNativeLifecycleSubscriberWorker(
                feed, subscriber, tokenSource, scopes, workspaceId, pageSize, Duration.ofMillis(pollMillis));
        if (!worker.ready()) {
            throw new IllegalStateException("enabled lifecycle subscriber feed or projection store is unavailable");
        }
        return Optional.of(worker);
    }

    static Optional<MediaJobWorkloadDelegation.WorkerTokenSource> tokenSourceFromEnvironment(
            Map<String, String> environment) {
        Optional<MediaNativeLifecycleSubscriberAccessTokenSource> projected =
                MediaNativeLifecycleSubscriberAccessTokenSource.fromEnvironment(environment);
        Optional<MediaJobWorkloadAccessTokenSource> clientCredentials =
                MediaJobWorkloadAccessTokenSource.lifecycleSubscriberFromEnvironment(environment);
        if (projected.isPresent() && clientCredentials.isPresent()) {
            throw new IllegalArgumentException("lifecycle subscriber token sources are mutually exclusive");
        }
        return projected.<MediaJobWorkloadDelegation.WorkerTokenSource>map(source -> source)
                .or(() -> clientCredentials.map(source -> source));
    }

    private static boolean enabled(Map<String, String> environment) {
        String value = environment.get(ENABLED_ENV);
        if (value == null || value.isEmpty() || "false".equals(value)) return false;
        if ("true".equals(value)) return true;
        throw new IllegalArgumentException(ENABLED_ENV + " must be exactly true or false");
    }

    private static String required(Map<String, String> environment, String key, int maxLength) {
        String value = environment.get(key);
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > maxLength
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(key + " is required and must be bounded");
        }
        return value;
    }

    private static int boundedInt(Map<String, String> environment, String key, int fallback, int min, int max) {
        long value = boundedLong(environment, key, fallback, min, max);
        return Math.toIntExact(value);
    }

    private static long boundedLong(Map<String, String> environment, String key, long fallback, long min, long max) {
        String raw = environment.get(key);
        if (raw == null || raw.isEmpty()) return fallback;
        if (!raw.equals(raw.strip())) throw new IllegalArgumentException(key + " must not have boundary whitespace");
        final long value;
        try { value = Long.parseLong(raw); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(key + " must be an integer", invalid); }
        if (value < min || value > max) throw new IllegalArgumentException(key + " is outside its allowed range");
        return value;
    }

    private static boolean safeEnabled(IdentityContinuationGateway gateway) {
        try { return gateway.isEnabled(); }
        catch (RuntimeException unavailable) { return false; }
    }

    boolean ready() {
        try {
            return !closed.get() && feed.ready() && subscriber.ready()
                    && tokenSource.ready() && workloadScopes.ready();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    Duration pollInterval() { return pollInterval; }

    void start(Consumer<RuntimeException> failureHandler) {
        Objects.requireNonNull(failureHandler, "failureHandler");
        if (closed.get()) throw new IllegalStateException("lifecycle subscriber worker is closed");
        if (scheduler != null) throw new IllegalStateException("lifecycle subscriber worker is already started");
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "media-native-lifecycle-subscriber");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            if (closed.get()) return;
            try { pollOnce(); }
            catch (RuntimeException failure) { failureHandler.accept(failure); }
        }, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    MediaNativeLifecycleSubscriberService.CycleResult pollOnce() {
        if (!ready()) throw new FeedException(
                Failure.UNAVAILABLE,
                "native lifecycle subscriber is unavailable");

        MediaNativeLifecycleWorkloadScopes.ResolvedScope checkpointRead = resolveScope(
                Operation.CHECKPOINT_READ, null);
        var checkpoint = feed.readCheckpoint(checkpointRead.scope()).value();
        return subscriber.consumeOnce(operation -> resolveScope(operation, checkpointRead.identity()).scope(),
                pageSize, checkpoint.cursor());
    }

    private MediaNativeLifecycleWorkloadScopes.ResolvedScope resolveScope(
            Operation operation, MediaNativeLifecycleWorkloadScopes.WorkloadIdentity expectedIdentity) {
        // Resolve the current token at every boundary so rotation is honored without retaining bearer text.
        MediaNativeLifecycleWorkloadScopes.ResolvedScope resolved = workloadScopes.resolve(
                tokenSource.currentToken(), workspaceId, operation);
        if (expectedIdentity != null && !expectedIdentity.equals(resolved.identity())) {
            throw new FeedException(Failure.FORBIDDEN,
                    "verified lifecycle workload identity changed during the subscriber cycle");
        }
        return resolved;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ScheduledExecutorService current = scheduler;
        if (current == null) return;
        current.shutdownNow();
        try {
            current.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
