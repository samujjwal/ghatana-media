package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureClockMapping;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureInterval;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureUploadReservation;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRequestLedgerContracts;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CompletedCaptureAttempt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.EncodedCaptureOutput;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Acquired;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Claim;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Entry;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.InProgress;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Key;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Mismatch;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Replay;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.RequestLedger;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.State;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.LiveSessionOutputParent;
import com.ghatana.media.runtime.MediaRuntimeContracts.LiveOutputConsentRefusedException;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaTimebase;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/**
 * PostgreSQL persistence of the DEV_ONLY request ledger (V038): concurrent same-key claims, a crash mid-run with a
 * stale-lease takeover, replay after a full restart of the shared runtime state, and fingerprint mismatch.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaRequestLedgerTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    private static final String FP_A = "a".repeat(64);
    private static final String FP_B = "b".repeat(64);
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final List<OutputRef> OUT = List.of(
            new OutputRef("transcript", "artifact-t", "sha256:" + "1".repeat(64)),
            new OutputRef("captions", "artifact-c", "sha256:" + "2".repeat(64)));

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now();
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration by) { now = now.plus(by); }
    }

    private static Key key() {
        return new Key("tenant-" + UUID.randomUUID(), "principal-1", "test.lane", "req-" + UUID.randomUUID());
    }

    @Test
    void ambiguousSpeechFenceSurvivesRuntimeRestartAndPruning() throws Exception {
        String bucket = "media-ledger-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        Key key = new Key("tenant-" + UUID.randomUUID(), "principal", "speech.synthesize", "request");
        AutoCloseable first = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive = MediaAwsPostgresqlRuntimeState.acquire();
        try (var ledger = new PostgresqlMediaRequestLedger()) {
            assertThat(ledger.claim(key, FP_A, "first", LEASE)).isInstanceOf(Acquired.class);
            assertThat(ledger.markUnknown(key, 1)).isTrue();
        } finally {
            keepAlive.release();
            first.close();
        }
        AutoCloseable second = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive2 = MediaAwsPostgresqlRuntimeState.acquire();
        try (var ledger = new PostgresqlMediaRequestLedger()) {
            assertThat(ledger.pruneTerminal(Instant.now().plus(Duration.ofDays(60)), 1000)).isZero();
            assertThat(ledger.claim(key, FP_A, "second", LEASE))
                    .isInstanceOf(MediaRequestLedgerContracts.Unknown.class);
            assertThat(ledger.claim(key, FP_B, "second", LEASE)).isInstanceOf(Mismatch.class);
            assertThat(ledger.reclaim(key, FP_A, "first", 1, "second", LEASE))
                    .isInstanceOf(MediaRequestLedgerContracts.Unknown.class);
            assertThat(ledger.find(key).orElseThrow().state()).isEqualTo(State.UNKNOWN);
        } finally {
            keepAlive2.release();
            second.close();
        }
    }

    @Test
    void livePairRollsBackBothRegistrationsWhenConsentRevokesAtCommit() throws Exception {
        String bucket = "media-live-atomic-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-live-" + UUID.randomUUID();
        String principal = "principal-live";
        String session = "ls-0123456789abcdef01234567";
        var beforeConsentLock = new AtomicReference<Runnable>();
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket), null,
                connection -> (Connection) java.lang.reflect.Proxy.newProxyInstance(
                        Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                            if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                                    && sql.contains("SELECT attesting_principal_id FROM media_rights_attestations")) {
                                Runnable hook = beforeConsentLock.getAndSet(null);
                                if (hook != null) hook.run();
                            }
                            try { return method.invoke(connection, args); }
                            catch (java.lang.reflect.InvocationTargetException cause) { throw cause.getCause(); }
                        }));
             var artifacts = new S3PostgresqlMediaArtifactStore();
             var rights = new PostgresqlMediaRightsAttestationStore()) {
            byte[] sourceBytes = captureWave();
            sourceBytes[sourceBytes.length - 1] = 1;
            String sourceSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sourceBytes));
            String sourceWorkspace = "live-consent-workspace-" + session;
            var sourceUpload = artifacts.beginWithLifecycleIntent(new UploadRequest(tenant, principal, "source.wav", "audio/wav",
                    sourceBytes.length, sourceSha, "INTERNAL", Duration.ofDays(1), Map.of()), "consent-source",
                    "INTERNAL", "consent-source", sourceWorkspace).session();
            artifacts.append(tenant, principal, sourceUpload.uploadId(), 0, sourceBytes);
            var source = artifacts.complete(tenant, principal, sourceUpload.uploadId());
            String attestationId = "consent-1";
            rights.append(new Attestation(tenant, attestationId, source.artifactId(), source.versionId(), source.sha256(),
                    principal, Instant.now(), StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "Controlled test fixture",
                    "", "", Instant.now().plus(Duration.ofHours(1))));
            var consent = new ResolutionRequest(tenant, source.artifactId(), source.versionId(), source.sha256(), Scope.PROCESSING);
            List<String> attestations = List.of(attestationId);
            String parentWorkspace = artifacts.lifecycleWorkspaceId(tenant, principal, source.artifactId(), source.versionId())
                    .orElse(null);
            assertThat(parentWorkspace).isEqualTo(sourceWorkspace);
            var parent = new LiveSessionOutputParent(tenant, principal, session, source.artifactId(), source.versionId(),
                    source.sha256(), "PROCESSING", parentWorkspace);
            byte[] wav = captureWave();
            String wavSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wav));
            byte[] index = "{\"frames\":[]}".getBytes(StandardCharsets.UTF_8);
            String wavKey = "dev-live:" + session + ":wav";
            String indexKey = "dev-live:" + session + ":index";
            var metadata = Map.<String, Object>of("purpose", "live-session-output", "scope", "DEV_ONLY",
                    "liveSessionSchema", "media.dev.live-session.v1", "sessionId", session,
                    "consentArtifactId", source.artifactId(), "consentArtifactVersionId", source.versionId(),
                    "consentSha256", source.sha256(), "consentScope", "PROCESSING", "consentAttestationIds", attestations);
            var wavMetadata = new HashMap<>(metadata);
            wavMetadata.put("kind", "LIVE_SESSION_WAV");
            var indexMetadata = new HashMap<>(metadata);
            indexMetadata.put("kind", "LIVE_SESSION_PTS_INDEX");
            indexMetadata.put("wavSha256", wavSha);
            var wavRequest = new UploadRequest(tenant, principal, "live.wav", "audio/wav",
                    wav.length, wavSha, "INTERNAL", Duration.ofDays(1), wavMetadata);
            var indexRequest = new UploadRequest(tenant, principal, "live.json", "application/json",
                    index.length, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(index)),
                    "INTERNAL", Duration.ofDays(1), indexMetadata);
            assertThatThrownBy(() -> artifacts.beginWithDisposition(wavRequest, wavKey))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> artifacts.beginWithLifecycleIntent(indexRequest, indexKey, "INTERNAL", session))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(wavRequest, indexKey, "INTERNAL", session))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, "wrong-parent-workspace"))
                    .isInstanceOf(IllegalArgumentException.class);
            var wrongTenantParent = new LiveSessionOutputParent("other-tenant", principal, session,
                    source.artifactId(), source.versionId(), source.sha256(), "PROCESSING", parentWorkspace);
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, wrongTenantParent)).isInstanceOf(SecurityException.class);
            var wrongSessionParent = new LiveSessionOutputParent(tenant, principal,
                    "ls-fedcba9876543210fedcba98", source.artifactId(), source.versionId(), source.sha256(),
                    "PROCESSING", parentWorkspace);
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, wrongSessionParent)).isInstanceOf(SecurityException.class);
            var wrongPrincipalParent = new LiveSessionOutputParent(tenant, "other-principal", session,
                    source.artifactId(), source.versionId(), source.sha256(), "PROCESSING", parentWorkspace);
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, wrongPrincipalParent)).isInstanceOf(SecurityException.class);
            var forgedWorkspaceParent = new LiveSessionOutputParent(tenant, principal, session, source.artifactId(),
                    source.versionId(), source.sha256(), "PROCESSING", "forged-workspace");
            assertThatThrownBy(() -> artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, forgedWorkspaceParent)).isInstanceOf(SecurityException.class);
            var wavUpload = artifacts.beginLiveSessionOutput(
                    wavRequest, wavKey, "INTERNAL", session, parent).session();
            var indexUpload = artifacts.beginLiveSessionOutput(
                    indexRequest, indexKey, "INTERNAL", session, parent).session();
            assertThat(artifacts.lifecycleWorkspaceId(tenant, principal, wavUpload.uploadId()))
                    .contains(sourceWorkspace);
            assertThat(artifacts.lifecycleWorkspaceId(tenant, principal, indexUpload.uploadId()))
                    .contains(sourceWorkspace);
            artifacts.append(tenant, principal, wavUpload.uploadId(), 0, wav);
            artifacts.append(tenant, principal, indexUpload.uploadId(), 0, index);

            assertThatThrownBy(() -> artifacts.complete(tenant, principal, wavUpload.uploadId()))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> artifacts.completeWithLifecycleIntent(tenant, principal, indexUpload.uploadId(),
                    "INTERNAL")).isInstanceOf(SecurityException.class);
            assertThat(artifacts.findUploadReceipt(tenant, principal, wavKey).orElseThrow().session().status())
                    .isEqualTo(UploadStatus.OPEN);
            assertThat(artifacts.findUploadReceipt(tenant, principal, indexKey).orElseThrow().session().status())
                    .isEqualTo(UploadStatus.OPEN);

            beforeConsentLock.set(() -> assertThat(rights.revoke(tenant, attestationId,
                    new Revocation(principal, Instant.now(), "revoke before atomic publication"))).isEqualTo(RevokeResult.REVOKED));
            assertThatThrownBy(() -> artifacts.completeLiveSessionOutputs(principal, session, wavUpload.uploadId(),
                    indexUpload.uploadId(), consent, attestations)).isInstanceOf(IllegalArgumentException.class);
            var wrongConsentParent = new LiveSessionOutputParent(tenant, principal, session, source.artifactId(),
                    source.versionId(), "f".repeat(64), "PROCESSING", parentWorkspace);
            assertThatThrownBy(() -> artifacts.completeLiveSessionOutputs(wrongConsentParent, wavUpload.uploadId(),
                    indexUpload.uploadId(), consent, attestations)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> artifacts.completeLiveSessionOutputs(parent, wavUpload.uploadId(),
                    indexUpload.uploadId(), consent, attestations)).isInstanceOf(LiveOutputConsentRefusedException.class);
            assertThat(beforeConsentLock.get()).isNull();
            for (String key : List.of(wavKey, indexKey)) {
                var receipt = artifacts.findUploadReceipt(tenant, principal, key).orElseThrow();
                assertThat(receipt.session().status()).isEqualTo(UploadStatus.ABORTED);
                assertThat(receipt.artifact()).isEmpty();
            }
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = connection.prepareStatement("""
                         SELECT (SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?),
                                (SELECT COUNT(*) FROM media_processing_lifecycle_outbox
                                 WHERE tenant_id=? AND event_type='media.artifact.completed')
                         """)) {
                query.setString(1, tenant);
                query.setString(2, tenant);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(1);
                    assertThat(rows.getInt(2)).isZero();
                }
            }
            assertThat(artifacts.complete(tenant, principal, sourceUpload.uploadId())).isEqualTo(source);
        }
    }

    @Test
    void reconciledDeliveryPackageStaysPrivateBeforeTerminalTransactionCommits() throws Exception {
        String bucket = "media-reconcile-stage-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-" + UUID.randomUUID();
        String principal = "principal-stage";
        String attemptId = "media-attempt-v1:" + "a".repeat(64);
        byte[] bytes = captureWave();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var request = new UploadRequest(tenant, principal, "recovered.wav", "audio/wav", bytes.length, digest,
                "INTERNAL", Duration.ofHours(1), Map.of("derivation", "TRANSCODE", "attemptId", attemptId),
                Instant.now().plus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var artifacts = new S3PostgresqlMediaArtifactStore()) {
            var session = artifacts.beginReconciledDeliveryPackage(request, attemptId);
            artifacts.append(tenant, principal, session.uploadId(), 0, bytes);
            assertThatThrownBy(() -> artifacts.complete(tenant, principal, session.uploadId()))
                    .isInstanceOf(SecurityException.class);
            var staged = (S3PostgresqlMediaArtifactStore.StagedArtifact)
                    artifacts.stageReconciledDeliveryPackage(tenant, principal, session.uploadId());
            var state = MediaAwsPostgresqlRuntimeState.acquire();
            try (var connection = state.connection()) {
                connection.setAutoCommit(false);
                var packageArtifact = artifacts.registerReconciledDeliveryPackage(connection, staged);
                assertThat(packageArtifact.sha256()).isEqualTo(digest);
                assertThat(artifacts.artifact(tenant, packageArtifact.artifactId())).isEmpty();
                connection.rollback();
                assertThat(artifacts.artifact(tenant, packageArtifact.artifactId())).isEmpty();
            } finally {
                state.release();
            }
        }
    }

    @Test
    void captureReservationPinsOneOwnerAndCanonicalUploadAcrossConcurrentClaimsAndRestart() throws Exception {
        String bucket = "media-capture-reservation-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        var identity = new CaptureAttemptIdentity("tenant-" + UUID.randomUUID(), "run", "source", "attempt");
        byte[] wave = captureWave();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wave));
        var reservation = captureReservation(identity, "principal-1", "capture-key", wave.length, sha256);
        String uploadId;
        CaptureFinalizationReceipt confirmed;
        var reader = new AuthenticatedPrincipal(identity.tenantId(), "render-reader", Instant.now());
        var currentReader = new AtomicBoolean(true);
        PostgresqlMediaCaptureUploadReservations.CurrentCaptureReaderRights rights = (actor, purpose, receipt) ->
                currentReader.get() && actor.equals(reader) && purpose.equals("render-purpose")
                        && receipt.attempt().equals(reservation.attempt());
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var left = new PostgresqlMediaCaptureUploadReservations();
             var right = new PostgresqlMediaCaptureUploadReservations();
             var artifacts = new S3PostgresqlMediaArtifactStore();
             var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> left.reserve(reservation));
            var second = workers.submit(() -> right.reserve(reservation));
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(
                    PostgresqlMediaCaptureUploadReservations.ReserveResult.RESERVED,
                    PostgresqlMediaCaptureUploadReservations.ReserveResult.REPLAYED);
            assertThat(left.find(identity, "principal-2")).isEmpty();
            assertThat(right.reserve(captureReservation(identity, "principal-2", "capture-key", wave.length, sha256)))
                    .isEqualTo(PostgresqlMediaCaptureUploadReservations.ReserveResult.CONFLICT);
            assertThat(right.reserve(captureReservation(identity, "principal-1", "changed-key", wave.length, sha256)))
                    .isEqualTo(PostgresqlMediaCaptureUploadReservations.ReserveResult.CONFLICT);
            assertThat(left.bindUpload(reservation, "unregistered-upload")).isFalse();

            uploadId = artifacts.begin(reservation.canonicalUploadRequest(), reservation.uploadIdempotencyKey()).uploadId();
            String otherUpload = artifacts.begin(reservation.canonicalUploadRequest(), "other-key").uploadId();
            assertThat(right.bindUpload(reservation, otherUpload)).isFalse();
            assertThat(right.bindUpload(reservation, uploadId)).isTrue();
            assertThat(right.commitFinalReceipt(reservation)).isEmpty();

            artifacts.append(identity.tenantId(), "principal-1", uploadId, 0, wave);
            var artifact = artifacts.complete(identity.tenantId(), "principal-1", uploadId);
            var exactArtifact = MediaArtifactVersionReference.from(artifact);
            String expectedReceipt = "media-capture-registration:"
                    + left.find(identity, "principal-1").orElseThrow().reservationFingerprint();
            assertThat(left.findFinalReceipt(identity, expectedReceipt, exactArtifact, reader, "render-purpose", rights))
                    .isEmpty();
            assertThat(right.findFinalReceipt(identity, expectedReceipt, exactArtifact, reader, "render-purpose", rights))
                    .isEmpty();
            var leftFinal = workers.submit(() -> left.commitFinalReceipt(reservation));
            var rightFinal = workers.submit(() -> right.commitFinalReceipt(reservation));
            confirmed = leftFinal.get().orElseThrow();
            assertThat(rightFinal.get()).contains(confirmed);
            assertThat(confirmed.exactArtifactVersionRef()).isEqualTo(MediaArtifactVersionReference.from(artifact));
            assertThat(confirmed.registrationReceiptRef().uploadSessionId()).isEqualTo(uploadId);
            assertThat(confirmed.registrationReceiptRef().requestFingerprint()).isEqualTo(reservation.uploadRequestFingerprint());
            assertThat(left.commitFinalReceipt(captureReservation(identity, "principal-2", "capture-key", wave.length, sha256))).isEmpty();
        }
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var restarted = new PostgresqlMediaCaptureUploadReservations()) {
            assertThat(restarted.reserve(reservation)).isEqualTo(PostgresqlMediaCaptureUploadReservations.ReserveResult.REPLAYED);
            var saved = restarted.find(identity, "principal-1").orElseThrow();
            assertThat(saved.reservation()).isEqualTo(reservation);
            assertThat(saved.uploadId()).contains(uploadId);
            assertThat(restarted.bindUpload(reservation, uploadId)).isTrue();
            assertThat(restarted.bindUpload(reservation, "rebound-upload")).isFalse();
            var exactArtifact = confirmed.exactArtifactVersionRef();
            var receiptRef = confirmed.receiptRef();
            assertThat(restarted.findFinalReceipt(identity, receiptRef, exactArtifact, reader, "render-purpose", rights))
                    .contains(confirmed);
            assertThat(restarted.findFinalReceipt(identity, "unrelated-receipt", exactArtifact, reader, "render-purpose", rights))
                    .isEmpty();
            var unrelatedVersion = new MediaArtifactVersionReference(exactArtifact.artifactId(), "other-version");
            assertThat(restarted.findFinalReceipt(identity, receiptRef, unrelatedVersion, reader, "render-purpose", rights))
                    .isEmpty();
            var foreign = new AuthenticatedPrincipal("foreign", reader.principalId(), reader.authenticatedAt());
            assertThat(restarted.findFinalReceipt(identity, receiptRef, exactArtifact, foreign, "render-purpose", rights))
                    .isEmpty();
            assertThat(restarted.findFinalReceipt(identity, receiptRef, exactArtifact, reader, "other-purpose", rights))
                    .isEmpty();
            currentReader.set(false);
            assertThat(restarted.findFinalReceipt(identity, receiptRef, exactArtifact, reader, "render-purpose", rights))
                    .isEmpty();
            assertThat(restarted.commitFinalReceipt(reservation)).contains(confirmed);
        }
    }

    @Test
    void captureFinalizerRequiresCurrentExactRightsAndReplaysCanonicalRegistration() throws Exception {
        String bucket = "media-capture-finalize-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        var identity = new CaptureAttemptIdentity("tenant-" + UUID.randomUUID(), "run", "source", "attempt");
        byte[] wave = captureWave();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wave));
        var reservation = captureReservation(identity, "principal-1", "capture-key", wave.length, sha256);
        var current = new AtomicBoolean();
        CaptureFinalizationReceipt receipt;
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var reservations = new PostgresqlMediaCaptureUploadReservations();
             var artifacts = new S3PostgresqlMediaArtifactStore()) {
            var finalizer = new PostgresqlMediaCaptureFinalizer(reservations, artifacts,
                    attempt -> current.get() && attempt.equals(reservation.attempt()));
            assertThat(finalizer.finalizeCapture(reservation, wave)).isEmpty();
            current.set(true);
            byte[] tampered = wave.clone();
            tampered[tampered.length - 1] ^= 1;
            assertThat(finalizer.finalizeCapture(reservation, tampered)).isEmpty();
            assertThat(reservations.find(identity, "principal-1")).isEmpty();
            assertThat(artifacts.findUploadReceipt(identity.tenantId(), "principal-1", "capture-key")).isEmpty();

            // Resume an owner upload whose bytes were already accepted before the finalizer returned.
            assertThat(reservations.reserve(reservation))
                    .isEqualTo(PostgresqlMediaCaptureUploadReservations.ReserveResult.RESERVED);
            var session = artifacts.begin(reservation.canonicalUploadRequest(), reservation.uploadIdempotencyKey());
            assertThat(reservations.bindUpload(reservation, session.uploadId())).isTrue();
            artifacts.append(identity.tenantId(), "principal-1", session.uploadId(), 0, wave);

            receipt = finalizer.finalizeCapture(reservation, wave).orElseThrow();
            assertThat(receipt.registrationReceiptRef().uploadSessionId()).isEqualTo(session.uploadId());
            var registered = artifacts.findUploadReceipt(identity.tenantId(), "principal-1", "capture-key").orElseThrow();
            assertThat(receipt.exactArtifactVersionRef())
                    .isEqualTo(MediaArtifactVersionReference.from(registered.artifact().orElseThrow()));
        }
        try (var installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var reservations = new PostgresqlMediaCaptureUploadReservations();
             var artifacts = new S3PostgresqlMediaArtifactStore()) {
            var finalizer = new PostgresqlMediaCaptureFinalizer(reservations, artifacts,
                    attempt -> current.get() && attempt.equals(reservation.attempt()));
            current.set(false);
            assertThat(finalizer.finalizeCapture(reservation, wave)).isEmpty();
            current.set(true);
            assertThat(finalizer.finalizeCapture(reservation, wave)).contains(receipt);

            var lostIdentity = new CaptureAttemptIdentity(identity.tenantId(), "run", "source", "lost-upload");
            var lost = captureReservation(lostIdentity, "principal-1", "lost-key", wave.length, sha256);
            var lostFinalizer = new PostgresqlMediaCaptureFinalizer(reservations, artifacts,
                    attempt -> attempt.equals(lost.attempt()));
            assertThat(reservations.reserve(lost))
                    .isEqualTo(PostgresqlMediaCaptureUploadReservations.ReserveResult.RESERVED);
            var lostUpload = artifacts.begin(lost.canonicalUploadRequest(), "lost-key");
            assertThat(reservations.bindUpload(lost, lostUpload.uploadId())).isTrue();
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                         POSTGRES.getPassword());
                 var delete = connection.prepareStatement("DELETE FROM media_upload_sessions WHERE tenant_id=? AND upload_id=?")) {
                delete.setString(1, lostIdentity.tenantId());
                delete.setString(2, lostUpload.uploadId());
                assertThat(delete.executeUpdate()).isOne();
            }
            assertThat(lostFinalizer.finalizeCapture(lost, wave)).isEmpty();
            assertThat(artifacts.findUploadReceipt(lostIdentity.tenantId(), "principal-1", "lost-key")).isEmpty();
            assertThat(reservations.find(lostIdentity, "principal-1").orElseThrow().uploadId())
                    .contains(lostUpload.uploadId());
        }
    }

    private static CaptureUploadReservation captureReservation(
            CaptureAttemptIdentity identity, String principal, String uploadKey, long sizeBytes, String sha256) {
        var mapping = new CaptureClockMapping("capture-clock", MediaTimebase.FILM_24, 0,
                new CaptureInterval(0, 24), MediaTimebase.AUDIO_48KHZ, 0,
                new CaptureInterval(0, 48_000), List.of(), "measured-uncertainty", "owner-rounding");
        var output = new EncodedCaptureOutput("profile", "v1", "wav", "pcm_s16le", sizeBytes, sha256, mapping);
        var attempt = new CompletedCaptureAttempt(identity, principal, "session", "fence", "adapter",
                "av1-source", "recorder", List.of("historical-rights"), output);
        return new CaptureUploadReservation(attempt, uploadKey, new UploadRequest(identity.tenantId(), principal,
                "capture.wav", "audio/wav", sizeBytes, sha256, "INTERNAL", Duration.ofDays(1), Map.of("purpose", "recorder")));
    }

    private static byte[] captureWave() {
        int pcmBytes = 96_000;
        return ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcmBytes)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(48_000).putInt(96_000)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcmBytes).putShort((short) 1).array();
    }

    @Test
    void concurrentClaimsOfOneKeyFromSeveralStoresGiveTheRunToExactlyOneCaller() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRequestLedger left = new PostgresqlMediaRequestLedger();
             PostgresqlMediaRequestLedger right = new PostgresqlMediaRequestLedger();
             ExecutorService workers = Executors.newFixedThreadPool(16)) {
            Key key = key();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Claim>> results = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                RequestLedger ledger = i % 2 == 0 ? left : right;
                String owner = "worker-" + i;
                results.add(workers.submit(() -> {
                    start.await();
                    return ledger.claim(key, FP_A, owner, LEASE);
                }));
            }
            start.countDown();
            int acquired = 0;
            int inProgress = 0;
            for (Future<Claim> result : results) {
                Claim claim = result.get();
                if (claim instanceof Acquired) acquired++;
                else if (claim instanceof InProgress) inProgress++;
            }
            assertThat(acquired).as("exactly one claimant runs the model").isEqualTo(1);
            assertThat(inProgress).isEqualTo(15);
            assertThat(left.find(key).orElseThrow().attempts()).isEqualTo(1);
        }
    }

    @Test
    void aCrashMidRunLeavesAnUnknownOutcomeUntilTheLeaseExpiresThenOneTakeoverCompletesAndTheStaleOwnerIsFenced() throws Exception {
        try (Fixture fixture = openFixture()) {
            MutableClock clock = new MutableClock();
            Key key = key();
            try (PostgresqlMediaRequestLedger crashed = new PostgresqlMediaRequestLedger(
                    MediaAwsPostgresqlRuntimeState.acquire(), clock);
                 PostgresqlMediaRequestLedger survivor = new PostgresqlMediaRequestLedger(
                         MediaAwsPostgresqlRuntimeState.acquire(), clock)) {
                assertThat(crashed.claim(key, FP_A, "launcher-that-dies", LEASE)).isEqualTo(new Acquired(1, 1, false));
                // The owner dies here: no completion, no release. Inside the lease the outcome is simply unknown.
                clock.advance(Duration.ofMinutes(2));
                assertThat(survivor.claim(key, FP_A, "launcher-2", LEASE)).isInstanceOf(InProgress.class);
                assertThat(survivor.find(key).orElseThrow().state()).isEqualTo(State.IN_PROGRESS);

                clock.advance(Duration.ofMinutes(4));
                // Two survivors race for the stale lease: exactly one takes it over.
                try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
                    Future<Claim> a = workers.submit(() -> survivor.claim(key, FP_A, "launcher-2", LEASE));
                    Future<Claim> b = workers.submit(() -> crashed.claim(key, FP_A, "launcher-3", LEASE));
                    List<Claim> claims = List.of(a.get(), b.get());
                    assertThat(claims.stream().filter(Acquired.class::isInstance).count()).isEqualTo(1);
                    Acquired takeover = (Acquired) claims.stream().filter(Acquired.class::isInstance).findFirst().orElseThrow();
                    assertThat(takeover).isEqualTo(new Acquired(2, 2, true));
                    assertThat(claims.stream().filter(InProgress.class::isInstance).count()).isEqualTo(1);

                    // The zombie from the crashed launcher wakes up late: it can neither complete nor release.
                    assertThat(crashed.complete(key, 1, OUT)).isFalse();
                    assertThat(crashed.release(key, 1, "late")).isFalse();
                    assertThat(survivor.find(key).orElseThrow().state()).isEqualTo(State.IN_PROGRESS);

                    assertThat(survivor.complete(key, 2, OUT)).isTrue();
                }
                Entry done = survivor.find(key).orElseThrow();
                assertThat(done.state()).isEqualTo(State.COMPLETED);
                assertThat(done.attempts()).isEqualTo(2);
                assertThat(done.outputs()).isEqualTo(OUT);
                assertThat(crashed.claim(key, FP_A, "anyone", LEASE)).isEqualTo(new Replay(OUT));
            }
        }
    }

    @Test
    void onlyFrameIdentityMayCompleteWithoutOutputAndReplayAfterReopen() throws Exception {
        Key job = key();
        Key frame = new Key(job.tenantId(), job.principalId(), "scene-text-di-operation", "request.di.47");
        try (Fixture fixture = openFixture()) {
            try (var ledger = new PostgresqlMediaRequestLedger()) {
                Acquired acquired = (Acquired) ledger.claim(frame, FP_A, "first", LEASE);
                assertThat(ledger.claim(frame, FP_A, "second", LEASE)).isInstanceOf(InProgress.class);
                assertThatThrownBy(() -> ledger.complete(frame, acquired.fence(), OUT))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(ledger.complete(frame, acquired.fence() + 1, List.of())).isFalse();
                assertThat(ledger.complete(frame, acquired.fence(), List.of())).isTrue();
                Acquired ordinary = (Acquired) ledger.claim(job, FP_B, "first", LEASE);
                assertThatThrownBy(() -> ledger.complete(job, ordinary.fence(), List.of()))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(ledger.complete(job, ordinary.fence(), OUT)).isTrue();
            }
            try (var reopened = new PostgresqlMediaRequestLedger()) {
                assertThat(reopened.claim(frame, FP_A, "second", LEASE)).isEqualTo(new Replay(List.of()));
                assertThat(reopened.claim(frame, FP_B, "second", LEASE)).isInstanceOf(Mismatch.class);
            }
        }
    }

    @Test
    void aRunWhoseOwnerIsProvablyGoneIsReclaimedByCompareAndSetBeforeItsLeaseExpires() throws Exception {
        try (Fixture fixture = openFixture(); PostgresqlMediaRequestLedger ledger = new PostgresqlMediaRequestLedger()) {
            Key key = key();
            assertThat(ledger.claim(key, FP_A, "killed-launcher", LEASE)).isEqualTo(new Acquired(1, 1, false));
            InProgress busy = (InProgress) ledger.claim(key, FP_A, "restarted-launcher", LEASE);
            assertThat(busy.leaseOwner()).isEqualTo("killed-launcher");
            assertThat(busy.fence()).isEqualTo(1);
            // A stale view (wrong fence or owner, or another request) never takes the run.
            assertThat(ledger.reclaim(key, FP_A, "killed-launcher", 9, "restarted-launcher", LEASE)).isInstanceOf(InProgress.class);
            assertThat(ledger.reclaim(key, FP_A, "someone-else", 1, "restarted-launcher", LEASE)).isInstanceOf(InProgress.class);
            assertThat(ledger.reclaim(key, FP_B, "killed-launcher", 1, "restarted-launcher", LEASE)).isInstanceOf(Mismatch.class);
            // Two restarted workers race to reclaim: exactly one wins.
            try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
                Future<Claim> a = workers.submit(() -> ledger.reclaim(key, FP_A, "killed-launcher", 1, "worker-a", LEASE));
                Future<Claim> b = workers.submit(() -> ledger.reclaim(key, FP_A, "killed-launcher", 1, "worker-b", LEASE));
                List<Claim> claims = List.of(a.get(), b.get());
                assertThat(claims.stream().filter(Acquired.class::isInstance).count()).isEqualTo(1);
                assertThat(claims.stream().filter(InProgress.class::isInstance).count()).isEqualTo(1);
            }
            Entry entry = ledger.find(key).orElseThrow();
            assertThat(entry.fence()).isEqualTo(2);
            assertThat(entry.attempts()).isEqualTo(2);
            // The killed launcher's late completion is fenced out.
            assertThat(ledger.complete(key, 1, OUT)).isFalse();
            assertThat(ledger.complete(key, 2, OUT)).isTrue();
        }
    }

    @Test
    void aCompletedRequestReplaysItsRegisteredOutputsAfterAFullRestartOfTheRuntimeState() throws Exception {
        String bucket = "media-ledger-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        Key key = key();
        AutoCloseable firstRun = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive = MediaAwsPostgresqlRuntimeState.acquire();
        try (PostgresqlMediaRequestLedger ledger = new PostgresqlMediaRequestLedger()) {
            assertThat(ledger.claim(key, FP_A, "launcher-1", LEASE)).isInstanceOf(Acquired.class);
            assertThat(ledger.complete(key, 1, OUT)).isTrue();
        } finally {
            keepAlive.release();
            firstRun.close();
        }
        // A brand-new runtime state (new pool, as after a process restart) reads the same durable row.
        AutoCloseable secondRun = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive2 = MediaAwsPostgresqlRuntimeState.acquire();
        try (PostgresqlMediaRequestLedger restarted = new PostgresqlMediaRequestLedger()) {
            assertThat(restarted.ready()).isTrue();
            assertThat(restarted.claim(key, FP_A, "launcher-2", LEASE)).isEqualTo(new Replay(OUT));
            Entry entry = restarted.find(key).orElseThrow();
            assertThat(entry.fingerprint()).isEqualTo(FP_A);
            assertThat(entry.outputs()).isEqualTo(OUT);
            assertThat(entry.completedAt()).isNotNull();
        } finally {
            keepAlive2.release();
            secondRun.close();
        }
    }

    @Test
    void aDifferentFingerprintIsAMismatchInEveryStateAndNeverReplaysOrTakesOver() throws Exception {
        try (Fixture fixture = openFixture()) {
            MutableClock clock = new MutableClock();
            try (PostgresqlMediaRequestLedger ledger = new PostgresqlMediaRequestLedger(
                    MediaAwsPostgresqlRuntimeState.acquire(), clock)) {
                Key key = key();
                ledger.claim(key, FP_A, "w1", LEASE);
                assertThat(ledger.claim(key, FP_B, "w2", LEASE)).isInstanceOf(Mismatch.class);
                clock.advance(Duration.ofMinutes(10));
                assertThat(ledger.claim(key, FP_B, "w2", LEASE)).as("a stale lease is not taken over by another request")
                        .isInstanceOf(Mismatch.class);
                assertThat(ledger.claim(key, FP_A, "w1", LEASE)).isEqualTo(new Acquired(2, 2, true));
                assertThat(ledger.complete(key, 2, OUT)).isTrue();
                assertThat(ledger.claim(key, FP_B, "w2", LEASE)).isInstanceOf(Mismatch.class);
                assertThat(ledger.find(key).orElseThrow().fingerprint()).isEqualTo(FP_A);
            }
        }
    }

    @Test
    void aReleasedRunIsClaimedAgainAndTheKeyIsScopedToTenantPrincipalAndLane() throws Exception {
        try (Fixture fixture = openFixture(); PostgresqlMediaRequestLedger ledger = new PostgresqlMediaRequestLedger()) {
            Key key = key();
            assertThat(ledger.claim(key, FP_A, "w1", LEASE)).isEqualTo(new Acquired(1, 1, false));
            assertThat(ledger.release(key, 1, "SPEECH_OUTCOME_UNKNOWN")).isTrue();
            assertThat(ledger.find(key).orElseThrow().state()).isEqualTo(State.RELEASED);
            assertThat(ledger.find(key).orElseThrow().lastFailureCode()).isEqualTo("SPEECH_OUTCOME_UNKNOWN");
            assertThat(ledger.claim(key, FP_A, "w1", LEASE)).isEqualTo(new Acquired(2, 2, false));
            assertThat(ledger.complete(key, 2, OUT)).isTrue();

            for (Key other : List.of(new Key("other-" + key.tenantId(), key.principalId(), key.lane(), key.requestId()),
                    new Key(key.tenantId(), "principal-2", key.lane(), key.requestId()),
                    new Key(key.tenantId(), key.principalId(), "speech.synthesize", key.requestId()))) {
                assertThat(ledger.claim(other, FP_B, "w", LEASE)).as(other.toString()).isEqualTo(new Acquired(1, 1, false));
            }
        }
    }

    @Test
    void theSchemaItselfRefusesACompletedRowWithoutOutputsAndAnUnknownState() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-" + UUID.randomUUID();
            try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword())) {
                assertThatThrownBy(() -> insertRaw(connection, tenant, "req-1", "COMPLETED", "[]", true))
                        .isInstanceOf(SQLException.class).hasMessageContaining("media_dev_request_ledger_completed_check");
                assertThatThrownBy(() -> insertRaw(connection, tenant, "req-2", "BOGUS", "[]", false))
                        .isInstanceOf(SQLException.class).hasMessageContaining("media_dev_request_ledger_state_check");
            }
        }
    }

    @Test
    void pruneDeletesOnlyOldTerminalRowsInBoundedBatchesAndKeepsInProgressErasedAndRecentRows() throws Exception {
        try (Fixture fixture = openFixture()) {
            MutableClock clock = new MutableClock();
            try (PostgresqlMediaRequestLedger timed = new PostgresqlMediaRequestLedger(
                    MediaAwsPostgresqlRuntimeState.acquire(), clock)) {
                // The container is shared by the class: clear terminal rows left by other tests so counts are exact.
                drainTerminalRows(timed);
                String tenant = "tenant-" + UUID.randomUUID();
                Key completedA = new Key(tenant, "p", "speech.transcribe", "old-completed-a");
                Key completedB = new Key(tenant, "p", "speech.transcribe", "old-completed-b");
                Key released = new Key(tenant, "p", "speech.transcribe", "old-released");
                Key inProgress = new Key(tenant, "p", "speech.transcribe", "old-in-progress");
                Key erased = new Key(tenant, "p", "speech.transcribe", "old-erased");
                Key recent = new Key(tenant, "p", "speech.transcribe", "recent-completed");

                // Everything below is last updated 40 days before the prune.
                for (Key key : List.of(completedA, completedB, erased)) {
                    assertThat(timed.claim(key, FP_A, "w", LEASE)).isInstanceOf(Acquired.class);
                    assertThat(timed.complete(key, 1, OUT)).isTrue();
                }
                assertThat(timed.claim(released, FP_A, "w", LEASE)).isEqualTo(new Acquired(1, 1, false));
                assertThat(timed.release(released, 1, "backend-failed")).isTrue();
                assertThat(timed.claim(inProgress, FP_A, "w", LEASE)).isEqualTo(new Acquired(1, 1, false));
                clock.advance(Duration.ofDays(40));
                assertThat(timed.claim(recent, FP_A, "w", LEASE)).isInstanceOf(Acquired.class);
                assertThat(timed.complete(recent, 1, OUT)).isTrue();

                // ERASED is a permanent tombstone: the erasure path writes it, pruning must never remove it.
                try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                     PreparedStatement markErased = connection.prepareStatement(
                             "UPDATE media_dev_request_ledger SET state='ERASED', outputs_json='[]', completed_at=NULL"
                                     + " WHERE tenant_id=? AND request_id=?")) {
                    markErased.setString(1, tenant);
                    markErased.setString(2, erased.requestId());
                    assertThat(markErased.executeUpdate()).isEqualTo(1);
                }

                Instant cutoff = clock.instant().minus(Duration.ofDays(30));
                // Three old terminal rows (two COMPLETED, one RELEASED): a batch bound of 2 removes exactly 2.
                assertThat(timed.pruneTerminal(cutoff, 2)).isEqualTo(2);
                assertThat(timed.pruneTerminal(cutoff, 10)).isEqualTo(1);
                assertThat(timed.pruneTerminal(cutoff, 10)).isZero();

                assertThat(timed.find(completedA)).isEmpty();
                assertThat(timed.find(completedB)).isEmpty();
                assertThat(timed.find(released)).isEmpty();
                assertThat(timed.find(inProgress).orElseThrow().state()).isEqualTo(State.IN_PROGRESS);
                assertThat(timed.find(erased).orElseThrow().state()).isEqualTo(State.ERASED);
                assertThat(timed.find(recent).orElseThrow().state()).isEqualTo(State.COMPLETED);
                assertThatThrownBy(() -> timed.pruneTerminal(cutoff, 0)).isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void aPrunedRequestIsClaimedAsANewRequestWithAFreshAttemptAndFence() throws Exception {
        try (Fixture fixture = openFixture()) {
            MutableClock clock = new MutableClock();
            try (PostgresqlMediaRequestLedger ledger = new PostgresqlMediaRequestLedger(
                    MediaAwsPostgresqlRuntimeState.acquire(), clock)) {
                drainTerminalRows(ledger);
                Key key = key();
                assertThat(ledger.claim(key, FP_A, "w", LEASE)).isEqualTo(new Acquired(1, 1, false));
                assertThat(ledger.complete(key, 1, OUT)).isTrue();
                clock.advance(Duration.ofDays(31));

                assertThat(ledger.pruneTerminal(clock.instant().minus(Duration.ofDays(30)), 500)).isEqualTo(1);
                // Same key, even a different fingerprint: a new request, not a replay and not a 409 mismatch.
                assertThat(ledger.claim(key, FP_B, "w", LEASE)).isEqualTo(new Acquired(1, 1, false));
                Entry fresh = ledger.find(key).orElseThrow();
                assertThat(fresh.state()).isEqualTo(State.IN_PROGRESS);
                assertThat(fresh.fingerprint()).isEqualTo(FP_B);
                assertThat(fresh.outputs()).isEmpty();
            }
        }
    }

    /** Deletes every terminal row of the shared container that is already in the past; used before exact-count checks. */
    private static void drainTerminalRows(PostgresqlMediaRequestLedger ledger) {
        while (ledger.pruneTerminal(Instant.now().plus(Duration.ofDays(1)), 500) > 0) { /* drain */ }
    }

    private static void insertRaw(Connection connection, String tenant, String requestId, String state, String outputs,
                                  boolean completed) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_dev_request_ledger (tenant_id,principal_id,lane,request_id,request_fingerprint,state,
                lease_owner,lease_token,lease_expires_at,attempts,outputs_json,created_at,updated_at,completed_at)
                VALUES (?, 'p', 'lane', ?, ?, ?, 'o', 1, now(), 1, ?, now(), now(), CASE WHEN ? THEN now() END)""")) {
            insert.setString(1, tenant);
            insert.setString(2, requestId);
            insert.setString(3, FP_A);
            insert.setString(4, state);
            insert.setString(5, outputs);
            insert.setBoolean(6, completed);
            insert.executeUpdate();
        }
    }

    private static void createBucket(String bucket) {
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static Fixture openFixture() {
        String bucket = "media-ledger-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive = MediaAwsPostgresqlRuntimeState.acquire();
        return new Fixture(installed, keepAlive);
    }

    private record Fixture(AutoCloseable installed, MediaAwsPostgresqlRuntimeState keepAlive) implements AutoCloseable {
        @Override public void close() throws Exception {
            try { keepAlive.release(); } finally { installed.close(); }
        }
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LEDGER_DB_PASSWORD");
        env.put("MEDIA_LEDGER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LEDGER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LEDGER_SECRET");
        env.put("MEDIA_LEDGER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LEDGER_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }
}
