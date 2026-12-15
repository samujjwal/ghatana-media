package com.ghatana.media.launcher;

import com.ghatana.media.production.delivery.DeliveryOperationStore;
import com.ghatana.media.production.delivery.InMemoryDeliveryOperationStore;
import com.ghatana.media.production.delivery.MediaDeliveryEngine;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.launcher.oidc.OidcTestSupport.FakeIdp;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DEV_ONLY hosted export through the real HTTP host, the real {@link MediaDeliveryEngine} and the real
 * local-directory destination. Destination-confirmed is asserted to come only from a readback receipt.
 */
class MediaDevDeliveryHttpTest {
    private static final String TENANT = "tenant-local";
    private static final String PRINCIPAL = "principal-local";
    private static final String OTHER = "principal-other";
    /** A clearly synthetic second principal used to confirm TEST attestations. */
    private static final String CONFIRMER = "test-principal-confirmer";
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final String ISSUER = "urn:ghatana:media:dev-only";
    private static final String AUDIENCE = "ghatana-media-dev";
    private static final String OIDC_ISSUER = OidcTestSupport.ISSUER;
    private static final String OIDC_AUDIENCE = OidcTestSupport.AUDIENCE;
    private static final java.time.Clock CLOCK =
            java.time.Clock.fixed(Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC);
    private static final RSAKey OIDC_SIGNING_KEY = OidcTestSupport.rsa("delivery-rights-test-rsa");
    private static final OidcConfig OIDC_CONFIG = OidcConfig.of(OIDC_ISSUER, OIDC_AUDIENCE, null);
    private static final OidcAccessTokenVerifier OIDC_VERIFIER = new OidcAccessTokenVerifier(OIDC_CONFIG,
            new OidcJwksCache(OIDC_CONFIG,
                    new FakeIdp(OidcTestSupport.jwks(OIDC_SIGNING_KEY.toPublicJWK())), CLOCK), CLOCK);
    private static final Set<String> EXPORT_PERMISSIONS = Set.of(
            "media:delivery:dev:export", "media:delivery:dev:read", "media:artifact:read", "media:artifact:create");
    private static final Set<PosixFilePermission> PRIVATE_FILE_PERMISSIONS = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String DESTINATION = MediaDevDeliveryRuntime.DESTINATION_ID;

    @Test
    void ownerGrantStopsWhenAnExactVersionReturnsDifferentDigest() {
        MediaRuntime runtime = mock(MediaRuntime.class);
        RightsConsentResolver rights = mock(RightsConsentResolver.class);
        when(rights.resolve(any())).thenAnswer(call -> {
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest query = call.getArgument(0);
            return query.scope() == Scope.EXTERNAL_DELIVERY
                    && query.purpose().equals("media.dev.delivery.export:" + DESTINATION)
                    ? new Resolution(Verdict.ADMITTED, Set.of(), List.of("test-rights"), "test-resolver")
                    : Resolution.unavailable("test-resolver");
        });
        Instant now = CLOCK.instant();
        String artifactId = "test-artifact";
        String versionId = "exact-version";
        byte[] bytes = "original".getBytes(StandardCharsets.UTF_8);
        String digest = com.ghatana.media.runtime.MediaCreationContracts.sha256(bytes);
        var source = new MediaArtifact(TENANT, PRINCIPAL, artifactId, versionId, "source.mp4", "video/mp4",
                bytes.length, digest.substring("sha256:".length()), "object", "INTERNAL",
                now, now.plusSeconds(600), Map.of());
        when(runtime.artifact(TENANT, PRINCIPAL, artifactId)).thenReturn(Optional.of(source));
        var gate = new AtomicReference<MediaDevDeliveryRuntime.ReviewGate>(
                MediaDevDeliveryHttpTest::testOnlyReviewAdmission);
        var authorization = new MediaDevDeliveryRuntime.OwnerReadAuthorization(runtime, CLOCK::instant, rights, gate);
        var request = new MediaDeliveryEngine.ExportRequest(TENANT, PRINCIPAL, "digest-rebind",
                new MediaDeliveryEngine.Artifact(TENANT, artifactId, versionId, digest, bytes), DESTINATION);
        var grant = authorization.authorize(request);
        assertThat(grant).isNotNull();
        assertThat(authorization.isCurrent(grant, now)).isTrue();

        var redirected = new MediaDeliveryEngine.ExportRequest(TENANT, PRINCIPAL, "digest-redirect",
                request.artifact(), MediaDevHttpReceiverDestination.DESTINATION_ID);
        assertThat(authorization.authorize(redirected)).isNull();

        var rebound = new MediaArtifact(TENANT, PRINCIPAL, artifactId, versionId, source.fileName(),
                source.contentType(), source.sizeBytes(), "a".repeat(64), source.objectReference(),
                source.classification(), source.createdAt(), source.expiresAt(), source.metadata());
        when(runtime.artifact(TENANT, PRINCIPAL, artifactId)).thenReturn(Optional.of(rebound));
        assertThat(authorization.isCurrent(grant, now)).isFalse();
        assertThat(authorization.authorize(request)).isNull();
    }

    @Test
    void confirmsOnlyFromReadbackReplaysDuplicatesAndConflictsOnReuse() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("export-a.bin", bytes(5_000, 1), "a");
            MediaArtifact other = fixture.upload("export-b.bin", bytes(5_000, 2), "b");

