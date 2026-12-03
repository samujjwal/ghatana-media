package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** End-to-end provider-state journey using H2 and a real S3-compatible LocalStack endpoint. */
class MediaAwsPostgresqlRuntimeStateTest {

    @Test
    void persistsChecksumVerifiedArtifactsIdempotentJobsAndLeasedStreams() throws Exception {
        try (LocalStackContainer localstack = new LocalStackContainer(
                DockerImageName.parse("localstack/localstack:2.3")).withServices(S3)) {
            localstack.start();
            String bucket = "media-runtime-" + UUID.randomUUID().toString().replace("-", "");
            try (S3Client admin = S3Client.builder()
                    .endpointOverride(localstack.getEndpointOverride(S3))
                    .region(Region.of(localstack.getRegion()))
                    .credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create(localstack.getAccessKey(), localstack.getSecretKey())))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .build()) {
                admin.createBucket(CreateBucketRequest.builder().bucket(bucket).build());

                Map<String, String> environment = new LinkedHashMap<>();
                environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
                environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:media_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
                environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
                environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
                environment.put("MEDIA_S3_BUCKET", bucket);
                environment.put("MEDIA_S3_ENDPOINT", localstack.getEndpointOverride(S3).toString());
                environment.put("MEDIA_S3_REGION", localstack.getRegion());
                environment.put("MEDIA_S3_PATH_STYLE", "true");
                environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
                environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:TEST_AWS_ACCESS_KEY");
                environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:TEST_AWS_SECRET_KEY");
                environment.put("TEST_AWS_ACCESS_KEY", localstack.getAccessKey());
                environment.put("TEST_AWS_SECRET_KEY", localstack.getSecretKey());

                try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
                     S3PostgresqlMediaArtifactStore artifacts = new S3PostgresqlMediaArtifactStore();
                     PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore();
                     PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
                    assertThat(artifacts.ready()).isTrue();
                    assertThat(jobs.ready()).isTrue();
                    assertThat(streams.ready()).isTrue();

                    verifiesExactLineageVersions(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                    verifiesFailedAppendRemovesUnownedChunk(environment, admin, bucket, artifacts);

                    byte[] content = new byte[5 * 1024 * 1024 + 257];
                    Arrays.fill(content, (byte) 7);
                    wavHeader(content);
                    String digest = sha256(content);
                    UploadRequest uploadRequest = new UploadRequest(
                            "tenant-a", "principal-a", "clip.wav", "audio/wav", content.length,
                            digest, "RESTRICTED", Duration.ofDays(30), Map.of("source", "test"));
                    var upload = artifacts.begin(uploadRequest, "runtime-state-primary");
                    var initialReplay = artifacts.begin(uploadRequest, "runtime-state-primary");
                    assertThat(initialReplay.uploadId()).isEqualTo(upload.uploadId());
                    assertThat(initialReplay.createdAt()).isEqualTo(upload.createdAt());
                    assertThat(initialReplay.expiresAt()).isEqualTo(upload.expiresAt());
                    var pool = Executors.newFixedThreadPool(8);
                    var ready = new CountDownLatch(8);
                    var start = new CountDownLatch(1);
                    try {
                        var parallel = java.util.stream.IntStream.range(0, 8).mapToObj(index -> pool.submit(() -> {
                            ready.countDown();
                            start.await();
                            return artifacts.begin(uploadRequest, "parallel-upload-key");
                        })).toList();
                        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                        start.countDown();
                        var replayIds = new java.util.HashSet<String>();
                        for (Future<UploadSession> future : parallel) replayIds.add(future.get(10, TimeUnit.SECONDS).uploadId());
                        assertThat(replayIds).hasSize(1);
                    } finally {
                        start.countDown();
                        pool.shutdownNow();
                    }
                    assertThatThrownBy(() -> artifacts.begin(new UploadRequest(
                            "tenant-a", "principal-a", "changed.wav", "audio/wav", content.length,
                            digest, "RESTRICTED", Duration.ofDays(30), Map.of("source", "test")),
                            "runtime-state-primary"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("different upload request");
                    var sameKeyOtherPrincipal = artifacts.begin(new UploadRequest(
                            "tenant-a", "principal-b", "clip.wav", "audio/wav", content.length,
                            digest, "RESTRICTED", Duration.ofDays(30), Map.of("source", "test")),
                            "runtime-state-primary");
                    assertThat(sameKeyOtherPrincipal.uploadId()).isNotEqualTo(upload.uploadId());
                    byte[] expiredBytes = wav("expired-finalization".getBytes(StandardCharsets.UTF_8));
                    UploadRequest expiredRequest = new UploadRequest("tenant-expired-complete", "principal-a",
                            "expired.wav", "audio/wav", expiredBytes.length, sha256(expiredBytes),
                            "INTERNAL", Duration.ofDays(1), Map.of());
                    var expiredUpload = artifacts.begin(expiredRequest, "expired-complete-key");
                    artifacts.append(expiredUpload.tenantId(), expiredUpload.principalId(),
                            expiredUpload.uploadId(), 0, expiredBytes);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var update = connection.prepareStatement(
                                 "UPDATE media_upload_sessions SET expires_at=? WHERE tenant_id=? AND upload_id=?")) {
                        update.setLong(1, System.currentTimeMillis() - 1_000L);
                        update.setString(2, expiredUpload.tenantId());
                        update.setString(3, expiredUpload.uploadId());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    assertThatThrownBy(() -> artifacts.complete(
                            expiredUpload.tenantId(), expiredUpload.principalId(), expiredUpload.uploadId()))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("Upload session expired");
                    assertThat(artifacts.upload(expiredUpload.tenantId(), expiredUpload.uploadId())
                            .orElseThrow().status()).isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.EXPIRED);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var query = connection.prepareStatement(
                                 "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?")) {
                        query.setString(1, expiredUpload.tenantId());
                        try (var result = query.executeQuery()) {
                            result.next();
                            assertThat(result.getLong(1)).isZero();
                        }
                    }
                    UploadRequest legacyRequest = new UploadRequest("tenant-legacy-key", "principal-a", "legacy.wav",
                            "audio/wav", 1, sha256(new byte[] { 1 }), "RESTRICTED",
                            Duration.ofDays(1), Map.of());
                    var legacyKeyUpload = artifacts.begin(legacyRequest, "legacy-key");
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var update = connection.prepareStatement(
                                 "UPDATE media_upload_sessions SET request_fingerprint=NULL WHERE tenant_id=? AND upload_id=?")) {
                        update.setString(1, legacyKeyUpload.tenantId());
                        update.setString(2, legacyKeyUpload.uploadId());
                        update.executeUpdate();
                    }
                    assertThatThrownBy(() -> artifacts.begin(legacyRequest, "legacy-key"))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("no request fingerprint");
                    int split = 3 * 1024 * 1024;
                    artifacts.append("tenant-a", upload.principalId(), upload.uploadId(), 0, Arrays.copyOfRange(content, 0, split));
                    var progress = artifacts.append(
                            "tenant-a", upload.principalId(), upload.uploadId(), 1, Arrays.copyOfRange(content, split, content.length));
                    assertThat(progress.bytesReceived()).isEqualTo(content.length);
                    assertThat(progress.createdAt()).isEqualTo(upload.createdAt());
                    assertThat(progress.expiresAt()).isEqualTo(upload.expiresAt());
                    assertThat(artifacts.upload(upload.tenantId(), upload.uploadId()).orElseThrow().createdAt())
                            .isEqualTo(upload.createdAt());
                    assertThat(artifacts.append(
                            "tenant-a", upload.principalId(), upload.uploadId(), 1,
                            Arrays.copyOfRange(content, split, content.length))).isEqualTo(progress);

                    var artifact = artifacts.complete("tenant-a", upload.principalId(), upload.uploadId());
                    assertThat(artifacts.complete("tenant-a", upload.principalId(), upload.uploadId())).isEqualTo(artifact);
                    assertThat(artifacts.begin(uploadRequest, "runtime-state-primary").uploadId())
                            .isEqualTo(upload.uploadId());
                    assertThat(artifact.sha256()).isEqualTo(digest);
                    assertThat(artifact.principalId()).isEqualTo("principal-a");
                    assertThat(artifact.objectReference()).startsWith("s3://" + bucket + "/");
                    assertThat(artifact.expiresAt()).isAfter(Instant.now().plus(Duration.ofDays(29)));
                    assertThat(artifacts.artifact("tenant-b", artifact.artifactId())).isEmpty();
                    String objectKey = artifact.objectReference().substring(("s3://" + bucket + "/").length());
                    byte[] stored = admin.getObject(
                            GetObjectRequest.builder().bucket(bucket).key(objectKey).build(),
                            ResponseTransformer.toBytes()).asByteArray();
                    assertThat(stored).isEqualTo(content);

                    verifiesGovernedByteDeduplication(artifacts);
                    verifiesConcurrentGovernedByteDeduplication(artifacts);

                    ProcessingJob accepted = new ProcessingJob(
                            "job-a", "request-a", "tenant-a", "principal-a", artifact.artifactId(), JobType.VISION,
                            "http-media-processing", JobStatus.ACCEPTED,
                            Instant.now().truncatedTo(ChronoUnit.MILLIS), null, null,
                            Map.of(), "", 1, "", sha256("request-a-payload".getBytes(StandardCharsets.UTF_8)));
                    assertThat(jobs.create(accepted)).isEqualTo(accepted);
                    ProcessingJob stt = new ProcessingJob(
                            "job-stt-snapshot", "request-stt-snapshot", "tenant-a", "principal-a",
                            artifact.artifactId(), JobType.SPEECH_TO_TEXT, "candidate-provider",
                            JobStatus.ACCEPTED, Instant.now().truncatedTo(ChronoUnit.MILLIS), null, null,
                            Map.of(), "", 1, "", sha256("stt-snapshot".getBytes(StandardCharsets.UTF_8)));
                    assertThatThrownBy(() -> jobs.create(stt, stt.requestFingerprint()))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("require a retained request snapshot");
                    SttSubmissionSnapshot acceptedSttSnapshot = new SttSubmissionSnapshot(
                            SttSubmissionSnapshot.VERSION, "glossary:en:v3", false);
                    jobs.create(stt, stt.requestFingerprint(), acceptedSttSnapshot);
                    ProcessingJob sttReplay = new ProcessingJob(
                            "job-stt-snapshot-replay", stt.requestId(), stt.tenantId(), stt.principalId(),
                            stt.artifactId(), stt.jobType(), stt.providerId(), JobStatus.ACCEPTED,
                            stt.createdAt(), null, null, Map.of(), "", 1, "", stt.requestFingerprint());
                    assertThat(jobs.create(sttReplay, stt.requestFingerprint(), acceptedSttSnapshot)).isEqualTo(stt);
                    SttSubmissionSnapshot currentAuthorityForLegacyReplay = new SttSubmissionSnapshot(
                            SttSubmissionSnapshot.AUTHORIZED_VERSION, "glossary:en:v3", false,
                            "rights-decision-legacy-replay", "policy-decision-legacy-replay", "policy-v2",
                            "consent-legacy-replay", "source-clock-legacy-replay", 2L);
                    assertThat(jobs.create(sttReplay, stt.requestFingerprint(), currentAuthorityForLegacyReplay))
                            .isEqualTo(stt);
                    assertThatThrownBy(() -> jobs.create(sttReplay, stt.requestFingerprint(),
                            new SttSubmissionSnapshot(SttSubmissionSnapshot.VERSION, "glossary:en:other", false)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("different STT request snapshot");
                    assertThatThrownBy(() -> jobs.create(sttReplay, stt.requestFingerprint(),
                            new SttSubmissionSnapshot(SttSubmissionSnapshot.VERSION, "glossary:en:v3", null)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("different STT request snapshot");
                    ProcessingJob authorizedStt = new ProcessingJob(
                            "job-stt-authorized", "request-stt-authorized", "tenant-a", "principal-a",
                            artifact.artifactId(), JobType.SPEECH_TO_TEXT, "candidate-provider",
                            JobStatus.ACCEPTED, Instant.now().truncatedTo(ChronoUnit.MILLIS), null, null,
                            Map.of(), "", 1, "", sha256("stt-authorized".getBytes(StandardCharsets.UTF_8)));
                    SttSubmissionSnapshot initialAuthority = new SttSubmissionSnapshot(
                            SttSubmissionSnapshot.AUTHORIZED_VERSION, "glossary:en:v3", false,
                            "rights-decision-1", "policy-decision-1", "policy-v1", "consent-1",
                            "source-clock-1", 1L);
                    jobs.create(authorizedStt, authorizedStt.requestFingerprint(), initialAuthority);
                    ProcessingJob authorizedReplay = new ProcessingJob(
                            "job-stt-authorized-replay", authorizedStt.requestId(), authorizedStt.tenantId(),
                            authorizedStt.principalId(), authorizedStt.artifactId(), authorizedStt.jobType(),
                            authorizedStt.providerId(), JobStatus.ACCEPTED, authorizedStt.createdAt(), null, null,
                            Map.of(), "", 1, "", authorizedStt.requestFingerprint());
                    assertThat(jobs.create(authorizedReplay, authorizedStt.requestFingerprint(),
                            new SttSubmissionSnapshot(SttSubmissionSnapshot.VERSION, "glossary:en:v3", false)))
                            .isEqualTo(authorizedStt);
                    SttSubmissionSnapshot refreshedAuthority = new SttSubmissionSnapshot(
                            SttSubmissionSnapshot.AUTHORIZED_VERSION, "glossary:en:v3", false,
                            "rights-decision-2", "policy-decision-2", "policy-v2", "consent-2",
                            "source-clock-2", 2L);
                    assertThat(jobs.create(authorizedReplay, authorizedStt.requestFingerprint(), refreshedAuthority))
                            .isEqualTo(authorizedStt);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var query = connection.prepareStatement(
                                 "SELECT stt_request_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                        query.setString(1, "tenant-a"); query.setString(2, "job-stt-authorized");
                        try (var row = query.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            assertThat(row.getString(1))
                                    .contains("rights-decision-1", "policy-decision-1", "policy-v1",
                                            "consent-1", "source-clock-1", "\"revocationEpoch\":1")
                                    .doesNotContain("rights-decision-2", "policy-decision-2", "policy-v2",
                                            "consent-2", "source-clock-2");
                        }
                    }
                    assertThatThrownBy(() -> jobs.create(authorizedReplay, authorizedStt.requestFingerprint(),
                            new SttSubmissionSnapshot(SttSubmissionSnapshot.AUTHORIZED_VERSION,
                                    "glossary:en:other", false,
                                    "rights-decision-2", "policy-decision-2", "policy-v2", "consent-2",
                                    "source-clock-2", 2L)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("different STT request snapshot");
                    assertMalformedSttSnapshotsRejected(
                            jobs, environment, authorizedStt, authorizedReplay, refreshedAuthority);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var query = connection.prepareStatement(
                                 "SELECT stt_request_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                        query.setString(1, "tenant-a"); query.setString(2, "job-stt-snapshot");
                        try (var row = query.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            assertThat(row.getString(1)).contains("glossary:en:v3").contains("false");
                        }
                    }
                    assertThat(jobs.find("tenant-b", "job-stt-snapshot")).isEmpty();
                    ProcessingJob duplicateRequest = new ProcessingJob(
                            "job-other", "request-a", "tenant-a", "principal-a", artifact.artifactId(), JobType.VISION,
                            "http-media-processing", JobStatus.ACCEPTED, Instant.now(), null, null,
                            Map.of(), "", 1, "", accepted.requestFingerprint());
                    assertThat(jobs.create(duplicateRequest)).isEqualTo(accepted);
                    ProcessingJob replayedByOtherPrincipal = new ProcessingJob(
                            "job-replayed", "request-a", "tenant-a", "principal-b",
                            artifact.artifactId(), JobType.VISION, "http-media-processing",
                            JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "", 1, "",
                            sha256("different-principal-request".getBytes(StandardCharsets.UTF_8)));
                    assertThatThrownBy(() -> jobs.create(replayedByOtherPrincipal))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("different submission");
                    ProcessingJob changedPayload = new ProcessingJob(
                            "job-payload-mismatch", "request-a", "tenant-a", "principal-a", artifact.artifactId(),
                            JobType.VISION, "http-media-processing", JobStatus.ACCEPTED, Instant.now(), null, null,
                            Map.of(), "", 1, "", sha256("altered-request-payload".getBytes(StandardCharsets.UTF_8)));
                    assertThatThrownBy(() -> jobs.create(changedPayload))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("different submission");
                    ProcessingJob legacy = new ProcessingJob(
                            "job-legacy", "request-legacy", "tenant-a", "principal-a", artifact.artifactId(),
                            JobType.VISION, "http-media-processing", JobStatus.FAILED,
                            Instant.now().truncatedTo(ChronoUnit.MILLIS), null, null,
                            Map.of(), "", 1);
                    assertThat(jobs.create(legacy)).isEqualTo(legacy);
                    assertThatThrownBy(() -> jobs.create(new ProcessingJob(
                            "job-legacy-replay", "request-legacy", "tenant-a", "principal-a", artifact.artifactId(),
                            JobType.VISION, "http-media-processing", JobStatus.ACCEPTED, Instant.now(), null, null,
                            Map.of(), "", 1)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("replay safety cannot be established");
                    Instant requestedLeaseExpiry = Instant.now().truncatedTo(ChronoUnit.MILLIS)
                            .plusSeconds(60).plusNanos(987_654_321);
                    var lease = jobs.claim(accepted, "worker-a", requestedLeaseExpiry);
                    Instant persistedLeaseExpiry = Instant.ofEpochMilli(requestedLeaseExpiry.toEpochMilli());
                    assertThat(lease.expiresAt()).isEqualTo(persistedLeaseExpiry)
                            .isNotEqualTo(requestedLeaseExpiry);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var selectLeaseExpiry = connection.prepareStatement(
                                 "SELECT lease_expires_at FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                        selectLeaseExpiry.setString(1, accepted.tenantId());
                        selectLeaseExpiry.setString(2, accepted.jobId());
                        try (var result = selectLeaseExpiry.executeQuery()) {
                            assertThat(result.next()).isTrue();
                            assertThat(Instant.ofEpochMilli(result.getLong(1))).isEqualTo(lease.expiresAt());
                        }
                    }
                    assertThat(jobs.leaseValid(lease)).isTrue();
                    assertThatThrownBy(() -> jobs.claim(
                            accepted, "worker-b", Instant.now().plusSeconds(60)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("another worker");
                    ProcessingJob running = new ProcessingJob(
                            accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(), accepted.artifactId(),
                            accepted.jobType(), accepted.providerId(), JobStatus.RUNNING, accepted.createdAt(),
                            Instant.now().truncatedTo(ChronoUnit.MILLIS), null, Map.of(), "", 2, "",
                            accepted.requestFingerprint());
                    assertThat(jobs.update(lease, accepted, running)).isEqualTo(running);
                    assertThat(jobs.leaseValid(lease)).isTrue();
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var expireLease = connection.prepareStatement(
                                 "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
                        expireLease.setLong(1, Instant.now().minusSeconds(1).toEpochMilli());
                        expireLease.setString(2, running.tenantId());
                        expireLease.setString(3, running.jobId());
                        assertThat(expireLease.executeUpdate()).isEqualTo(1);
                    }
                    var replacementLease = jobs.claim(running, "worker-b", Instant.now().plusSeconds(60));
                    ProcessingJob staleCompletion = new ProcessingJob(
                            running.jobId(), running.requestId(), running.tenantId(), running.principalId(), running.artifactId(),
                            running.jobType(), running.providerId(), JobStatus.COMPLETED, running.createdAt(),
                            running.startedAt(), Instant.now().truncatedTo(ChronoUnit.MILLIS), Map.of(), "", 3, "",
                            running.requestFingerprint());
                    assertThatThrownBy(() -> jobs.update(lease, running, staleCompletion))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("lease fence");
                    ProcessingJob replacementRunning = new ProcessingJob(
                            running.jobId(), running.requestId(), running.tenantId(), running.principalId(), running.artifactId(),
                            running.jobType(), running.providerId(), JobStatus.RUNNING, running.createdAt(),
                            running.startedAt(), null, Map.of(), "", 3, "", running.requestFingerprint());
                    assertThat(jobs.update(replacementLease, running, replacementRunning)).isEqualTo(replacementRunning);
                    assertThat(jobs.find("tenant-a", running.jobId())).contains(replacementRunning);
                    jobs.release(replacementLease);
                    jobs.release(lease);
                    assertThat(jobs.leaseValid(lease)).isFalse();
                    assertThat(jobs.recoverable(10)).contains(replacementRunning);
                    assertThatThrownBy(() -> jobs.update(running, replacementRunning))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("version changed");
                    assertThat(jobs.find("tenant-b", accepted.jobId())).isEmpty();

                    String rawToken = "stream-token-a";
                    String tokenHash = sha256(rawToken.getBytes(StandardCharsets.UTF_8));
                    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                    StreamSession opened = new StreamSession(
                            "tenant-a", "stream-a", "principal-a", StreamKind.VIDEO,
                            "http-media-streaming", StreamState.OPEN, -1, 0, 1024, 0,
                            now.plusSeconds(120), now, now, null, Map.of("correlationId", "corr-a"), 1);
                    StreamSession unleased = new StreamSession(
                            "tenant-a", "stream-unleased", "principal-a", StreamKind.VIDEO,
                            "http-media-streaming", StreamState.OPEN, -1, 0, 1024, 0,
                            null, now, now, null, Map.of(), 1);
                    assertThatThrownBy(() -> streams.create(unleased, tokenHash))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("require a connection lease");
                    StreamSession forgedFinal = new StreamSession(
                            "tenant-a", "stream-forged-final", "principal-a", StreamKind.VIDEO,
                            "http-media-streaming", StreamState.DRAINING, -1, 0, 1024, 0,
                            null, now, now, null, Map.of(), 1, "", 0, StreamFinality.FINAL_ACKNOWLEDGED);
                    assertThatThrownBy(() -> streams.create(forgedFinal, tokenHash))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("cannot contain provider outcome state");
                    StreamSession created = streams.create(opened, tokenHash);
                    assertThat(created.sequenceTokenHash()).isEqualTo(tokenHash);
                    assertThat(created.sourceRef()).isNull();
                    assertThat(created.sequenceStart()).isZero();
                    assertThat(streams.find("tenant-b", "stream-a")).isEmpty();
                    assertThatThrownBy(() -> streams.connect(
                            created, "0".repeat(64), Instant.now().plusSeconds(60)))
                            .isInstanceOf(SecurityException.class);
                    StreamSession connected = streams.connect(
                            created, tokenHash, Instant.now().plusSeconds(60));
                    assertThat(connected.state()).isEqualTo(StreamState.CONNECTED);
                    assertThat(connected.reconnectCount()).isEqualTo(1);

                    StreamSession leaseConnected = createConnectedStream(
                            streams, "stream-renew", tokenHash, now);
                    assertThatThrownBy(() -> streams.renewLease(
                            leaseConnected, "0".repeat(64), 0, Instant.now().plusSeconds(600)))
                            .isInstanceOf(SecurityException.class)
                            .hasMessageContaining("Invalid media stream connection token");
                    assertThatThrownBy(() -> streams.renewLease(
                            leaseConnected, tokenHash, 1, Instant.now().plusSeconds(600)))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("exact next sequence");
                    assertThatThrownBy(() -> streams.renewLease(
                            leaseConnected, tokenHash, 0, leaseConnected.leaseExpiresAt().plusNanos(1)))
                            .isInstanceOf(IllegalArgumentException.class);
                    StreamSession renewed = streams.renewLease(
                            leaseConnected, tokenHash, 0, leaseConnected.leaseExpiresAt().plusSeconds(300));
                    assertThat(renewed.leaseExpiresAt()).isAfter(leaseConnected.leaseExpiresAt());
                    assertThat(renewed.version()).isEqualTo(leaseConnected.version() + 1);
                    assertThat(renewed.lastSequence()).isEqualTo(leaseConnected.lastSequence());
                    assertThat(renewed.acknowledgementRevision())
                            .isEqualTo(leaseConnected.acknowledgementRevision());
                    try (PostgresqlMediaStreamSessionStore restartedStreams =
                                 new PostgresqlMediaStreamSessionStore()) {
                        assertThat(restartedStreams.find("tenant-a", "stream-renew")).contains(renewed);
                    }
                    assertThatThrownBy(() -> streams.renewLease(
                            renewed, tokenHash, 0, Instant.now().plus(Duration.ofHours(2))))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("bounded horizon");

                    StreamSession expiredLease = createConnectedStream(
                            streams, "stream-expired-lease", tokenHash, now);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var update = connection.prepareStatement(
                                 "UPDATE media_stream_sessions SET lease_expires_at=? WHERE tenant_id=? AND session_id=?")) {
                        update.setLong(1, Instant.now().minusSeconds(1).toEpochMilli());
                        update.setString(2, expiredLease.tenantId());
                        update.setString(3, expiredLease.sessionId());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    StreamSession expiredLeaseReadback = streams
                            .find(expiredLease.tenantId(), expiredLease.sessionId()).orElseThrow();
                    assertThatThrownBy(() -> streams.renewLease(
                            expiredLeaseReadback, tokenHash, 0, Instant.now().plusSeconds(600)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Expired Media stream lease");

                    StreamSession expiredReconnect = createConnectedStream(
                            streams, "stream-expired-reconnect", tokenHash, now);
                    try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                         var update = connection.prepareStatement(
                                 "UPDATE media_stream_sessions SET lease_expires_at=? WHERE tenant_id=? AND session_id=?")) {
                        update.setLong(1, Instant.now().minusSeconds(1).toEpochMilli());
                        update.setString(2, expiredReconnect.tenantId());
                        update.setString(3, expiredReconnect.sessionId());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    StreamSession expiredReconnectReadback = streams
                            .find(expiredReconnect.tenantId(), expiredReconnect.sessionId()).orElseThrow();
                    assertThatThrownBy(() -> streams.connect(
                            expiredReconnectReadback, tokenHash, Instant.now().plusSeconds(60)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("connection lease is absent or expired");
                    assertThat(streams.find(expiredReconnect.tenantId(), expiredReconnect.sessionId()))
                            .contains(expiredReconnectReadback);

                    StreamSession unresolvedLease = createConnectedStream(
                            streams, "stream-unresolved-lease", tokenHash, now);
                    StreamSession unresolvedPending = streams.beginFrame(
                            unresolvedLease, 0, "attempt-unresolved-lease");
                    assertThatThrownBy(() -> streams.renewLease(
                            unresolvedPending, tokenHash, 0, Instant.now().plusSeconds(600)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("terminal or unresolved frame state");

                    StreamSession contestedLease = createConnectedStream(
                            streams, "stream-contested-lease", tokenHash, now);
                    CountDownLatch leaseReady = new CountDownLatch(2);
                    CountDownLatch leaseStart = new CountDownLatch(1);
                    ExecutorService leasePool = Executors.newFixedThreadPool(2);
                    try {
                        var contenders = java.util.stream.IntStream.range(0, 2).mapToObj(index -> leasePool.submit(() -> {
                            leaseReady.countDown();
                            leaseStart.await();
                            try {
                                return streams.renewLease(contestedLease, tokenHash, 0,
                                        contestedLease.leaseExpiresAt().plusSeconds(300 + index));
                            } catch (IllegalStateException stale) {
                                return null;
                            }
                        })).toList();
                        assertThat(leaseReady.await(5, TimeUnit.SECONDS)).isTrue();
                        leaseStart.countDown();
                        var contenderResults = contenders.stream()
                                .map(future -> {
                                    try {
                                        return future.get(10, TimeUnit.SECONDS);
                                    } catch (Exception failure) {
                                        throw new RuntimeException(failure);
                                    }
                                }).toList();
                        assertThat(contenderResults.stream().filter(java.util.Objects::nonNull).count()).isEqualTo(1);
                        assertThat(contenderResults.stream().filter(java.util.Objects::isNull).count()).isEqualTo(1);
                    } finally {
                        leaseStart.countDown();
                        leasePool.shutdownNow();
                    }
                    StreamSession contestedReadback = streams
                            .find(contestedLease.tenantId(), contestedLease.sessionId()).orElseThrow();
                    assertThatThrownBy(() -> streams.renewLease(
                            contestedLease, tokenHash, 0, contestedLease.leaseExpiresAt().plusSeconds(600)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("version or ownership changed");
                    assertThat(contestedReadback.lastSequence()).isEqualTo(contestedLease.lastSequence());
                    assertThat(contestedReadback.acknowledgementRevision())
                            .isEqualTo(contestedLease.acknowledgementRevision());

                    StreamSession frameZeroPending = streams.beginFrame(connected, 0, "attempt-frame-0");
                    assertThat(frameZeroPending.inFlightSequence()).isZero();
                    assertThat(frameZeroPending.inFlightAttemptId()).isEqualTo("attempt-frame-0");
                    assertThatThrownBy(() -> streams.beginFrame(connected, 0, "duplicate-attempt"))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("version");
                    StreamSession frameZero = streams.recordFrame(frameZeroPending, 0, 128, false);
                    assertThat(frameZero.lastSequence()).isZero();
                    assertThat(frameZero.bufferedBytes()).isEqualTo(128);
                    assertThat(frameZero.acknowledgementRevision()).isEqualTo(2);
                    StreamSession resumed = streams.connect(frameZero, tokenHash, Instant.now().plusSeconds(60));
                    assertThat(resumed.lastSequence()).isZero();
                    assertThat(resumed.acknowledgementRevision()).isEqualTo(3);
                    assertThatThrownBy(() -> streams.beginFrame(resumed, 0, "replay-attempt"))
                            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not contiguous");
                    assertThatThrownBy(() -> streams.beginFrame(resumed, 2, "gap-attempt"))
                            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not contiguous");
                    StreamSession secondPending = streams.beginFrame(resumed, 1, "attempt-frame-1");
                    StreamSession draining = streams.recordFrame(secondPending, 1, 0, true);
                    assertThat(draining.state()).isEqualTo(StreamState.DRAINING);
                    assertThat(draining.finality()).isEqualTo(StreamFinality.NONE);
                    assertThatThrownBy(() -> streams.recordFinalAcknowledgement(draining))
                            .isInstanceOf(UnsupportedOperationException.class)
                            .hasMessageContaining("unavailable");
                    assertThat(streams.find("tenant-a", "stream-a")).contains(draining);

                    String exactSourceRef = "capture://camera-17/source@v2";
                    StreamSession boundOpened = new StreamSession(
                            "tenant-a", "stream-bound-source-sequence", "principal-a", StreamKind.AUDIO,
                            "http-media-streaming", StreamState.OPEN, 8, 0, 1024, 0,
                            now.plusSeconds(120), now, now, null, Map.of(), 1,
                            "", 0, StreamFinality.NONE, null, "", null, null, null, "camera-clock-v3",
                            exactSourceRef, 9);
                    StreamSession boundCreated = streams.create(boundOpened, tokenHash);
                    assertThat(boundCreated.lastSequence()).isEqualTo(8);
                    assertThat(boundCreated.sourceRef()).isEqualTo(exactSourceRef);
                    assertThat(boundCreated.sequenceStart()).isEqualTo(9);
                    StreamSession boundConnected = streams.connect(
                            boundCreated, tokenHash, Instant.now().plusSeconds(60));
                    assertThatThrownBy(() -> streams.beginFrame(boundConnected, 8, "attempt-bound-gap"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("not contiguous");
                    StreamSession boundPending = streams.beginFrame(boundConnected, 9, "attempt-bound-frame");
                    StreamSession boundAccepted = streams.recordFrame(
                            boundPending, 9, 64, false, "artifact-source@v9", 37L);
                    assertThat(boundAccepted.lastSequence()).isEqualTo(9);
                    assertThat(boundAccepted.sourceRef()).isEqualTo(exactSourceRef);
                    assertThat(boundAccepted.sequenceStart()).isEqualTo(9);
                    assertThat(boundAccepted.sourceVersion()).isEqualTo("artifact-source@v9");
                    assertThat(boundAccepted.sourceCursor()).isEqualTo(37L);
                    StreamSession boundReconnected = streams.connect(
                            boundAccepted, tokenHash, Instant.now().plusSeconds(60));
                    try (PostgresqlMediaStreamSessionStore restartedStreams =
                                 new PostgresqlMediaStreamSessionStore()) {
                        StreamSession boundReadback = restartedStreams.find(
                                "tenant-a", "stream-bound-source-sequence").orElseThrow();
                        assertThat(boundReadback).isEqualTo(boundReconnected);
                        assertThat(boundReadback.sourceRef()).isEqualTo(exactSourceRef);
                        assertThat(boundReadback.sequenceStart()).isEqualTo(9);
                        assertThat(boundReadback.lastSequence()).isEqualTo(9);
                        assertThat(boundReadback.sourceVersion()).isEqualTo("artifact-source@v9");
                        assertThat(boundReadback.sourceCursor()).isEqualTo(37L);
                        assertThat(boundReadback.clockDomainRef()).isEqualTo("camera-clock-v3");
                    }

                    StreamSession sourceConnected = createConnectedStream(
                            streams, "stream-source-checkpoint", tokenHash, now, "camera.clock.v1");
                    StreamSession sourceFirstPending = streams.beginFrame(
                            sourceConnected, 0, "attempt-source-frame-0");
                    assertThatThrownBy(() -> streams.recordFrame(
                            sourceFirstPending, 0, 128, false, "source@v7", 40L))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("presentation-time observation");
                    assertThatThrownBy(() -> streams.recordFrame(
                            sourceFirstPending, 0, 128, false, "source@v7", Long.MAX_VALUE,
                            SourcePresentationTime.known(100, 1, 90_000, "camera.clock.v1")))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("source checkpoint");
                    StreamSession afterRejectedFirst = streams.find(
                            "tenant-a", "stream-source-checkpoint").orElseThrow();
                    assertThat(afterRejectedFirst.lastSequence()).isEqualTo(-1);
                    assertThat(afterRejectedFirst.sourceVersion()).isNull();
                    assertThat(afterRejectedFirst.sourceCursor()).isNull();
                    assertThat(afterRejectedFirst.sourcePresentationTime()).isNull();
                    assertThat(afterRejectedFirst.clockDomainRef()).isEqualTo("camera.clock.v1");
                    StreamSession sourceFirst = streams.recordFrame(
                            sourceFirstPending, 0, 128, false, "source@v7", 40L,
                            SourcePresentationTime.known(-9_007_199_254_740_993L, 1001, 30000, "camera.clock.v1"));
                    assertThat(sourceFirst.lastSequence()).isZero();
                    assertThat(sourceFirst.sourceVersion()).isEqualTo("source@v7");
                    assertThat(sourceFirst.sourceCursor()).isEqualTo(40L);
                    assertThat(sourceFirst.sourcePresentationTime().ticks()).isEqualTo(-9_007_199_254_740_993L);

                    StreamSession sourceSecondPending = streams.beginFrame(
                            sourceFirst, 1, "attempt-source-frame-1");
                    assertThatThrownBy(() -> streams.recordFrame(
                            sourceSecondPending, 1, 128, false, "source@v8", 41L,
                            SourcePresentationTime.known(101, 1, 90_000, "camera.clock.v1")))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("exact next position");
                    StreamSession afterRejectedContinuation = streams.find(
                            "tenant-a", "stream-source-checkpoint").orElseThrow();
                    assertThat(afterRejectedContinuation.lastSequence()).isZero();
                    assertThat(afterRejectedContinuation.sourceVersion()).isEqualTo("source@v7");
                    assertThat(afterRejectedContinuation.sourceCursor()).isEqualTo(40L);
                    StreamSession sourceSecond = streams.recordFrame(
                            sourceSecondPending, 1, 128, false, "source@v7", 41L,
                            SourcePresentationTime.unknown("synthetic source PTS unknown"));
                    StreamSession sourceEosPending = streams.beginFrame(
                            sourceSecond, 2, "attempt-source-eos");
                    StreamSession sourceEos = streams.recordFrame(sourceEosPending, 2, 0, true);
                    assertThat(sourceEos.state()).isEqualTo(StreamState.DRAINING);
                    assertThat(sourceEos.lastSequence()).isEqualTo(2);
                    assertThat(sourceEos.sourceVersion()).isEqualTo("source@v7");
                    assertThat(sourceEos.sourceCursor()).isEqualTo(41L);
                    assertThat(sourceEos.sourcePresentationTime()).isEqualTo(
                            SourcePresentationTime.unknown("synthetic source PTS unknown"));
                    try (PostgresqlMediaStreamSessionStore restartedStreams =
                                 new PostgresqlMediaStreamSessionStore()) {
                        StreamSession sourceReadback = restartedStreams
                                .find("tenant-a", "stream-source-checkpoint").orElseThrow();
                        assertThat(sourceReadback).isEqualTo(sourceEos);
                        assertThat(sourceReadback.lastSequence()).isEqualTo(2);
                        assertThat(sourceReadback.sourceVersion()).isEqualTo("source@v7");
                        assertThat(sourceReadback.sourceCursor()).isEqualTo(41L);
                        assertThat(sourceReadback.sourcePresentationTime()).isEqualTo(
                                SourcePresentationTime.unknown("synthetic source PTS unknown"));
                        assertThat(sourceReadback.clockDomainRef()).isEqualTo("camera.clock.v1");
                    }

                    StreamSession closed = streams.transition(draining, StreamState.CLOSED);
                    assertThat(closed.closedAt()).isNotNull();
                    assertThat(closed.finality()).isEqualTo(StreamFinality.UNKNOWN);
                    assertThat(streams.find("tenant-a", "stream-a")).contains(closed);
                    StreamSession unknownOpen = streams.create(new StreamSession(
                            "tenant-a", "stream-unknown", "principal-a", StreamKind.AUDIO,
                            "http-media-streaming", StreamState.OPEN, -1, 0, 1024, 0,
                            now.plusSeconds(120), now, now, null, Map.of(), 1), tokenHash);
                    StreamSession unknownConnected = streams.connect(
                            unknownOpen, tokenHash, Instant.now().plusSeconds(60));
                    StreamSession unknownPending = streams.beginFrame(
                            unknownConnected, 0, "attempt-unknown-frame");
                    StreamSession unknownDraining = streams.recordFrame(unknownPending, 0, 0, true);
                    StreamSession unknownClosed = streams.transition(unknownDraining, StreamState.CLOSED);
                    assertThat(unknownClosed.finality()).isEqualTo(StreamFinality.UNKNOWN);
                    assertThatThrownBy(() -> streams.recordFinalAcknowledgement(unknownDraining))
                            .isInstanceOf(UnsupportedOperationException.class);
                    StreamSession interruptedOpen = streams.create(new StreamSession(
                            "tenant-a", "stream-interrupted", "principal-a", StreamKind.AUDIO,
                            "http-media-streaming", StreamState.OPEN, -1, 0, 1024, 0,
                            now.plusSeconds(120), now, now, null, Map.of(), 1), tokenHash);
                    StreamSession interruptedConnected = streams.connect(
                            interruptedOpen, tokenHash, Instant.now().plusSeconds(60));
                    StreamSession interruptedPending = streams.beginFrame(
                            interruptedConnected, 0, "attempt-interrupted-frame");
                    try (PostgresqlMediaStreamSessionStore restartedStreams =
                                 new PostgresqlMediaStreamSessionStore()) {
                        assertThat(restartedStreams.find("tenant-a", "stream-a"))
                                .contains(closed);
                        assertThat(restartedStreams.find("tenant-a", "stream-unknown"))
                                .contains(unknownClosed);
                        assertThatThrownBy(() -> restartedStreams.connect(
                                interruptedPending, tokenHash, Instant.now().plusSeconds(60)))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("outcome is unknown");
                        StreamSession interruptedUnknown = restartedStreams
                                .find("tenant-a", "stream-interrupted").orElseThrow();
                        assertThat(interruptedUnknown.state()).isEqualTo(StreamState.FAILED);
                        assertThat(interruptedUnknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
                        assertThat(interruptedUnknown.inFlightSequence()).isZero();
                        assertThat(interruptedUnknown.inFlightAttemptId()).isEqualTo("attempt-interrupted-frame");
                        assertThatThrownBy(() -> restartedStreams.connect(
                                interruptedPending, tokenHash, Instant.now().plusSeconds(60)))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("outcome is unknown");
                        StreamSession interruptedUnknownAfterRetry = restartedStreams
                                .find("tenant-a", "stream-interrupted").orElseThrow();
                        assertThat(interruptedUnknownAfterRetry.state()).isEqualTo(StreamState.FAILED);
                        assertThat(interruptedUnknownAfterRetry.finality()).isEqualTo(StreamFinality.UNKNOWN);
                        assertThat(interruptedUnknownAfterRetry.inFlightSequence()).isZero();
                        assertThat(interruptedUnknownAfterRetry.inFlightAttemptId())
                                .isEqualTo("attempt-interrupted-frame");
                        assertThat(interruptedUnknownAfterRetry.version()).isEqualTo(interruptedUnknown.version());
                        assertThat(interruptedUnknownAfterRetry.acknowledgementRevision())
                                .isEqualTo(interruptedUnknown.acknowledgementRevision());
                        assertThatThrownBy(() -> restartedStreams.connect(
                                closed, tokenHash, Instant.now().plusSeconds(60)))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("cannot connect");
                    }

                    verifiesPhysicalRetentionDeletesBlobsAndDerivedRuntimeState(
                            environment, admin, bucket, artifacts, jobs, streams,
                            artifact, objectKey, replacementRunning, closed);
                    ProcessingJob unknownAccepted = new ProcessingJob(
                            "job-unknown", "request-unknown", "tenant-a", "principal-a",
                            artifact.artifactId(), JobType.VISION, "http-media-processing",
                            JobStatus.ACCEPTED, Instant.now().truncatedTo(ChronoUnit.MILLIS),
                            null, null, Map.of(), "", 1);
                    assertThat(jobs.create(unknownAccepted)).isEqualTo(unknownAccepted);
                    var unknownLease = jobs.claim(unknownAccepted, "worker-before-reconciliation",
                            Instant.now().plusSeconds(60));
                    ProcessingJob unknownFromLeased = new ProcessingJob(
                            unknownAccepted.jobId(), unknownAccepted.requestId(), unknownAccepted.tenantId(),
                            unknownAccepted.principalId(), unknownAccepted.artifactId(), unknownAccepted.jobType(),
                            unknownAccepted.providerId(), JobStatus.OUTCOME_UNKNOWN, unknownAccepted.createdAt(),
                            null, null, Map.of("reconciliation", "provider outcome unknown after runtime restart"),
                            "", 2);
                    assertThat(jobs.update(unknownAccepted, unknownFromLeased)).isEqualTo(unknownFromLeased);
                    assertThat(jobs.leaseValid(unknownLease)).isFalse();
                    assertThat(jobs.recoverable(10)).doesNotContain(unknownFromLeased);
                    assertThatThrownBy(() -> jobs.claim(
                            unknownFromLeased, "worker-after-restart", Instant.now().plusSeconds(60)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("cannot be leased");
                }
            }
        }
    }

    private static StreamSession createConnectedStream(
            PostgresqlMediaStreamSessionStore streams, String sessionId, String tokenHash, Instant createdAt) {
        return createConnectedStream(streams, sessionId, tokenHash, createdAt, null);
    }

    private static StreamSession createConnectedStream(
            PostgresqlMediaStreamSessionStore streams, String sessionId, String tokenHash, Instant createdAt,
            String clockDomainRef) {
        StreamSession opened = new StreamSession(
                "tenant-a", sessionId, "principal-a", StreamKind.VIDEO,
                "http-media-streaming", StreamState.OPEN, -1, 0, 1024, 0,
                createdAt.plusSeconds(120), createdAt, createdAt, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, clockDomainRef);
        StreamSession created = streams.create(opened, tokenHash);
        return streams.connect(created, tokenHash, Instant.now().plusSeconds(120));
    }

    private static void verifiesPhysicalRetentionDeletesBlobsAndDerivedRuntimeState(
            Map<String, String> environment,
            S3Client admin,
            String bucket,
            S3PostgresqlMediaArtifactStore artifacts,
            PostgresqlMediaJobStore jobs,
            PostgresqlMediaStreamSessionStore streams,
            MediaArtifact artifact,
            String artifactObjectKey,
            ProcessingJob running,
            StreamSession closed) throws Exception {
        byte[] abandonedBytes = wav("expired-abandoned-upload".getBytes(StandardCharsets.UTF_8));
        UploadSession abandoned = artifacts.begin(new UploadRequest(
                "tenant-expired", "principal-expired", "expired.wav", "audio/wav",
                abandonedBytes.length, sha256(abandonedBytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "expired-abandoned");
        artifacts.append("tenant-expired", abandoned.principalId(), abandoned.uploadId(), 0, abandonedBytes);

        Instant completedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        ProcessingJob completed = new ProcessingJob(
                running.jobId(), running.requestId(), running.tenantId(), running.principalId(),
                running.artifactId(), running.jobType(), running.providerId(), JobStatus.COMPLETED,
                running.createdAt(), running.startedAt(), completedAt,
                Map.of("derivedFaceCount", 2, "transcriptSummary", "sensitive-result"), "", running.version() + 1, "",
                running.requestFingerprint());
        assertThat(jobs.update(running, completed)).isEqualTo(completed);

        long expiredAt = Instant.now().minus(Duration.ofDays(2)).toEpochMilli();
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"))) {
            try (var statement = connection.prepareStatement(
                    "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
                statement.setLong(1, expiredAt);
                statement.setString(2, artifact.tenantId());
                statement.setString(3, artifact.artifactId());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            try (var statement = connection.prepareStatement(
                    "UPDATE media_upload_sessions SET expires_at=? WHERE tenant_id=? AND upload_id=?")) {
                statement.setLong(1, expiredAt);
                statement.setString(2, "tenant-expired");
                statement.setString(3, abandoned.uploadId());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            try (var statement = connection.prepareStatement(
                    "UPDATE media_processing_jobs SET completed_at=? WHERE tenant_id=? AND job_id=?")) {
                statement.setLong(1, expiredAt);
                statement.setString(2, completed.tenantId());
                statement.setString(3, completed.jobId());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            try (var statement = connection.prepareStatement(
                    "UPDATE media_stream_sessions SET closed_at=? WHERE tenant_id=? AND session_id=?")) {
                statement.setLong(1, expiredAt);
                statement.setString(2, closed.tenantId());
                statement.setString(3, closed.sessionId());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
        }

        Map<String, String> maintenanceEnvironment = new LinkedHashMap<>(environment);
        maintenanceEnvironment.put("MEDIA_PRIVACY_PURGE_BATCH_SIZE", "100");
        maintenanceEnvironment.put("MEDIA_JOB_RETENTION_DAYS", "1");
        maintenanceEnvironment.put("MEDIA_STREAM_RETENTION_DAYS", "1");
        try (PostgresqlMediaPrivacyMaintenance maintenance =
                     new PostgresqlMediaPrivacyMaintenance(maintenanceEnvironment)) {
            var report = maintenance.purgeExpired(Instant.now());
            assertThat(report.artifactsDeleted()).isEqualTo(1);
            assertThat(report.uploadsDeleted()).isEqualTo(2);
            assertThat(report.chunksDeleted()).isEqualTo(2);
            assertThat(report.jobsDeleted()).isEqualTo(1);
            assertThat(report.streamsDeleted()).isEqualTo(1);
        }

        assertThat(artifacts.artifact(artifact.tenantId(), artifact.artifactId())).isEmpty();
        assertThat(artifacts.upload("tenant-expired", abandoned.uploadId())).isEmpty();
        assertThat(jobs.find(completed.tenantId(), completed.jobId())).isEmpty();
        assertThat(streams.find(closed.tenantId(), closed.sessionId())).isEmpty();
        assertThat(admin.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).build()).contents())
                .noneMatch(object -> object.key().equals(artifactObjectKey))
                .noneMatch(object -> object.key().contains(abandoned.uploadId()));

        verifiesArtifactRenewalCannotRaceBlobDeletion(environment, admin, artifacts, bucket);
        verifiesActiveUploadCannotRaceChunkDeletion(environment, admin, artifacts, bucket);
        verifiesRetryReconcilesArtifactAfterObjectWasAlreadyDeleted(environment, admin, artifacts, bucket);
    }

    /** Injects a metadata-delete failure after S3 deletion, then verifies purge retry recovery. */
    private static void verifiesRetryReconcilesArtifactAfterObjectWasAlreadyDeleted(
            Map<String, String> environment,
            S3Client admin,
            S3PostgresqlMediaArtifactStore artifacts,
            String bucket) throws Exception {
        MediaArtifact artifact = upload(
                artifacts, wav("purge-retry-after-object-delete".getBytes(StandardCharsets.UTF_8)),
                "retry.wav", "audio/wav", "RESTRICTED", Duration.ofDays(30), Map.of());
        String key = objectKey(artifact.objectReference());
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var update = connection.prepareStatement(
                     "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
            update.setLong(1, Instant.now().minus(Duration.ofDays(2)).toEpochMilli());
            update.setString(2, artifact.tenantId());
            update.setString(3, artifact.artifactId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }

        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_media_artifact_delete BEFORE DELETE ON media_artifacts "
                    + "FOR EACH ROW CALL 'com.ghatana.media.provider.aws.MediaAwsPostgresqlRuntimeStateTest$"
                    + "FailArtifactDeleteTrigger'");
        }
        Map<String, String> maintenanceEnvironment = new LinkedHashMap<>(environment);
        try (PostgresqlMediaPrivacyMaintenance maintenance =
                     new PostgresqlMediaPrivacyMaintenance(maintenanceEnvironment)) {
            assertThatThrownBy(() -> maintenance.purgeExpired(Instant.now()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("purge expired Media artifact lineage");
        }
        assertThat(artifactRowExists(environment, artifact)).isTrue();
        assertThatThrownBy(() -> admin.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()))
                .isInstanceOf(software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);

        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER fail_media_artifact_delete");
        }
        try (PostgresqlMediaPrivacyMaintenance maintenance =
                     new PostgresqlMediaPrivacyMaintenance(maintenanceEnvironment)) {
            assertThat(maintenance.purgeExpired(Instant.now()).artifactsDeleted()).isEqualTo(1);
        }
        assertThat(artifactRowExists(environment, artifact)).isFalse();
        assertThatThrownBy(() -> admin.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()))
                .isInstanceOf(software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
    }

    /** Test-only H2 fault injection for the metadata half of the S3/PostgreSQL purge sequence. */
    public static final class FailArtifactDeleteTrigger implements org.h2.api.Trigger {
        @Override public void init(java.sql.Connection connection, String schemaName, String triggerName,
                                   String tableName, boolean before, int type) { }

        @Override public void fire(java.sql.Connection connection, Object[] oldRow, Object[] newRow)
                throws java.sql.SQLException {
            throw new java.sql.SQLException("injected metadata deletion failure");
        }

        @Override public void close() { }
        @Override public void remove() { }
    }

    private static boolean artifactRowExists(Map<String, String> environment, MediaArtifact artifact)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND artifact_id=?")) {
            statement.setString(1, artifact.tenantId());
            statement.setString(2, artifact.artifactId());
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1) == 1;
            }
        }
    }

    private static void verifiesArtifactRenewalCannotRaceBlobDeletion(
            Map<String, String> environment,
            S3Client admin,
            S3PostgresqlMediaArtifactStore artifacts,
            String bucket) throws Exception {
        MediaArtifact artifact = upload(
                artifacts, wav("renew-during-purge".getBytes(StandardCharsets.UTF_8)),
                "renew.wav", "audio/wav", "RESTRICTED", Duration.ofDays(30), Map.of());
        long expiredAt = Instant.now().minus(Duration.ofDays(2)).toEpochMilli();
        long renewedUntil = Instant.now().plus(Duration.ofDays(30)).toEpochMilli();
        String jdbcUrl = environment.get("MEDIA_POSTGRES_JDBC_URL");
        // Commit the expired state first so the purge's initial candidate scan can see it.
        try (var expire = DriverManager.getConnection(jdbcUrl);
             var update = expire.prepareStatement(
                     "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
            update.setLong(1, expiredAt);
            update.setString(2, artifact.tenantId());
            update.setString(3, artifact.artifactId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }

        try (var renewal = DriverManager.getConnection(jdbcUrl)) {
            renewal.setAutoCommit(false);
            try (var update = renewal.prepareStatement(
                    "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
                update.setLong(1, renewedUntil);
                update.setString(2, artifact.tenantId());
                update.setString(3, artifact.artifactId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            // Prove the same non-locking candidate scan used by purge still observes the
            // committed expired version while the renewal transaction has an uncommitted future
            // expiry. This makes the ordering precondition explicit for the concurrency check.
            try (var scan = DriverManager.getConnection(jdbcUrl);
                 var candidates = scan.prepareStatement(
                         "SELECT tenant_id,artifact_id FROM media_artifacts "
                                 + "WHERE tenant_id=? AND artifact_id=? AND expires_at<=? "
                                 + "ORDER BY expires_at LIMIT ?")) {
                candidates.setString(1, artifact.tenantId());
                candidates.setString(2, artifact.artifactId());
                candidates.setLong(3, Instant.now().toEpochMilli());
                candidates.setInt(4, 100);
                try (var rows = candidates.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("tenant_id")).isEqualTo(artifact.tenantId());
                    assertThat(rows.getString("artifact_id")).isEqualTo(artifact.artifactId());
                }
            }

            Map<String, String> maintenanceEnvironment = new LinkedHashMap<>(environment);
            maintenanceEnvironment.put("MEDIA_PRIVACY_PURGE_BATCH_SIZE", "100");
            try (PostgresqlMediaPrivacyMaintenance maintenance =
                         new PostgresqlMediaPrivacyMaintenance(maintenanceEnvironment);
                 ExecutorService executor = Executors.newSingleThreadExecutor()) {
                Future<?> purge = executor.submit(() -> maintenance.purgeExpired(Instant.now()));
                // The purge first sees the committed expired value, then must wait on this row
                // lock before it can remove the object. Under the former implementation it
                // deleted the S3 object while waiting on the later metadata DELETE.
                awaitBlockedStatement(jdbcUrl,
                        "SELECT OBJECT_REFERENCE,LEGAL_HOLD,EXPIRES_AT,SHA256 FROM MEDIA_ARTIFACTS");
                assertThat(admin.headObject(HeadObjectRequest.builder()
                        .bucket(bucket).key(objectKey(artifact.objectReference())).build()).contentLength())
                        .isGreaterThan(0);
                renewal.commit();
                purge.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                renewal.rollback();
                throw failure;
            }
        }
        assertThat(artifacts.artifact(artifact.tenantId(), artifact.artifactId())).isPresent();
        assertThat(admin.headObject(HeadObjectRequest.builder()
                .bucket(bucket).key(objectKey(artifact.objectReference())).build()).contentLength())
                .isGreaterThan(0);
    }

    private static String objectKey(String objectReference) {
        return java.net.URI.create(objectReference).getPath().substring(1);
    }

    private static void awaitBlockedStatement(String jdbcUrl, String statementFragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String pattern = "%" + statementFragment.toLowerCase(java.util.Locale.ROOT) + "%";
        while (System.nanoTime() < deadline) {
            try (var connection = DriverManager.getConnection(jdbcUrl);
                 var statement = connection.prepareStatement(
                         "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS "
                                 + "WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE ?")) {
                statement.setString(1, pattern);
                try (var result = statement.executeQuery()) {
                    result.next();
                    if (result.getInt(1) > 0) return;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for purge to block on SQL: " + statementFragment);
    }

    private static void verifiesActiveUploadCannotRaceChunkDeletion(
            Map<String, String> environment,
            S3Client admin,
            S3PostgresqlMediaArtifactStore artifacts,
            String bucket) throws Exception {
        byte[] chunk = wav("active-finalization-chunk".getBytes(StandardCharsets.UTF_8));
        UploadSession upload = artifacts.begin(new UploadRequest(
                "tenant-active-finalization", "principal-active-finalization", "finalizing.wav",
                "audio/wav", chunk.length, sha256(chunk), "RESTRICTED",
                Duration.ofDays(30), Map.of()), "active-finalization");
        artifacts.append(upload.tenantId(), upload.principalId(), upload.uploadId(), 0, chunk);

        String jdbcUrl = environment.get("MEDIA_POSTGRES_JDBC_URL");
        String chunkObjectKey;
        try (var connection = DriverManager.getConnection(jdbcUrl);
             var statement = connection.prepareStatement(
                     "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
            statement.setString(1, upload.tenantId());
            statement.setString(2, upload.uploadId());
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                chunkObjectKey = rows.getString("object_key");
            }
        }

        long expiredAt = Instant.now().minus(Duration.ofDays(2)).toEpochMilli();
        try (var expire = DriverManager.getConnection(jdbcUrl);
             var update = expire.prepareStatement(
                     "UPDATE media_upload_sessions SET expires_at=? WHERE tenant_id=? AND upload_id=?")) {
            update.setLong(1, expiredAt);
            update.setString(2, upload.tenantId());
            update.setString(3, upload.uploadId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }

        long renewedUntil = Instant.now().plus(Duration.ofDays(30)).toEpochMilli();
        long finalizationStarted = Instant.now().toEpochMilli();
        try (var finalization = DriverManager.getConnection(jdbcUrl)) {
            finalization.setAutoCommit(false);
            try (var update = finalization.prepareStatement(
                    "UPDATE media_upload_sessions SET expires_at=?,status='FINALIZING',"
                            + "finalization_started_at=? WHERE tenant_id=? AND upload_id=?")) {
                update.setLong(1, renewedUntil);
                update.setLong(2, finalizationStarted);
                update.setString(3, upload.tenantId());
                update.setString(4, upload.uploadId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            // Verify the purge's non-locking candidate predicate sees the committed expired OPEN
            // state despite this transaction's uncommitted future expiry and FINALIZING state.
            try (var scan = DriverManager.getConnection(jdbcUrl);
                 var candidates = scan.prepareStatement(
                         "SELECT tenant_id,upload_id FROM media_upload_sessions "
                                 + "WHERE tenant_id=? AND upload_id=? AND expires_at<=? "
                                 + "AND (status<>'FINALIZING' OR finalization_started_at<=?) "
                                 + "ORDER BY expires_at LIMIT ?")) {
                candidates.setString(1, upload.tenantId());
                candidates.setString(2, upload.uploadId());
                candidates.setLong(3, Instant.now().toEpochMilli());
                candidates.setLong(4, Instant.now().minus(Duration.ofMinutes(15)).toEpochMilli());
                candidates.setInt(5, 100);
                try (var rows = candidates.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("tenant_id")).isEqualTo(upload.tenantId());
                    assertThat(rows.getString("upload_id")).isEqualTo(upload.uploadId());
                }
            }

            Map<String, String> maintenanceEnvironment = new LinkedHashMap<>(environment);
            maintenanceEnvironment.put("MEDIA_PRIVACY_PURGE_BATCH_SIZE", "100");
            try (PostgresqlMediaPrivacyMaintenance maintenance =
                         new PostgresqlMediaPrivacyMaintenance(maintenanceEnvironment);
                 ExecutorService executor = Executors.newSingleThreadExecutor()) {
                Future<?> purge = executor.submit(() -> maintenance.purgeExpired(Instant.now()));
                // The prior implementation deleted this object before waiting on the locked
                // upload row during metadata deletion. The fenced path waits before deleting it.
                awaitBlockedStatement(jdbcUrl,
                        "SELECT EXPIRES_AT,STATUS,FINALIZATION_STARTED_AT,EXPECTED_SHA256 FROM MEDIA_UPLOAD_SESSIONS");
                assertThat(admin.headObject(HeadObjectRequest.builder()
                        .bucket(bucket).key(chunkObjectKey).build()).contentLength()).isEqualTo((long) chunk.length);
                finalization.commit();
                purge.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                finalization.rollback();
                throw failure;
            }
        }
        assertThat(admin.headObject(HeadObjectRequest.builder()
                .bucket(bucket).key(chunkObjectKey).build()).contentLength()).isEqualTo((long) chunk.length);
        assertThat(artifacts.upload(upload.tenantId(), upload.uploadId())).isPresent();
    }

    private static void verifiesExactLineageVersions(String jdbcUrl) throws Exception {
        String tenant = "tenant-version-ledger";
        String principal = "principal-version-ledger";
        String lineage = "artifact-history";
        String digest = "1".repeat(64);
        String legacy = "sha256:" + digest;
        String first = "av1_" + "a".repeat(124);
        String second = "av1_" + "b".repeat(124);
        try (var connection = DriverManager.getConnection(jdbcUrl);
             var insert = connection.prepareStatement("""
                     INSERT INTO media_dev_artifact_versions (tenant_id, principal_id, lineage_id, version_number,
                         artifact_id, artifact_version_id, content_sha256, size_bytes, probe_json, created_at)
                     VALUES (?, ?, ?, 1, 'legacy-artifact', ?, ?, 1, '{}', CURRENT_TIMESTAMP)
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, principal);
            insert.setString(3, lineage);
            insert.setString(4, legacy);
            insert.setString(5, digest);
            insert.executeUpdate();
        }

        try (var ledger = new PostgresqlMediaArtifactVersionLedger()) {
            var registered = ledger.register(tenant, principal, lineage, "artifact-a", first, digest, 1, "{}");
            assertThat(registered.version().parentArtifactVersionId()).isEqualTo(legacy);
            assertThat(registered.deduplicated()).isFalse();
            assertThat(ledger.register(tenant, principal, lineage, "artifact-a", first, digest, 1, "{}").deduplicated())
                    .isTrue();
            assertThat(ledger.register(tenant, principal, lineage, "artifact-b", second, digest, 1, "{}")
                    .version().parentArtifactVersionId()).isEqualTo(first);
            assertThat(ledger.find(tenant, principal, lineage, legacy).orElseThrow().artifactId())
                    .isEqualTo("legacy-artifact");
            assertThat(ledger.find(tenant, principal, lineage, first).orElseThrow().artifactId()).isEqualTo("artifact-a");
            assertThatThrownBy(() -> ledger.register(tenant, principal, lineage, "different", first, digest, 1, "{}"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different immutable");
            assertThatThrownBy(() -> ledger.register(tenant, principal, lineage, "digest-only", legacy, digest, 1, "{}"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(ledger.versions(tenant, principal, lineage)).hasSize(3);
        }
    }

    private static void verifiesFailedAppendRemovesUnownedChunk(
            Map<String, String> environment,
            S3Client admin,
            String bucket,
            S3PostgresqlMediaArtifactStore artifacts) throws Exception {
        byte[] bytes = wav("rollback-cleanup".getBytes(StandardCharsets.UTF_8));
        UploadSession upload = artifacts.begin(new UploadRequest(
                "tenant-rollback", "principal-rollback", "rollback.wav", "audio/wav", bytes.length,
                sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of("source", "rollback")), "rollback-upload");
        String jdbcUrl = environment.get("MEDIA_POSTGRES_JDBC_URL");
        try (var connection = DriverManager.getConnection(jdbcUrl);
             var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE media_upload_sessions ADD CONSTRAINT "
                    + "media_chunk_progress_guard CHECK (next_chunk_index = 0)");
        }
        try {
            assertThatThrownBy(() -> artifacts.append(
                    "tenant-rollback", upload.principalId(), upload.uploadId(), 0, bytes))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("append Media upload chunk");
        } finally {
            try (var connection = DriverManager.getConnection(jdbcUrl);
                 var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE media_upload_sessions DROP CONSTRAINT "
                        + "media_chunk_progress_guard");
            }
        }

        UploadSession unchanged = artifacts.upload("tenant-rollback", upload.uploadId()).orElseThrow();
        assertThat(unchanged.bytesReceived()).isZero();
        assertThat(unchanged.nextChunkIndex()).isZero();
        assertThat(admin.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).build()).contents())
                .noneMatch(object -> object.key().contains(upload.uploadId()));
    }

    private static void verifiesGovernedByteDeduplication(
            S3PostgresqlMediaArtifactStore artifacts) throws Exception {
        byte[] bytes = wav("governed-deduplication".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> metadata = Map.of("source", "dedup", "consent", "verified");
        MediaArtifact original = upload(
                artifacts, bytes, "dedup.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(30), metadata);
        MediaArtifact compatible = upload(
                artifacts, bytes, "dedup.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(29), metadata);
        assertThat(compatible.artifactId()).isEqualTo(original.artifactId());

        assertConflict(artifacts, bytes, "different.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(29), metadata, "fileName");
        assertConflict(artifacts, bytes, "dedup.wav", "audio/x-wav",
                "RESTRICTED", Duration.ofDays(29), metadata, "contentType");
        assertConflict(artifacts, bytes, "dedup.wav", "audio/wav",
                "INTERNAL", Duration.ofDays(29), metadata, "classification");
        assertConflict(artifacts, bytes, "dedup.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(29), Map.of("source", "other"), "metadata");
        assertConflict(artifacts, bytes, "dedup.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(31), metadata, "retention");
    }

    private static void verifiesConcurrentGovernedByteDeduplication(
            S3PostgresqlMediaArtifactStore artifacts) throws Exception {
        byte[] bytes = wav("concurrent-governed-deduplication".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> metadata = Map.of("source", "concurrent-dedup", "consent", "verified");
        UploadSession first = prepareUpload(
                artifacts, bytes, "concurrent.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(30), metadata);
        UploadSession second = prepareUpload(
                artifacts, bytes, "concurrent.wav", "audio/wav",
                "RESTRICTED", Duration.ofDays(30), metadata);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<MediaArtifact> firstResult = executor.submit(
                    () -> completeAfterBarrier(artifacts, first, ready, start));
            Future<MediaArtifact> secondResult = executor.submit(
                    () -> completeAfterBarrier(artifacts, second, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            MediaArtifact firstArtifact = firstResult.get(60, TimeUnit.SECONDS);
            MediaArtifact secondArtifact = secondResult.get(60, TimeUnit.SECONDS);
            assertThat(secondArtifact.artifactId()).isEqualTo(firstArtifact.artifactId());
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static MediaArtifact completeAfterBarrier(
            S3PostgresqlMediaArtifactStore artifacts,
            UploadSession upload,
            CountDownLatch ready,
            CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent Media deduplication barrier timed out");
        }
        return artifacts.complete("tenant-dedup", upload.principalId(), upload.uploadId());
    }

    private static UploadSession prepareUpload(
            S3PostgresqlMediaArtifactStore artifacts,
            byte[] bytes,
            String fileName,
            String contentType,
            String classification,
            Duration retention,
            Map<String, Object> metadata) throws Exception {
        UploadSession upload = artifacts.begin(new UploadRequest(
                "tenant-dedup", "principal-dedup", fileName, contentType, bytes.length, sha256(bytes),
                classification, retention, metadata), java.util.UUID.randomUUID().toString());
        artifacts.append("tenant-dedup", upload.principalId(), upload.uploadId(), 0, bytes);
        return upload;
    }

    private static MediaArtifact upload(
            S3PostgresqlMediaArtifactStore artifacts,
            byte[] bytes,
            String fileName,
            String contentType,
            String classification,
            Duration retention,
            Map<String, Object> metadata) throws Exception {
        UploadSession upload = prepareUpload(
                artifacts, bytes, fileName, contentType, classification, retention, metadata);
        return artifacts.complete("tenant-dedup", upload.principalId(), upload.uploadId());
    }

    private static void assertConflict(
            S3PostgresqlMediaArtifactStore artifacts,
            byte[] bytes,
            String fileName,
            String contentType,
            String classification,
            Duration retention,
            Map<String, Object> metadata,
            String expectedField) throws Exception {
        UploadSession upload = prepareUpload(
                artifacts, bytes, fileName, contentType, classification, retention, metadata);
        assertThatThrownBy(() -> artifacts.complete("tenant-dedup", upload.principalId(), upload.uploadId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("governed metadata")
                .hasMessageContaining(expectedField);
    }

    private static void assertMalformedSttSnapshotsRejected(
            PostgresqlMediaJobStore jobs,
            Map<String, String> environment,
            ProcessingJob original,
            ProcessingJob replay,
            SttSubmissionSnapshot requestedSnapshot) throws Exception {
        String retainedSnapshot;
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var query = connection.prepareStatement(
                     "SELECT stt_request_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, original.tenantId());
            query.setString(2, original.jobId());
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                retainedSnapshot = row.getString(1);
            }
        }
        String validV2 = "\"version\":\"media.stt-request-snapshot.v2\","
                + "\"customGlossaryRef\":\"glossary:en:v3\",\"fillerRetakeCandidates\":false,"
                + "\"rightsDecisionId\":\"rights\",\"policyDecisionId\":\"policy\","
                + "\"policyVersion\":\"policy-v2\",\"consentDecisionId\":\"consent\","
                + "\"sourceClockEvidenceRef\":\"source-clock\",\"revocationEpoch\":%s";
        try {
            for (String malformed : java.util.List.of(
                    "",
                    "{\"version\":false,\"customGlossaryRef\":null,\"fillerRetakeCandidates\":false}",
                    "{\"version\":\"media.stt-request-snapshot.v1\",\"customGlossaryRef\":null,"
                            + "\"fillerRetakeCandidates\":false,\"rightsDecisionId\":\"unexpected\"}",
                    "{" + validV2.formatted("1.5") + "}",
                    "{" + validV2.formatted("-1") + "}",
                    "{" + validV2.formatted("9223372036854775808") + "}")) {
                updateSttSnapshot(environment, original, malformed);
                assertThatThrownBy(() -> jobs.create(
                        replay, original.requestFingerprint(), requestedSnapshot))
                        .isInstanceOf(IllegalStateException.class);
            }
        } finally {
            updateSttSnapshot(environment, original, retainedSnapshot);
        }
    }

    private static void updateSttSnapshot(
            Map<String, String> environment, ProcessingJob job, String snapshot) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var update = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET stt_request_snapshot=? WHERE tenant_id=? AND job_id=?")) {
            update.setString(1, snapshot);
            update.setString(2, job.tenantId());
            update.setString(3, job.jobId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }


    private static byte[] wav(byte[] payload) {
        byte[] out = new byte[payload.length + 12];
        out[0] = 'R'; out[1] = 'I'; out[2] = 'F'; out[3] = 'F';
        int size = payload.length + 4;
        out[4] = (byte) size; out[5] = (byte) (size >> 8); out[6] = (byte) (size >> 16); out[7] = (byte) (size >> 24);
        out[8] = 'W'; out[9] = 'A'; out[10] = 'V'; out[11] = 'E';
        System.arraycopy(payload, 0, out, 12, payload.length);
        return out;
    }

    private static void wavHeader(byte[] bytes) {
        bytes[0] = 'R'; bytes[1] = 'I'; bytes[2] = 'F'; bytes[3] = 'F';
        bytes[8] = 'W'; bytes[9] = 'A'; bytes[10] = 'V'; bytes[11] = 'E';
    }
    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
