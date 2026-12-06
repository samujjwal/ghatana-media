package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Child process that commits a lifecycle receipt and remains alive until the parent drops its acknowledgement. */
public final class MediaLifecycleProjectionCrashWorker {
    private MediaLifecycleProjectionCrashWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 7) {
            throw new IllegalArgumentException(
                    "marker, tenant, workspace, subscription, aggregate, event and fingerprint are required");
        }
        Path marker = Path.of(args[0]);
        try (PostgresqlMediaLifecycleProjectionStore store = new PostgresqlMediaLifecycleProjectionStore()) {
            var now = java.time.Instant.now();
            var scope = new Scope(new AuthenticatedPrincipal(args[1], "projection-worker", now,
                    AssuranceSource.OIDC_VERIFIED), 1L, args[2], "test-projection-effect",
                    "membership-revision-1", now, now.plusSeconds(3_600));
            var disposition = store.apply(scope, args[3], "job", args[4], 7, args[5], args[6]);
            if (disposition != com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer
                    .ProjectionDisposition.APPLIED) {
                throw new IllegalStateException("expected first apply to commit, got " + disposition);
            }
            Files.writeString(marker, "COMMITTED", StandardCharsets.UTF_8);
            while (true) Thread.sleep(60_000);
        }
    }
}