            HttpResponse<String> first = fixture.export("export-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            Map<String, Object> view = read(first.body());
            assertThat(view).containsEntry("status", "DESTINATION_CONFIRMED")
                    .containsEntry("destinationConfirmed", true).containsEntry("replayed", false)
                    .containsEntry("scope", "DEV_ONLY").containsEntry("artifactId", artifact.artifactId())
                    .containsEntry("artifactVersionId", artifact.versionId())
                    .containsEntry("acknowledgedBytes", 5_000);
            assertThat((String) view.get("destinationReceiptRef")).startsWith("dev-local-directory-receipt:");
            // The destination file holds exactly the artifact bytes (independent read).
            Path object = fixture.objectPath("export-1");
            assertThat(Files.readAllBytes(object)).isEqualTo(fixture.artifactBytes(artifact));
            assertThat(Files.getPosixFilePermissions(object)).isEqualTo(PRIVATE_FILE_PERMISSIONS);
            assertThat(fixture.destinationCalls.get()).isEqualTo(1);
            assertThat(Files.list(fixture.destinationRoot).map(p -> p.getFileName().toString()).toList())
                    .containsExactly(object.getFileName().toString());
            long modified = Files.getLastModifiedTime(object).toMillis();

            // Duplicate: replay, no second effect.
            HttpResponse<String> duplicate = fixture.export("export-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(duplicate.statusCode()).as(duplicate.body()).isEqualTo(200);
            assertThat(read(duplicate.body())).containsEntry("status", "DESTINATION_CONFIRMED")
                    .containsEntry("replayed", true)
                    .containsEntry("destinationReceiptRef", view.get("destinationReceiptRef"));
            assertThat(fixture.destinationCalls.get()).isEqualTo(1);
            assertThat(Files.getLastModifiedTime(object).toMillis()).isEqualTo(modified);

            // Conflicting reuse of the same requestId for another artifact version.
            HttpResponse<String> conflict = fixture.export("export-1", other, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
            assertThat(conflict.body()).contains("EXPORT_REQUEST_CONFLICT");
            assertThat(Files.readAllBytes(object)).isEqualTo(fixture.artifactBytes(artifact));

            HttpResponse<String> read = fixture.get("export-1", PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(read.statusCode()).isEqualTo(200);
            assertThat(read(read.body())).containsEntry("status", "DESTINATION_CONFIRMED");
        } finally {
            fixture.close();
        }
    }

    @Test
    void missingReviewAuthorityRefusesBeforeOperationInsertionOrDestinationWrite() throws Exception {
        Fixture fixture = new Fixture(null, null, true, false);
        try {
            MediaArtifact artifact = fixture.upload("review-authority-unavailable.bin", bytes(2_000, 41), "review-authority");

            HttpResponse<String> response = fixture.export("review-authority-unavailable", artifact, DESTINATION,
                    PRINCIPAL, EXPORT_PERMISSIONS);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
            assertThat(response.body()).contains("EXPORT_REVIEW_AUTHORITY_UNAVAILABLE")
                    .contains("\"establishesApproval\":false");
            assertThat(fixture.store.find(TENANT, "review-authority-unavailable")).isEmpty();
            assertThat(fixture.destinationCalls.get()).isZero();
            assertThat(Files.exists(fixture.objectPath("review-authority-unavailable"))).isFalse();
        } finally {
            fixture.close();
        }
    }

    @Test
    void confirmedReplayRemainsReadOnlyWhenReviewAuthorityIsUnavailable() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("confirmed-replay-review.bin", bytes(2_000, 42), "confirmed-replay-review");
            HttpResponse<String> first = fixture.export("confirmed-replay-review", artifact, DESTINATION,
                    PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            Map<String, Object> firstView = read(first.body());
            String receipt = (String) firstView.get("destinationReceiptRef");
            int destinationCalls = fixture.destinationCalls.get();
            Path object = fixture.objectPath("confirmed-replay-review");
            long modified = Files.getLastModifiedTime(object).toMillis();

            var reviewCalls = new java.util.concurrent.atomic.AtomicInteger();
            fixture.delivery.requireReview((tenantId, principalId, artifactId, versionId) -> {
                reviewCalls.incrementAndGet();
                throw new IllegalStateException("review authority unavailable");
            });

            HttpResponse<String> replay = fixture.export("confirmed-replay-review", artifact, DESTINATION,
                    PRINCIPAL, EXPORT_PERMISSIONS);

            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("status", "DESTINATION_CONFIRMED")
                    .containsEntry("destinationConfirmed", true).containsEntry("replayed", true)
                    .containsEntry("destinationReceiptRef", receipt);
            assertThat(reviewCalls).hasValue(0);
            assertThat(fixture.destinationCalls.get()).isEqualTo(destinationCalls);
            assertThat(Files.getLastModifiedTime(object).toMillis()).isEqualTo(modified);
            assertThat(Files.readAllBytes(object)).isEqualTo(fixture.artifactBytes(artifact));
        } finally {
            fixture.close();
        }
    }

    @Test
    void operationReadsBackAfterRestartWithoutASecondEffect() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("restart.bin", bytes(3_000, 3), "restart");
            HttpResponse<String> first = fixture.export("restart-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            String receipt = (String) read(first.body()).get("destinationReceiptRef");
            int callsBefore = fixture.destinationCalls.get();

            fixture.restart(null); // new engine, empty caches; durable ledger + directory survive
            HttpResponse<String> reopened = fixture.get("restart-1", PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
            assertThat(read(reopened.body())).containsEntry("status", "DESTINATION_CONFIRMED")
                    .containsEntry("destinationReceiptRef", receipt);
            HttpResponse<String> replay = fixture.export("restart-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("replayed", true).containsEntry("destinationReceiptRef", receipt);
            assertThat(fixture.destinationCalls.get()).isEqualTo(callsBefore);
        } finally {
            fixture.close();
        }
    }

    @Test
    void lostAckIsReconciledByReadbackWithoutRewriting() throws Exception {
        LossyDestination[] lossy = new LossyDestination[1];
        Fixture fixture = new Fixture(port -> lossy[0] = new LossyDestination(port, 1, true));
        try {
            MediaArtifact artifact = fixture.upload("lost-ack.bin", bytes(4_000, 4), "lost");
            HttpResponse<String> first = fixture.export("lost-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            // The write landed but the acknowledgement was lost: queued/sent are not confirmed.
            assertThat(first.statusCode()).as(first.body()).isEqualTo(202);
            assertThat(read(first.body())).containsEntry("status", "OUTCOME_UNKNOWN")
                    .containsEntry("destinationConfirmed", false).containsEntry("destinationReceiptRef", null);
            Path object = fixture.objectPath("lost-1");
            assertThat(Files.readAllBytes(object)).isEqualTo(fixture.artifactBytes(artifact));
            // The first POST already tried one reconcile; it had the object, but the exception path above
            // ran before it. Either way the ledger must now confirm by readback, never by re-sending.
            int writes = lossy[0].delegateWrites;
            long modified = Files.getLastModifiedTime(object).toMillis();

            HttpResponse<String> retry = fixture.export("lost-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(200);
            assertThat(read(retry.body())).containsEntry("status", "DESTINATION_CONFIRMED")
                    .containsEntry("destinationConfirmed", true).containsEntry("replayed", true);
            assertThat(lossy[0].delegateWrites).isEqualTo(writes);
            assertThat(Files.getLastModifiedTime(object).toMillis()).isEqualTo(modified);
        } finally {
            fixture.close();
        }
    }

    @Test
    void tamperedDestinationObjectIsNeverConfirmed() throws Exception {
        LossyDestination[] lossy = new LossyDestination[1];
        Fixture fixture = new Fixture(port -> lossy[0] = new LossyDestination(port, 1, true));
        try {
            MediaArtifact artifact = fixture.upload("tamper.bin", bytes(4_000, 5), "tamper");
            assertThat(fixture.export("tamper-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS).statusCode())
                    .isEqualTo(202);
            Path object = fixture.objectPath("tamper-1");
            byte[] tampered = Files.readAllBytes(object);
            tampered[17] ^= 0x01; // same size, different checksum
            Files.write(object, tampered);

            HttpResponse<String> retry = fixture.export("tamper-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(202);
            assertThat(read(retry.body())).containsEntry("status", "OUTCOME_UNKNOWN")
                    .containsEntry("destinationConfirmed", false).containsEntry("destinationReceiptRef", null);
            // Truncated objects are not confirmed either, and the adapter never overwrites the tampered file.
            Files.write(object, Arrays.copyOf(tampered, 100));
            HttpResponse<String> truncated = fixture.export("tamper-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(read(truncated.body())).containsEntry("destinationConfirmed", false);
            assertThat(Files.readAllBytes(object)).hasSize(100);
            assertThat(read(fixture.get("tamper-1", PRINCIPAL, EXPORT_PERMISSIONS).body()))
                    .containsEntry("destinationConfirmed", false);
        } finally {
            fixture.close();
        }
    }

    @Test
    void resumesMultiChunkTransferFromVerifiedOffsetAfterLostAck() throws Exception {
        LossyDestination[] lossy = new LossyDestination[1];
        // Fail (before writing) the second chunk send.
        Fixture fixture = new Fixture(port -> lossy[0] = new LossyDestination(port, 2, false));
        try {
            byte[] content = bytes(MediaDeliveryEngine.CHUNK_BYTES * 2 + 123, 6);
            MediaArtifact artifact = fixture.upload("big.bin", content, "big");
            HttpResponse<String> first = fixture.export("big-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(202);
            assertThat(read(first.body())).containsEntry("status", "OUTCOME_UNKNOWN")
                    .containsEntry("acknowledgedBytes", MediaDeliveryEngine.CHUNK_BYTES);
            assertThat(Files.exists(fixture.objectPath("big-1"))).isFalse();

            HttpResponse<String> retry = fixture.export("big-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(200);
            assertThat(read(retry.body())).containsEntry("status", "DESTINATION_CONFIRMED");
            assertThat(Files.readAllBytes(fixture.objectPath("big-1"))).isEqualTo(content);
            // Offsets sent: 0, 1 MiB (failed), 1 MiB, 2 MiB: chunk 0 was not resent.
            assertThat(lossy[0].offsets).containsExactly(0, MediaDeliveryEngine.CHUNK_BYTES,
                    MediaDeliveryEngine.CHUNK_BYTES, MediaDeliveryEngine.CHUNK_BYTES * 2);
        } finally {
            fixture.close();
        }
    }

    @Test
    void preexistingDestinationObjectIsVerifiedNeverBlindlyTrusted() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("seed.bin", bytes(2_000, 7), "seed");
            byte[] content = fixture.artifactBytes(artifact);
            // A write that landed before any ledger record (crash window): byte-identical object.
            writeWithPermissions(fixture.objectPath("seed-ok"), content, PRIVATE_FILE_PERMISSIONS);
            HttpResponse<String> confirmed = fixture.export("seed-ok", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(201);
            assertThat(read(confirmed.body())).containsEntry("destinationConfirmed", true);

            // A foreign object with the same size is refused: not overwritten, not confirmed.
            byte[] foreign = bytes(2_000, 99);
            writeWithPermissions(fixture.objectPath("seed-bad"), foreign, PRIVATE_FILE_PERMISSIONS);
            HttpResponse<String> refused = fixture.export("seed-bad", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(202);
            assertThat(read(refused.body())).containsEntry("destinationConfirmed", false);
            assertThat(Files.readAllBytes(fixture.objectPath("seed-bad"))).isEqualTo(foreign);
        } finally {
            fixture.close();
        }
    }

    @Test
    void refusesPermissivePreexistingObjectBeforeMutationWithUnavailableStatus() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("private.bin", bytes(2_000, 17), "private");
            Path object = fixture.objectPath("private-1");
            byte[] existing = bytes(2_000, 31);
            Set<PosixFilePermission> permissive = Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ);
            writeWithPermissions(object, existing, permissive);

            HttpResponse<String> response = fixture.export("private-1", artifact, DESTINATION,
                    PRINCIPAL, EXPORT_PERMISSIONS);

            assertThat(response.statusCode()).isEqualTo(202);
            assertThat(read(response.body())).containsEntry("status", "UNAVAILABLE")
                    .containsEntry("destinationConfirmed", false);
            assertThat(Files.readAllBytes(object)).containsExactly(existing);
            assertThat(Files.getPosixFilePermissions(object)).isEqualTo(permissive);
        } finally {
            fixture.close();
        }
    }

    private static void writeWithPermissions(Path path, byte[] content, Set<PosixFilePermission> permissions)
            throws Exception {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(permissions));
        Files.write(path, content);
    }

    @Test
    void symbolicLinkAtTheObjectPathIsRefusedAndTargetUntouched() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("link.bin", bytes(1_000, 8), "link");
            Path outside = Files.createTempFile("media-dev-delivery-outside-", ".bin");
            Files.write(outside, new byte[] {1, 2, 3});
            Files.createSymbolicLink(fixture.objectPath("link-1"), outside);
            HttpResponse<String> response = fixture.export("link-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(response.statusCode()).isEqualTo(202);
            assertThat(read(response.body())).containsEntry("destinationConfirmed", false);
            assertThat(Files.readAllBytes(outside)).containsExactly(1, 2, 3);
        } finally {
            fixture.close();
        }
    }

    @Test
    void deniesWrongPrincipalMissingPermissionsUnknownDestinationAndMalformedRequests() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            MediaArtifact artifact = fixture.upload("deny.bin", bytes(1_500, 9), "deny");
            assertThat(fixture.export("deny-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS).statusCode())
                    .isEqualTo(201);

            // Wrong principal cannot export the owner's artifact or read the owner's operation.
            HttpResponse<String> foreignExport = fixture.export("deny-2", artifact, DESTINATION, OTHER, EXPORT_PERMISSIONS);
            assertThat(foreignExport.statusCode()).isEqualTo(404);
            assertThat(foreignExport.body()).contains("ARTIFACT_VERSION_NOT_FOUND");
            assertThat(fixture.get("deny-1", OTHER, EXPORT_PERMISSIONS).statusCode()).isEqualTo(404);
            assertThat(Files.exists(fixture.objectPath("deny-2"))).isFalse();

            // Missing delivery or artifact permission.
            assertThat(fixture.export("deny-3", artifact, DESTINATION, PRINCIPAL,
                    Set.of("media:artifact:read")).statusCode()).isEqualTo(403);
            assertThat(fixture.export("deny-3", artifact, DESTINATION, PRINCIPAL,
                    Set.of("media:delivery:dev:export")).statusCode()).isEqualTo(403);
            assertThat(fixture.get("deny-1", PRINCIPAL, Set.of("media:artifact:read")).statusCode()).isEqualTo(403);

            // Unknown destination: typed 404 and no durable operation.
            HttpResponse<String> unknown = fixture.export("deny-4", artifact, "elsewhere", PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(unknown.statusCode()).isEqualTo(404);
            assertThat(unknown.body()).contains("DESTINATION_NOT_FOUND");
            assertThat(fixture.get("deny-4", PRINCIPAL, EXPORT_PERMISSIONS).statusCode()).isEqualTo(404);
            HttpResponse<String> traversal = fixture.export("deny-5", artifact, "../../etc", PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(traversal.statusCode()).isEqualTo(404);

            // Same stored artifact and digest, but a different opaque version ID: exact-version lookup refuses it.
            MediaArtifact fake = artifact;
            String wrongVersionId = MediaArtifact.issueVersionId();
            assertThat(wrongVersionId).isNotEqualTo(fake.versionId());
            HttpResponse<String> wrongVersion = fixture.send("POST", "/dev/v1/exports", JSON.writeValueAsString(Map.of(
                    "requestId", "deny-6", "artifactId", fake.artifactId(),
                    "artifactVersionId", wrongVersionId, "destinationId", DESTINATION)),
                    PRINCIPAL, EXPORT_PERMISSIONS);
            assertThat(wrongVersion.statusCode()).isEqualTo(404);

            // Malformed bodies and methods.
            assertThat(fixture.send("POST", "/dev/v1/exports", "{\"requestId\":\"x\"}", PRINCIPAL,
                    EXPORT_PERMISSIONS).statusCode()).isEqualTo(400);
            assertThat(fixture.send("POST", "/dev/v1/exports", JSON.writeValueAsString(Map.of(
                    "requestId", " bad ", "artifactId", artifact.artifactId(),
                    "artifactVersionId", artifact.versionId(), "destinationId", DESTINATION)),
                    PRINCIPAL, EXPORT_PERMISSIONS).statusCode()).isEqualTo(400);
            // An unmapped method/path is denied fail-closed by the security filter's route permission map.
            assertThat(fixture.send("GET", "/dev/v1/exports", null, PRINCIPAL, EXPORT_PERMISSIONS).statusCode())
                    .isIn(403, 405);
            assertThat(fixture.get("no-such-export", PRINCIPAL, EXPORT_PERMISSIONS).statusCode()).isEqualTo(404);
        } finally {
            fixture.close();
        }
    }

    @Test
    void absentOrInvalidDestinationConfigurationIsTypedUnavailableOrRejected() throws Exception {
        Path root = Files.createTempDirectory("media-dev-delivery-unavailable-");
        MediaRuntime runtime = Fixture.runtime(root);
        try {
            Map<String, String> base = Map.of("MEDIA_DELIVERY_DEV_ENABLED", "true",
                    "MEDIA_RUNTIME_ENVIRONMENT", "dev", "MEDIA_DEV_IDENTITY_ENABLED", "true");
            assertThat(MediaDevDeliveryRuntime.compose(Map.of(), runtime, null)).isNull();
            MediaDevDeliveryRuntime unconfigured = MediaDevDeliveryRuntime.compose(base, runtime, null);
            assertThat(unconfigured.available()).isFalse();
            Map<String, String> oidcOnly = Map.of("MEDIA_DELIVERY_DEV_ENABLED", "true",
                    "MEDIA_RUNTIME_ENVIRONMENT", "dev", "MEDIA_DEV_IDENTITY_ENABLED", "false",
                    OidcConfig.REQUIRED, "true", OidcConfig.ISSUER, OIDC_ISSUER,
                    OidcConfig.AUDIENCE, OIDC_AUDIENCE);
            MediaDevDeliveryRuntime oidcUnconfigured = MediaDevDeliveryRuntime.compose(oidcOnly, runtime, null);
            assertThat(oidcUnconfigured.available()).isFalse();
            assertThatThrownBy(() -> MediaDevDeliveryRuntime.compose(Map.of(
                    "MEDIA_DELIVERY_DEV_ENABLED", "true", "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                    "MEDIA_DEV_IDENTITY_ENABLED", "false", OidcConfig.REQUIRED, "true"), runtime, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("complete OIDC configuration");
            assertThatThrownBy(() -> MediaDevDeliveryRuntime.compose(Map.of(
                    "MEDIA_DELIVERY_DEV_ENABLED", "true", "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                    "MEDIA_DEV_IDENTITY_ENABLED", "false", OidcConfig.REQUIRED, "false",
                    OidcConfig.ISSUER, OIDC_ISSUER, OidcConfig.AUDIENCE, OIDC_AUDIENCE), runtime, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("complete OIDC configuration");
            assertThatThrownBy(() -> MediaDevDeliveryRuntime.compose(Map.of(
                    "MEDIA_DELIVERY_DEV_ENABLED", "true", "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                    "MEDIA_DEV_IDENTITY_ENABLED", "true", OidcConfig.REQUIRED, "true",
                    OidcConfig.ISSUER, OIDC_ISSUER, OidcConfig.AUDIENCE, OIDC_AUDIENCE), runtime, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> MediaDevDeliveryRuntime.compose(Map.of("MEDIA_DELIVERY_DEV_ENABLED", "true",
                    "MEDIA_RUNTIME_ENVIRONMENT", "prod", "MEDIA_DEV_IDENTITY_ENABLED", "true"), runtime, null))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String bad : List.of("relative/dir", root + "/../escape", root + "/missing", " " + root)) {
                assertThatThrownBy(() -> MediaDevLocalDirectoryDestination.confineRoot(bad))
                        .as(bad).isInstanceOf(IllegalArgumentException.class);
            }
            Path file = Files.createTempFile(root, "not-a-dir", ".tmp");
            assertThatThrownBy(() -> MediaDevLocalDirectoryDestination.confineRoot(file.toString()))
                    .isInstanceOf(IllegalArgumentException.class);

            // Through HTTP: enabled but unconfigured is a typed 503, never a success.
            Fixture fixture = new Fixture(null, unconfigured);
            try {
                MediaArtifact artifact = fixture.upload("none.bin", bytes(100, 10), "none");
                HttpResponse<String> response = fixture.export("none-1", artifact, DESTINATION, PRINCIPAL, EXPORT_PERMISSIONS);
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(response.body()).contains("DELIVERY_DESTINATION_UNAVAILABLE");
                assertThat(fixture.get("none-1", PRINCIPAL, EXPORT_PERMISSIONS).statusCode()).isEqualTo(503);
            } finally {
                fixture.close();
            }
        } finally {
            runtime.close();
        }
    }

    private static final Set<String> RIGHTS_PERMISSIONS = Set.of(
            "media:project:dev:read", "media:project:dev:write", "media:artifact:read", "media:artifact:create",
            "media:delivery:dev:export", "media:delivery:dev:read");

    private static String attestBody(MediaArtifact artifact, String scopes) {
        return "{\"artifactId\":\"" + artifact.artifactId() + "\",\"artifactVersionId\":\"" + artifact.versionId()
                + "\",\"statementKind\":\"MEDIA_RIGHTS\",\"scopes\":" + scopes
                + ",\"basis\":\"TEST statement for a synthetic fixture\"}";
    }

    @Test
    void deliveryNeedsAConfirmedAttestationFromADifferentPrincipalAndStopsAfterRevocation() throws Exception {
        Fixture fixture = new Fixture(null);
        fixture.autoGrantDelivery = false;
        try {
            MediaArtifact artifact = fixture.upload("rights.bin", bytes(2_000, 21), "rights");
            // No statement at all: refused, nothing written.
            HttpResponse<String> none = fixture.export("rights-none", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(none.statusCode()).as(none.body()).isEqualTo(403);
            assertThat(none.body()).contains("EXPORT_RIGHTS_NOT_ADMITTED").contains("NO_ATTESTATION");
            assertThat(fixture.destinationCalls.get()).isZero();

            // A DEV_ONLY identity cannot make a human rights declaration, even when it
            // supplies a body field that tries to name another attester.
            HttpResponse<String> spoofed = fixture.send("POST", "/dev/v1/rights/attestations",
                    attestBody(artifact, "[\"EXTERNAL_DELIVERY\"]").replace("{", "{\"attestingPrincipalId\":\"someone-else\","),
                    PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(spoofed.statusCode()).as(spoofed.body()).isEqualTo(403);
            assertThat(spoofed.body()).contains("HUMAN_ATTESTER_REQUIRED");
            var created = fixture.rights.attest(TENANT, PRINCIPAL, new MediaDevRightsRuntime.Statement(
                    artifact.artifactId(), artifact.versionId(), StatementKind.MEDIA_RIGHTS,
                    Set.of(Scope.PROCESSING, Scope.EXTERNAL_DELIVERY),
                    "TEST statement for a synthetic fixture", null, null, null));
            String id = created.attestation().attestationId();
            Map<String, Object> attestation = read(fixture.send("GET", "/dev/v1/rights/attestations/" + id,
                    null, PRINCIPAL, RIGHTS_PERMISSIONS).body());
            assertThat(attestation).containsEntry("attestingPrincipalId", PRINCIPAL)
                    .containsEntry("status", "PENDING_CONFIRMATION").containsEntry("establishesApproval", false)
                    .containsEntry("artifactVersionId", artifact.versionId())
                    .containsEntry("contentSha256", artifact.sha256());

            // Unconfirmed: still refused. Self-confirmation: refused.
            HttpResponse<String> pending = fixture.export("rights-pending", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(pending.statusCode()).isEqualTo(403);
            assertThat(pending.body()).contains("NOT_CONFIRMED");
            HttpResponse<String> self = fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/confirm", "{}",
                    PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(self.statusCode()).as(self.body()).isEqualTo(403);
            assertThat(self.body()).contains("SELF_CONFIRMATION_REFUSED");
            assertThat(fixture.export("rights-self", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS).statusCode())
                    .isEqualTo(403);

            // A different principal cannot list the owner's artifact, but can read and confirm the statement by id.
            assertThat(fixture.send("GET", "/dev/v1/rights/artifacts/" + artifact.artifactId() + "/versions/"
                    + artifact.versionId() + "/attestations", null, CONFIRMER, RIGHTS_PERMISSIONS).statusCode())
                    .isEqualTo(404);
            assertThat(read(fixture.send("GET", "/dev/v1/rights/attestations/" + id, null, CONFIRMER,
                    RIGHTS_PERMISSIONS).body())).containsEntry("status", "PENDING_CONFIRMATION");
            HttpResponse<String> confirmed = fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/confirm",
                    "{\"note\":\"TEST reviewer checked the statement\"}", CONFIRMER, RIGHTS_PERMISSIONS);
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
            Map<String, Object> confirmedView = read(confirmed.body());
            assertThat(confirmedView).containsEntry("status", "CONFIRMED");
            assertThat(map(confirmedView.get("confirmation"))).containsEntry("confirmingPrincipalId", CONFIRMER);
            assertThat(fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/confirm", "{}", "test-principal-third",
                    RIGHTS_PERMISSIONS).statusCode()).isEqualTo(409);

            HttpResponse<String> listed = fixture.send("GET", "/dev/v1/rights/artifacts/" + artifact.artifactId()
                    + "/versions/" + artifact.versionId() + "/attestations", null, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
            Map<String, Object> listing = read(listed.body());
            assertThat(map(map(listing.get("admission")).get("EXTERNAL_DELIVERY")))
                    .containsEntry("verdict", "ADMITTED");
            assertThat(map(map(listing.get("admission")).get("VOICE_OR_LIKENESS_USE")))
                    .containsEntry("verdict", "DENIED");

            HttpResponse<String> exported = fixture.export("rights-ok", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(exported.statusCode()).as(exported.body()).isEqualTo(201);

            // Revocation (by the confirmer here) ends admission for new exports.
            HttpResponse<String> revoked = fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/revoke",
                    "{\"reason\":\"TEST: confirmer withdrew the confirmation\"}", CONFIRMER, RIGHTS_PERMISSIONS);
            assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(200);
            assertThat(map(read(revoked.body()).get("revocation")))
                    .containsEntry("revokedByPrincipalId", CONFIRMER);
            HttpResponse<String> after = fixture.export("rights-after", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(after.statusCode()).as(after.body()).isEqualTo(403);
            assertThat(after.body()).contains("EXPORT_RIGHTS_NOT_ADMITTED").contains("\"REVOKED\"");
            assertThat(fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/revoke", "{\"reason\":\"again\"}",
                    PRINCIPAL, RIGHTS_PERMISSIONS).statusCode()).isEqualTo(409);
            assertThat(fixture.send("POST", "/dev/v1/rights/attestations/" + id + "/revoke", "{\"reason\":\"x\"}",
                    "test-principal-stranger", RIGHTS_PERMISSIONS).statusCode()).isEqualTo(403);
            assertThat(fixture.destinationCalls.get()).isEqualTo(1);
        } finally {
            fixture.close();
        }
    }

    @Test
    void deliveryFailsClosedWhenNoRightsAuthorityIsConfigured() throws Exception {
        Fixture fixture = new Fixture(null, null, false);
        try {
            MediaArtifact artifact = fixture.upload("closed.bin", bytes(1_000, 22), "closed");
            HttpResponse<String> response = fixture.export("closed-1", artifact, DESTINATION, PRINCIPAL, RIGHTS_PERMISSIONS);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.body()).contains("EXPORT_RIGHTS_AUTHORITY_UNAVAILABLE");
            assertThat(fixture.destinationCalls.get()).isZero();
        } finally {
            fixture.close();
        }
    }

    @Test
    void humanAttestationsRequireVerifiedExplorerClientAndRejectOtherClients() throws Exception {
        Fixture fixture = new Fixture(null);
        fixture.autoGrantDelivery = false;
        try {
            String subject = "human-browser-user";
            String oidcPrincipal = MediaVerifiedIdentityContracts.oidcPrincipalId(OIDC_ISSUER, subject);
            MediaArtifact artifact = fixture.uploadOwnedBy(oidcPrincipal, "human-rights.bin", bytes(1_000, 23), "human-rights");
            String path = "/dev/v1/rights/attestations";
            String body = attestBody(artifact, "[\"PROCESSING\"]");

            HttpResponse<String> ingesterClient = fixture.sendOidc("POST", path, body, "licensed-source-ingester-sub",
                    RIGHTS_PERMISSIONS, "media-licensed-source-ingester");
            assertThat(ingesterClient.statusCode()).as(ingesterClient.body()).isEqualTo(403);
            assertThat(ingesterClient.body()).contains("HUMAN_ATTESTER_REQUIRED");
            assertThat(fixture.rights.listForVersion(TENANT, oidcPrincipal, artifact.artifactId(), artifact.versionId())
                    .attestations()).isEmpty();

            HttpResponse<String> otherClient = fixture.sendOidc("POST", path, body, subject,
                    RIGHTS_PERMISSIONS, "another-public-client", "ghatana-media-explorer");
            assertThat(otherClient.statusCode()).as(otherClient.body()).isEqualTo(403);
            assertThat(otherClient.body()).contains("HUMAN_ATTESTER_REQUIRED");
            assertThat(fixture.rights.listForVersion(TENANT, oidcPrincipal, artifact.artifactId(), artifact.versionId())
                    .attestations()).isEmpty();

            HttpResponse<String> created = fixture.sendOidc("POST", path, body, subject,
                    RIGHTS_PERMISSIONS, "ghatana-media-explorer");
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            assertThat(read(created.body())).containsEntry("attestingPrincipalId", oidcPrincipal)
                    .containsEntry("artifactVersionId", artifact.versionId());
        } finally {
            fixture.close();
        }
    }

    @Test
    void licenseRegistrarRevokesOnlyItsOwnVerifiedLicenseRecords() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            String registrarSubject = "license-registrar-workload";
            VerifiedIdentity registrar = new VerifiedIdentity(ISSUER, registrarSubject, TENANT, CLOCK.instant(),
                    AssuranceSource.OIDC_VERIFIED);
            MediaDevRightsRuntime rights = new MediaDevRightsRuntime(fixture.runtime, fixture.rightsStore, CLOCK,
                    MediaDevVerifiedLicenseCatalog.load(Map.of()), registrarSubject);

            MediaArtifact humanArtifact = fixture.upload("human-rights.bin", bytes(200, 71), "human-rights");
            var human = fixture.rights.attest(TENANT, PRINCIPAL, new MediaDevRightsRuntime.Statement(
                    humanArtifact.artifactId(), humanArtifact.versionId(), StatementKind.MEDIA_RIGHTS,
                    Set.of(Scope.PROCESSING), "TEST human declaration", null, null, null));
            var humanId = human.attestation().attestationId();
            assertThatThrownBy(() -> rights.revokeLicense(registrar, humanId, "TEST: not a license"))
                    .isInstanceOfSatisfying(MediaDevRightsRuntime.LicenseRegistrationException.class,
                            failure -> assertThat(failure.code()).isEqualTo(
                                    MediaDevRightsRuntime.LicenseRegistrationCode.LICENSE_RECORD_NOT_FOUND));

            VerifiedIdentity otherRegistrar = new VerifiedIdentity(ISSUER, "other-license-registrar", TENANT,
                    CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);
            assertThatThrownBy(() -> rights.revokeLicense(otherRegistrar, humanId, "TEST: wrong workload"))
                    .isInstanceOfSatisfying(MediaDevRightsRuntime.LicenseRegistrationException.class,
                            failure -> assertThat(failure.code()).isEqualTo(
                                    MediaDevRightsRuntime.LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR));

            String artifactId = "catalog-artifact";
            String versionId = MediaArtifact.issueVersionId();
            String digest = "7".repeat(64);
            VerifiedLicenseProvenance provenance = new VerifiedLicenseProvenance("fixture-licensed-asset", "v1",
                    "artifact-owner-from-store", "workspace-from-store", "Public Source Owner", "Public Publisher",
                    "CC-BY-3.0", "3.0", "https://example.test/asset", "a".repeat(64),
                    Set.of("b".repeat(64)), "c".repeat(64), digest, "evidence:fixture/license-and-modifications",
                    "d".repeat(64), "Attribution: Public Publisher", Set.of("audio.restore"));
            VerifiedLicenseRegistration registration = new VerifiedLicenseRegistration(artifactId, versionId, digest,
                    CLOCK.instant().plusSeconds(600), provenance);
            var registered = new MediaRightsConsentAuthority(fixture.rightsStore, CLOCK)
                    .registerVerifiedLicense(registrar.toAuthenticatedPrincipal(), registration);
            String id = registered.record().attestation().attestationId();
            var revoked = rights.revokeLicense(registrar, id, "TEST: public license registration withdrawn");
            assertThat(revoked.revocation().revokedByPrincipalId()).isEqualTo(registrar.principalId());
            assertThat(new MediaRightsConsentAuthority(fixture.rightsStore, CLOCK).resolve(
                    new com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest(
                            TENANT, artifactId, versionId, digest, Scope.PROCESSING, "audio.restore")).verdict())
                    .isEqualTo(Verdict.REVOKED);
        } finally {
            fixture.close();
        }
    }

    @Test
    void verifiedLicenseReadbackIsVisibleOnlyToExactArtifactOwnerOrRegistrar() throws Exception {
        Fixture fixture = new Fixture(null);
        try {
            String registrarSubject = "license-registrar-readback-workload";
            VerifiedIdentity registrar = new VerifiedIdentity(ISSUER, registrarSubject, TENANT, CLOCK.instant(),
                    AssuranceSource.OIDC_VERIFIED);
            MediaDevRightsRuntime rights = new MediaDevRightsRuntime(fixture.runtime, fixture.rightsStore, CLOCK,
                    MediaDevVerifiedLicenseCatalog.load(Map.of()), registrarSubject);
            MediaArtifact artifact = fixture.upload("licensed-owner-only.bin", bytes(320, 18), "licensed-owner-only");
            VerifiedLicenseProvenance provenance = new VerifiedLicenseProvenance("fixture-private-readback", "v1",
                    artifact.principalId(), "workspace-from-exact-artifact", "Fixture Source Owner", "Fixture Publisher",
                    "CC0-1.0", "1.0", "https://example.test/asset", "a".repeat(64), Set.of("b".repeat(64)),
                    "c".repeat(64), artifact.sha256(), "evidence:fixture/license", "d".repeat(64), "",
                    Set.of("audio.restore"));
            var registered = new MediaRightsConsentAuthority(fixture.rightsStore, CLOCK).registerVerifiedLicense(
                    registrar.toAuthenticatedPrincipal(), new VerifiedLicenseRegistration(artifact.artifactId(),
                            artifact.versionId(), artifact.sha256(), CLOCK.instant().plusSeconds(600), provenance));
            String attestationId = registered.record().attestation().attestationId();

            assertThat(rights.find(TENANT, artifact.principalId(), attestationId)).isPresent();
            assertThat(rights.find(TENANT, registrar.principalId(), attestationId)).isPresent();
            assertThat(rights.find(TENANT, "same-tenant-unrelated-principal", attestationId)).isEmpty();
        } finally {
            fixture.close();
        }
    }

    // ---- fixtures ----

    private static byte[] bytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** Fails the Nth send. If {@code writeBeforeFailing}, the bytes land first (a lost acknowledgement). */
    private static final class LossyDestination implements MediaDeliveryEngine.FencedDestinationPort {
        private final MediaDeliveryEngine.FencedDestinationPort delegate;
        private final int failingCall;
        private final boolean writeBeforeFailing;
        final List<Integer> offsets = new ArrayList<>();
        int delegateWrites;
        private int calls;

        LossyDestination(MediaDeliveryEngine.FencedDestinationPort delegate, int failingCall, boolean writeBeforeFailing) {
            this.delegate = delegate; this.failingCall = failingCall; this.writeBeforeFailing = writeBeforeFailing;
        }

        @Override public void preflight(MediaDeliveryEngine.ExportRequest request) { delegate.preflight(request); }

        @Override public MediaDeliveryEngine.FencedChunkReceipt sendChunk(
                MediaDeliveryEngine.ExportRequest request, int offset, byte[] chunk, String chunkDigest,
                MediaDeliveryEngine.TransferAuthorization authorization,
                DeliveryOperationStore.DispatchClaim claim) {
            offsets.add(offset);
            calls++;
            boolean fail = calls == failingCall;
            if (fail && !writeBeforeFailing) throw new IllegalStateException("simulated lost acknowledgement");
            var receipt = delegate.sendChunk(request, offset, chunk, chunkDigest, authorization, claim);
            delegateWrites++;
            if (fail) throw new IllegalStateException("simulated lost acknowledgement after durable write");
            return receipt;
        }

        @Override public MediaDeliveryEngine.FencedReconciliation reconcile(
                MediaDeliveryEngine.ExportRequest request, DeliveryOperationStore.DispatchClaim claim) {
            return delegate.reconcile(request, claim);
        }
    }

    /** In-memory ledger that declares claim support; it is a deterministic test double, not durable evidence. */
    private static final class ClaimingStore implements DeliveryOperationStore {
        private final InMemoryDeliveryOperationStore delegate = new InMemoryDeliveryOperationStore();
        @Override public boolean supportsDurableDispatchClaims() { return true; }
        @Override public Optional<Operation> find(String tenantId, String requestId) { return delegate.find(tenantId, requestId); }
        @Override public boolean insertIfAbsent(Operation operation) { return delegate.insertIfAbsent(operation); }
        @Override public boolean update(Operation operation) { return delegate.update(operation); }
        @Override public Optional<DispatchClaim> acquireDispatchClaim(Operation operation, String ownerId, Duration lease) {
            return delegate.acquireDispatchClaim(operation, ownerId, lease);
        }
        @Override public Optional<DispatchClaim> renewDispatchClaim(DispatchClaim claim, Duration lease) {
            return delegate.renewDispatchClaim(claim, lease);
        }
        @Override public boolean isDispatchClaimCurrent(DispatchClaim claim) { return delegate.isDispatchClaimCurrent(claim); }
        @Override public boolean releaseDispatchClaim(DispatchClaim claim) { return delegate.releaseDispatchClaim(claim); }
        @Override public boolean update(Operation operation, DispatchClaim claim) { return delegate.update(operation, claim); }
    }

    /** Synthetic fixture admission only; this gate never represents human approval. */
    private static MediaDevReviewRuntime.DeliveryAdmission testOnlyReviewAdmission(
            String tenantId, String principalId, String artifactId, String versionId) {
        assertThat(tenantId).isEqualTo(TENANT);
        assertThat(principalId).isEqualTo(PRINCIPAL);
        assertThat(artifactId).isNotBlank();
        assertThat(versionId).isNotBlank();
        return new MediaDevReviewRuntime.DeliveryAdmission(true, "TEST_ONLY_SYNTHETIC_REVIEW_GATE",
                "Synthetic test fixture gate; does not establish approval", null);
    }

    private static final class Fixture {
        final Path destinationRoot;
        final MediaRuntime runtime;
        final ClaimingStore store = new ClaimingStore();
        /** Real rights authority logic over the in-memory TEST store; fixtures state rights through it, never bypass it. */
        final com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore rightsStore =
                new com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore();
        MediaDevRightsRuntime rights;
        boolean rightsConfigured = true;
        boolean reviewAuthorityConfigured = true;
        boolean autoGrantDelivery = true;
        final java.util.concurrent.atomic.AtomicInteger destinationCalls = new java.util.concurrent.atomic.AtomicInteger();
        MediaDevDeliveryRuntime delivery;
        HttpServer server;

        Fixture(UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> wrapper) throws Exception {
            this(wrapper, null);
        }

        Fixture(UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> wrapper,
                MediaDevDeliveryRuntime preset) throws Exception {
            this(wrapper, preset, true);
        }

        Fixture(UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> wrapper,
                MediaDevDeliveryRuntime preset, boolean rightsConfigured) throws Exception {
            this(wrapper, preset, rightsConfigured, true);
        }

        Fixture(UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> wrapper,
                MediaDevDeliveryRuntime preset, boolean rightsConfigured, boolean reviewAuthorityConfigured)
                throws Exception {
            this.rightsConfigured = rightsConfigured;
            this.reviewAuthorityConfigured = reviewAuthorityConfigured;
            Path root = Files.createTempDirectory("media-dev-delivery-http-");
            this.destinationRoot = Files.createDirectory(root.resolve("destination")).toRealPath();
            this.runtime = runtime(Files.createDirectory(root.resolve("artifacts")));
            this.rights = new MediaDevRightsRuntime(runtime, rightsStore, CLOCK);
            if (preset != null) {
                this.delivery = preset;
                configureReviewGate(this.delivery);
                start();
            } else {
                restart(wrapper);
            }
        }

        void restart(UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> wrapper) throws Exception {
            if (server != null) server.stop(0);
            UnaryOperator<MediaDeliveryEngine.FencedDestinationPort> counting = port -> {
                MediaDeliveryEngine.FencedDestinationPort inner = wrapper == null ? port : wrapper.apply(port);
                return new MediaDeliveryEngine.FencedDestinationPort() {
                    @Override public void preflight(MediaDeliveryEngine.ExportRequest request) {
                        inner.preflight(request);
                    }
                    @Override public MediaDeliveryEngine.FencedChunkReceipt sendChunk(
                            MediaDeliveryEngine.ExportRequest request, int offset, byte[] chunk, String digest,
                            MediaDeliveryEngine.TransferAuthorization authorization,
                            DeliveryOperationStore.DispatchClaim claim) {
                        destinationCalls.incrementAndGet();
                        return inner.sendChunk(request, offset, chunk, digest, authorization, claim);
                    }
                    @Override public MediaDeliveryEngine.FencedReconciliation reconcile(
                            MediaDeliveryEngine.ExportRequest request, DeliveryOperationStore.DispatchClaim claim) {
                        return inner.reconcile(request, claim);
                    }
                };
            };
            delivery = new MediaDevDeliveryRuntime(runtime, store, destinationRoot, Instant::now,
                    rightsConfigured ? rights.resolver() : null, counting);
            configureReviewGate(delivery);
            start();
        }

        private void configureReviewGate(MediaDevDeliveryRuntime target) {
            if (reviewAuthorityConfigured) target.requireReview(MediaDevDeliveryHttpTest::testOnlyReviewAdmission);
        }

        private void start() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, null).withDevDelivery(delivery).withDevRights(rights);
            server.createContext("/", new MediaSecurityFilter(handler, "dev", Map.of(
                    "MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", SECRET,
                    OidcConfig.ISSUER, OIDC_ISSUER, OidcConfig.AUDIENCE, OIDC_AUDIENCE,
                    OidcConfig.TENANT_CLAIM, "tenant_id", OidcConfig.PERMISSION_CLAIMS, "realm_access.roles"),
                    CLOCK, OIDC_VERIFIER));
            server.start();
        }

        void close() { server.stop(0); runtime.close(); }

        Path objectPath(String requestId) {
            return destinationRoot.resolve(MediaDevLocalDirectoryDestination.objectName(TENANT, PRINCIPAL, requestId) + ".bin");
        }

        MediaArtifact upload(String name, byte[] content, String key) throws Exception {
            return uploadOwnedBy(PRINCIPAL, name, content, key);
        }

        MediaArtifact uploadOwnedBy(String principal, String name, byte[] content, String key) throws Exception {
            String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
            var session = runtime.beginUpload(new UploadRequest(TENANT, principal, name, "application/octet-stream",
                    content.length, digest, "INTERNAL", Duration.ofMinutes(30), Map.of()), key);
            int chunk = runtime.config().maximumChunkBytes();
            for (int offset = 0, index = 0; offset < content.length; offset += chunk, index++) {
                runtime.appendChunk(TENANT, principal, session.uploadId(), index,
                        Arrays.copyOfRange(content, offset, Math.min(content.length, offset + chunk)));
            }
            MediaArtifact artifact = runtime.completeUpload(TENANT, principal, session.uploadId());
            if (autoGrantDelivery && PRINCIPAL.equals(principal)) grantDelivery(artifact);
            return artifact;
        }

        /** TEST principals: the uploader states EXTERNAL_DELIVERY rights and a different TEST principal confirms. */
        void grantDelivery(MediaArtifact artifact) {
            var attested = rights.attest(TENANT, PRINCIPAL, new MediaDevRightsRuntime.Statement(
                    artifact.artifactId(), artifact.versionId(),
                    com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind.MEDIA_RIGHTS,
                    Set.of(com.ghatana.media.runtime.MediaRightsConsentContracts.Scope.EXTERNAL_DELIVERY),
                    "TEST fixture statement of rights for a synthetic file", null, null, null));
            rights.confirm(TENANT, CONFIRMER, attested.attestation().attestationId(), "TEST fixture confirmation");
        }

        byte[] artifactBytes(MediaArtifact artifact) throws Exception {
            var out = new java.io.ByteArrayOutputStream();
            runtime.copyArtifactContent(TENANT, PRINCIPAL, artifact.artifactId(), artifact.version(), out, 16 * 1024 * 1024)
                    .orElseThrow();
            return out.toByteArray();
        }

        HttpResponse<String> export(String requestId, MediaArtifact artifact, String destination,
                                    String principal, Set<String> permissions) throws Exception {
            return send("POST", "/dev/v1/exports", JSON.writeValueAsString(Map.of("requestId", requestId,
                    "artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                    "destinationId", destination)), principal, permissions);
        }

        HttpResponse<String> get(String requestId, String principal, Set<String> permissions) throws Exception {
            return send("GET", "/dev/v1/exports/" + requestId, null, principal, permissions);
        }

        HttpResponse<String> send(String method, String path, String body, String principal,
                                  Set<String> permissions) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                    .header("Authorization", "Bearer " + token(principal, permissions))
                    .header("X-Tenant-Id", TENANT);
            if (body != null) request.header("Content-Type", "application/json");
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        HttpResponse<String> sendOidc(String method, String path, String body, String subject,
                                      Set<String> permissions, String authorizedParty) throws Exception {
            return sendOidc(method, path, body, subject, permissions, authorizedParty, null);
        }

        HttpResponse<String> sendOidc(String method, String path, String body, String subject,
                                      Set<String> permissions, String authorizedParty,
                                      String forgedAuthorizedPartyHeader) throws Exception {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(OIDC_ISSUER)
                    .audience(OIDC_AUDIENCE)
                    .subject(subject)
                    .issueTime(Date.from(CLOCK.instant()))
                    .expirationTime(Date.from(CLOCK.instant().plusSeconds(300)))
                    .claim("typ", "Bearer")
                    .claim("tenant_id", TENANT)
                    .claim("azp", authorizedParty)
                    .claim("realm_access", Map.of("roles", permissions.stream().sorted().toList()))
                    .build();
            String bearer = OidcTestSupport.signRs256(OIDC_SIGNING_KEY, claims);
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                    .header("Authorization", "Bearer " + bearer)
                    .header("X-Tenant-Id", TENANT);
            if (forgedAuthorizedPartyHeader != null) {
                request.header("X-Authorized-Party", forgedAuthorizedPartyHeader);
            }
            if (body != null) request.header("Content-Type", "application/json");
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        static MediaRuntime runtime(Path root) {
            return new MediaRuntime(
                    new MediaRuntimeConfig(true, "dev", 8094, 1_048_576, 131_072, 8_388_608,
                            Duration.ofSeconds(2), 2, "", "", true, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root),
                    new LocalMediaRuntimeSupport.JobStore(false),
                    new LocalMediaRuntimeSupport.StreamStore(), null,
                    List.of(new NoEffectProvider()),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        }
    }

    private static String token(String principal, Set<String> permissions) throws Exception {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String permissionJson = permissions.stream().sorted().map(permission -> "\"" + permission + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = "{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"dev_only\":true,"
                + "\"iat\":" + CLOCK.instant().getEpochSecond() + ",\"exp\":"
                + CLOCK.instant().plusSeconds(120).getEpochSecond() + ",\"permissions\":[" + permissionJson + "]}";
        String signingInput = header + "." + encode(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) { return (Map<String, Object>) value; }

    private static Map<String, Object> read(String json) throws Exception {
        return JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
    }

    private static final class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "dev-delivery-http-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(new AssertionError("delivery routes must not invoke processing"));
        }
    }
}
