package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaOperationDeadline;
import org.junit.jupiter.api.Test;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Local S3-compatible/PostgreSQL checks; these do not qualify AWS or production storage. */
@Testcontainers(disabledWithoutDocker = true)
class S3PostgresqlMediaArtifactAdmissionTest {
    @Container
    static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    @Test
    void rejectsPathComponentsAndControlCharactersInDisplayName() {
        assertThat(S3PostgresqlMediaArtifactStore.safeFileName("clip-final.mp4"))
                .isEqualTo("clip-final.mp4");
        assertThat(S3PostgresqlMediaArtifactStore.safeFileName("clip\r\nfinal.mp4"))
                .isEqualTo("clip__final.mp4");
        for (String input : new String[] {"../clip.mp4", "folder/clip.mp4", "folder\\clip.mp4", "C:clip.mp4", ".."}) {
            assertThatThrownBy(() -> S3PostgresqlMediaArtifactStore.safeFileName(input))
                    .as("reject path-like filename %s", input)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void versionPinnedLookupIsTenantScopedAndRequiresTheCapturedDigest() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var artifact = upload(store, bytes, "captured.png");
            assertThat(store.artifact("tenant-a", artifact.artifactId(), artifact.version()))
                    .contains(artifact);
            assertThat(store.artifact("tenant-a", artifact.artifactId(),
                    new ArtifactVersion("sha256:" + "0".repeat(64)))).isEmpty();
            assertThat(store.artifact("tenant-b", artifact.artifactId(), artifact.version())).isEmpty();
        });
    }

    @Test
    void contentReadStreamsOnlyOwnedExactVersionAndReturnsReceiptAfterFullDigestCheck() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var artifact = upload(store, bytes, "content-read.png");

            ByteArrayOutputStream valid = new ByteArrayOutputStream();
            var receipt = store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), valid, bytes.length).orElseThrow();
            assertThat(valid.toByteArray()).containsExactly(bytes);
            assertThat(receipt.version()).isEqualTo(artifact.version());
            assertThat(receipt.sha256()).isEqualTo(artifact.sha256());
            assertThat(receipt.bytesCopied()).isEqualTo(bytes.length);

            ByteArrayOutputStream wrongPrincipal = new ByteArrayOutputStream();
            assertThat(store.copyContent("tenant-a", "principal-b", artifact.artifactId(),
                    artifact.version(), wrongPrincipal, bytes.length)).isEmpty();
            assertThat(wrongPrincipal.size()).isZero();

            ByteArrayOutputStream wrongTenant = new ByteArrayOutputStream();
            assertThat(store.copyContent("tenant-b", "principal-a", artifact.artifactId(),
                    artifact.version(), wrongTenant, bytes.length)).isEmpty();
            assertThat(wrongTenant.size()).isZero();

            ByteArrayOutputStream staleVersion = new ByteArrayOutputStream();
            assertThat(store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                    new ArtifactVersion("sha256:" + "0".repeat(64)), staleVersion, bytes.length)).isEmpty();
            assertThat(staleVersion.size()).isZero();

            ByteArrayOutputStream tooSmall = new ByteArrayOutputStream();
            assertThatThrownBy(() -> store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), tooSmall, bytes.length - 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("MEDIA_ARTIFACT_READ_LIMIT");
            assertThat(tooSmall.size()).isZero();

            String prefix = "s3://" + bucket + "/";
            String objectReference = artifact.objectReference();
            assertThat(objectReference).startsWith(prefix);
            byte[] altered = Arrays.copyOf(bytes, bytes.length);
            altered[altered.length - 1] ^= 0x01;
            admin.putObject(PutObjectRequest.builder().bucket(bucket)
                            .key(objectReference.substring(prefix.length()))
                            .contentLength((long) altered.length).build(), RequestBody.fromBytes(altered));

            ByteArrayOutputStream corrupted = new ByteArrayOutputStream();
            long stagedBeforeCorruptRead = stagedReadFileCount();
            assertThatThrownBy(() -> store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), corrupted, bytes.length))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("immutable version");
            assertThat(corrupted.size()).isZero();
            assertThat(stagedReadFileCount()).isEqualTo(stagedBeforeCorruptRead);

            byte[] oversized = Arrays.copyOf(bytes, bytes.length + 1);
            admin.putObject(PutObjectRequest.builder().bucket(bucket)
                            .key(objectReference.substring(prefix.length()))
                            .contentLength((long) oversized.length).build(), RequestBody.fromBytes(oversized));
            ByteArrayOutputStream inconsistent = new ByteArrayOutputStream();
            long stagedBeforeOversizedRead = stagedReadFileCount();
            assertThatThrownBy(() -> store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), inconsistent, bytes.length + 1L))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("immutable byte ceiling");
            assertThat(inconsistent.size()).isZero();
            assertThat(stagedReadFileCount()).isEqualTo(stagedBeforeOversizedRead);
        });
    }

    @Test
    void concurrentFencedReadsDoNotRequireASecondPoolConnection() throws Exception {
        // The deadline guard uses PostgreSQL transaction-local statement timeouts.
        try (var postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))) {
            postgres.start();
            withStore(4, postgres, (store, admin, bucket, environment) -> {
            byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var artifact = upload(store, bytes, "concurrent-read.png");
            int readers = 16;
            var start = new CyclicBarrier(readers);
            var executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                var results = new ArrayList<java.util.concurrent.Future<byte[]>>();
                for (int i = 0; i < readers; i++) {
                    boolean bounded = i % 2 == 0;
                    results.add(executor.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        var output = new ByteArrayOutputStream();
                        long began = System.nanoTime();
                        MediaOperationDeadline deadline = () -> Duration.ofMinutes(2).toNanos()
                                - (System.nanoTime() - began);
                        var receipt = (bounded
                                ? store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                                        artifact.version(), output, bytes.length, deadline)
                                : store.copyContent("tenant-a", "principal-a", artifact.artifactId(),
                                        artifact.version(), output, bytes.length)).orElseThrow();
                        assertThat(receipt.sha256()).isEqualTo(artifact.sha256());
                        return output.toByteArray();
                    }));
                }
                for (var result : results) assertThat(result.get(45, TimeUnit.SECONDS)).containsExactly(bytes);
            } finally {
                executor.shutdownNow();
            }
            });
        }
    }

    @Test
    void cleanScanRemainsRecordedWhenDuplicateArtifactMetadataConflicts() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var original = upload(store, bytes, "original.png");
            var conflictingUpload = store.begin(new UploadRequest("tenant-a", "principal-a", "renamed.png",
                    "image/png", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()),
                    "begin-conflicting-duplicate");
            store.append("tenant-a", "principal-a", conflictingUpload.uploadId(), 0, bytes);

            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", conflictingUpload.uploadId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media artifact byte identity conflicts with governed metadata: fileName");

            assertThat(store.upload("tenant-a", conflictingUpload.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);
            String duplicateChunkKey;
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=? AND chunk_index=0")) {
                query.setString(1, "tenant-a");
                query.setString(2, conflictingUpload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    duplicateChunkKey = row.getString(1);
                    assertThat(row.next()).isFalse();
                }
            }

            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT scan_status,scan_policy_version,scanner_id,scanned_at FROM media_upload_sessions "
                                 + "WHERE tenant_id=? AND upload_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, conflictingUpload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("scan_status")).isEqualTo("CLEAN");
                    assertThat(row.getString("scan_policy_version"))
                            .isEqualTo("integrity-container-eicar-candidate/v1");
                    assertThat(row.getString("scanner_id"))
                            .isEqualTo("media-development-integrity-candidate/0.1-development");
                    assertThat(row.getObject("scanned_at")).isNotNull();
                }
            }

            String expectedDuplicateFinalKey = "media-runtime/quarantine/finalized/"
                    + MediaArtifactObjectOwnership.opaque("tenant-a") + "/" + conflictingUpload.uploadId()
                    + "/" + sha256(bytes);
            String originalFinalKey = original.objectReference().substring(("s3://" + bucket + "/").length());
            assertThat(admin.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).build()).contents())
                    .extracting(software.amazon.awssdk.services.s3.model.S3Object::key)
                    .containsExactlyInAnyOrder(originalFinalKey, expectedDuplicateFinalKey, duplicateChunkKey);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND sha256=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, sha256(bytes));
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isEqualTo(1);
                }
            }
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, conflictingUpload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isEqualTo(1);
                }
            }
        });
    }

    @Test
    void corruptedStoredChunkCannotBecomeAnAvailableArtifact() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = "verified on append but changed before finalization".getBytes(StandardCharsets.UTF_8);
            var upload = store.begin(new UploadRequest("tenant-a", "principal-a", "corrupt.bin",
                    "application/octet-stream", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-corrupt");
            store.append("tenant-a", "principal-a", upload.uploadId(), 0, bytes);
            String chunkKey;
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=? AND chunk_index=0")) {
                query.setString(1, "tenant-a");
                query.setString(2, upload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    chunkKey = row.getString(1);
                }
            }
            byte[] altered = Arrays.copyOf(bytes, bytes.length);
            altered[0] ^= 0x01;
            admin.putObject(PutObjectRequest.builder().bucket(bucket).key(chunkKey)
                            .contentLength((long) altered.length).build(), RequestBody.fromBytes(altered));

            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", upload.uploadId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("integrity verification");
            assertThat(store.upload("tenant-a", upload.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND sha256=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, sha256(bytes));
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isZero();
                }
            }
        });
    }

    @Test
    void extensionSpoofIsDurablyRejectedBeforeArtifactRegistration() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = "#!/bin/sh\necho should not be catalogued as a png\n"
                    .getBytes(StandardCharsets.UTF_8);
            var upload = store.begin(new UploadRequest("tenant-a", "principal-a", "cover.png",
                    "image/png", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-spoof");
            store.append("tenant-a", "principal-a", upload.uploadId(), 0, bytes);

            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", upload.uploadId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SIGNATURE_MISMATCH");
            assertThat(store.upload("tenant-a", upload.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.ABORTED);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT state,detected_format FROM media_artifact_format_verifications "
                                 + "WHERE tenant_id=? AND upload_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, upload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("state")).isEqualTo("SIGNATURE_MISMATCH");
                    assertThat(row.getString("detected_format")).isEqualTo("unknown");
                }
            }
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND sha256=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, sha256(bytes));
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isZero();
                }
            }
        });
    }

    @Test
    void unsupportedFormatIsRejectedAndNeverRegisteredAsAvailable() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = "opaque but checksum-correct payload".getBytes(StandardCharsets.US_ASCII);
            var upload = store.begin(new UploadRequest("tenant-a", "principal-a", "payload.bin",
                    "application/octet-stream", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-unsupported");
            store.append("tenant-a", "principal-a", upload.uploadId(), 0, bytes);

            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", upload.uploadId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SIGNATURE_UNRECOGNIZED");
            assertThat(store.upload("tenant-a", upload.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.ABORTED);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT state,artifact_id FROM media_artifact_format_verifications "
                                 + "WHERE tenant_id=? AND upload_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, upload.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("state")).isEqualTo("SIGNATURE_UNRECOGNIZED");
                    assertThat(row.getString("artifact_id")).isNull();
                }
            }
            assertThat(store.artifact("tenant-a", "missing-artifact")).isEmpty();
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND sha256=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, sha256(bytes));
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isZero();
                }
            }
        });
    }

    @Test
    void artifactReadsRequirePersistedSignatureMatchState() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var session = store.begin(new UploadRequest("tenant-a", "principal-a", "image.png",
                    "image/png", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-reads");
            store.append("tenant-a", "principal-a", session.uploadId(), 0, bytes);
            var artifact = store.complete("tenant-a", "principal-a", session.uploadId());
            assertThat(store.artifact("tenant-a", artifact.artifactId())).contains(artifact);

            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var update = connection.prepareStatement(
                         "UPDATE media_artifact_format_verifications SET state='SIGNATURE_UNRECOGNIZED' "
                                 + "WHERE tenant_id=? AND upload_id=?")) {
                update.setString(1, "tenant-a");
                update.setString(2, session.uploadId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            assertThat(store.artifact("tenant-a", artifact.artifactId())).isEmpty();
            assertThat(store.artifact("tenant-a", artifact.artifactId(), artifact.version())).isEmpty();
            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", session.uploadId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("lacks an admitted signature state");
        });
    }

    @Test
    void knownSignatureVerificationIsDurableAndRecordsOnlyItsNarrowClaim() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] pngHeader = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var upload = store.begin(new UploadRequest("tenant-a", "principal-a", "image.png",
                    "image/png", pngHeader.length, sha256(pngHeader), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-known-sig");
            store.append("tenant-a", "principal-a", upload.uploadId(), 0, pngHeader);
            var artifact = store.complete("tenant-a", "principal-a", upload.uploadId());
            assertThat(artifact.version().value()).isEqualTo("sha256:" + sha256(pngHeader));
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT policy_version,state,detected_format FROM media_artifact_format_verifications "
                                 + "WHERE tenant_id=? AND upload_id=? AND artifact_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, upload.uploadId());
                query.setString(3, artifact.artifactId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("policy_version")).isEqualTo("media-signature-consistency-v1");
                    assertThat(row.getString("state")).isEqualTo("SIGNATURE_MATCH");
                    assertThat(row.getString("detected_format")).isEqualTo("png");
                }
            }
        });
    }

    @Test
    void uploadPurgeRetainsArtifactAdmissionAndRemovesUnboundRejections() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
            var good = store.begin(new UploadRequest("tenant-a", "principal-a", "retained.png",
                    "image/png", png.length, sha256(png), "RESTRICTED", Duration.ofDays(1), Map.of()), "retained");
            store.append("tenant-a", "principal-a", good.uploadId(), 0, png);
            var artifact = store.complete("tenant-a", "principal-a", good.uploadId());
            byte[] invalid = "not a png".getBytes(StandardCharsets.UTF_8);
            var bad = store.begin(new UploadRequest("tenant-a", "principal-a", "bad.png",
                    "image/png", invalid.length, sha256(invalid), "RESTRICTED", Duration.ofDays(1), Map.of()), "rejected");
            store.append("tenant-a", "principal-a", bad.uploadId(), 0, invalid);
            assertThatThrownBy(() -> store.complete("tenant-a", "principal-a", bad.uploadId()))
                    .isInstanceOf(IllegalStateException.class);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var expire = connection.prepareStatement(
                         "UPDATE media_upload_sessions SET expires_at=? WHERE tenant_id=? AND upload_id IN (?,?)")) {
                expire.setLong(1, System.currentTimeMillis() - 1000);
                expire.setString(2, "tenant-a");
                expire.setString(3, good.uploadId());
                expire.setString(4, bad.uploadId());
                assertThat(expire.executeUpdate()).isEqualTo(2);
            }
            try (var maintenance = new PostgresqlMediaPrivacyMaintenance(environment)) {
                assertThat(maintenance.purgeExpired(java.time.Instant.now()).uploadsDeleted()).isEqualTo(2);
            }
            assertThat(store.upload("tenant-a", good.uploadId())).isEmpty();
            assertThat(store.artifact("tenant-a", artifact.artifactId())).contains(artifact);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
                 var query = connection.prepareStatement(
                         "SELECT state,artifact_id FROM media_artifact_format_verifications WHERE tenant_id=? AND upload_id=?")) {
                query.setString(1, "tenant-a");
                query.setString(2, good.uploadId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo("SIGNATURE_MATCH");
                    assertThat(row.getString(2)).isEqualTo(artifact.artifactId());
                }
                query.setString(2, bad.uploadId());
                try (var row = query.executeQuery()) { assertThat(row.next()).isFalse(); }
                try (var delete = connection.prepareStatement(
                        "DELETE FROM media_artifacts WHERE tenant_id=? AND artifact_id=?")) {
                    delete.setString(1, "tenant-a");
                    delete.setString(2, artifact.artifactId());
                    assertThat(delete.executeUpdate()).isEqualTo(1);
                }
                query.setString(2, good.uploadId());
                try (var row = query.executeQuery()) { assertThat(row.next()).isFalse(); }
            }
        });
    }

    @Test
    void deliveryPackageAbortIsExactAttemptScopedAndReplaySafe() throws Exception {
        withStore((store, admin, bucket, environment) -> {
            String tenant = "tenant-delivery-abort";
            String principal = "principal-delivery-abort";
            String workspace = "workspace-delivery-abort-test";
            byte[] firstBytes = "private attempt one".getBytes(StandardCharsets.UTF_8);
            byte[] secondBytes = "private attempt two".getBytes(StandardCharsets.UTF_8);
            String firstAttempt = MediaAttemptId.fromPersistedKey(tenant, "job-delivery-abort", 1);
            String secondAttempt = MediaAttemptId.fromPersistedKey(tenant, "job-delivery-abort", 2);
            UploadRequest firstRequest = deliveryRequest(tenant, principal, firstAttempt, firstBytes);
            UploadRequest secondRequest = deliveryRequest(tenant, principal, secondAttempt, secondBytes);
            String firstKey = deliveryIdempotencyKey(firstAttempt);
            String secondKey = deliveryIdempotencyKey(secondAttempt);

            var first = store.beginDeliveryPackage(firstRequest, firstKey, "RESTRICTED", firstAttempt, workspace);
            assertThat(first.created()).isTrue();
            store.append(tenant, principal, first.session().uploadId(), 0, firstBytes);
            String firstChunk = chunkKey(environment, tenant, first.session().uploadId());
            assertThat(objectExists(admin, bucket, firstChunk)).isTrue();

            var second = store.beginDeliveryPackage(secondRequest, secondKey, "RESTRICTED", secondAttempt, workspace);
            assertThat(second.created()).isTrue();
            store.append(tenant, principal, second.session().uploadId(), 0, secondBytes);
            String secondChunk = chunkKey(environment, tenant, second.session().uploadId());
            assertThat(objectExists(admin, bucket, secondChunk)).isTrue();

            assertThat(store.abortDeliveryPackage(tenant, principal, first.session().uploadId(), secondAttempt))
                    .as("a different persisted attempt cannot abort the first upload").isFalse();
            assertThat(store.upload(tenant, first.session().uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);

            assertThat(store.abortDeliveryPackage(tenant, principal, first.session().uploadId(), firstAttempt)).isTrue();
            assertThat(store.abortDeliveryPackage(tenant, principal, first.session().uploadId(), firstAttempt))
                    .as("the exact ABORTED attempt can retry cleanup").isTrue();
            assertThat(store.upload(tenant, first.session().uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.ABORTED);
            assertThat(objectExists(admin, bucket, firstChunk)).isFalse();
            assertThat(chunkRowCount(environment, tenant, first.session().uploadId())).isZero();
            var replay = store.beginDeliveryPackage(firstRequest, firstKey, "RESTRICTED", firstAttempt, workspace);
            assertThat(replay.created()).isFalse();
            assertThat(replay.session().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.ABORTED);

            assertThat(store.upload(tenant, second.session().uploadId()).orElseThrow().status())
                    .as("aborting one attempt leaves the concurrent attempt open")
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);
            assertThat(objectExists(admin, bucket, secondChunk)).isTrue();
            assertThat(store.abortDeliveryPackage(tenant, principal, second.session().uploadId(), firstAttempt))
                    .as("one attempt ID cannot abort another upload ID").isFalse();
            assertThat(store.abortDeliveryPackage(tenant, principal, second.session().uploadId(), secondAttempt))
                    .isTrue();
            assertThat(objectExists(admin, bucket, secondChunk)).isFalse();
        });
    }

    private static UploadRequest deliveryRequest(String tenant, String principal, String attemptId, byte[] bytes) {
        var expiry = java.time.Instant.now().plus(Duration.ofDays(1))
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return new UploadRequest(tenant, principal, "private-output.flac", "audio/flac", bytes.length,
                sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of(
                        "derivation", "TRANSCODE", "attemptId", attemptId), expiry);
    }

    private static String deliveryIdempotencyKey(String attemptId) {
        return "transcode-output:" + sha256(attemptId.getBytes(StandardCharsets.UTF_8));
    }

    private static String chunkKey(Map<String, String> environment, String tenant, String uploadId)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var query = connection.prepareStatement(
                     "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=? AND chunk_index=0")) {
            query.setString(1, tenant);
            query.setString(2, uploadId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getString(1);
            }
        }
    }

    private static long chunkRowCount(Map<String, String> environment, String tenant, String uploadId)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"));
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
            query.setString(1, tenant);
            query.setString(2, uploadId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static boolean objectExists(S3Client admin, String bucket, String key) {
        return admin.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).build()).contents().stream()
                .anyMatch(object -> object.key().equals(key));
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact upload(
            S3PostgresqlMediaArtifactStore store, byte[] bytes, String fileName) {
        var session = store.begin(new UploadRequest("tenant-a", "principal-a", fileName,
                "image/png", bytes.length, sha256(bytes), "RESTRICTED", Duration.ofDays(1), Map.of()), "begin-helper");
        store.append("tenant-a", "principal-a", session.uploadId(), 0, bytes);
        return store.complete("tenant-a", "principal-a", session.uploadId());
    }

    private static void withStore(StoreTest test) throws Exception {
        withStore(16, null, test);
    }

    private static void withStore(int poolSize, PostgreSQLContainer<?> postgres, StoreTest test) throws Exception {
        String bucket = "media-artifact-admission-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client admin = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            admin.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            Map<String, String> environment = new LinkedHashMap<>();
            environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
            if (postgres == null) {
                environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:media_artifact_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
                environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
            } else {
                environment.put("MEDIA_POSTGRES_JDBC_URL", postgres.getJdbcUrl());
                environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
                environment.put("MEDIA_POSTGRES_USER", postgres.getUsername());
                environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:TEST_POSTGRES_PASSWORD");
                environment.put("TEST_POSTGRES_PASSWORD", postgres.getPassword());
            }
            environment.put("MEDIA_POSTGRES_POOL_SIZE", Integer.toString(poolSize));
            environment.put("MEDIA_S3_BUCKET", bucket);
            environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
            environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
            environment.put("MEDIA_S3_PATH_STYLE", "true");
            environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
            environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:TEST_AWS_ACCESS_KEY");
            environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:TEST_AWS_SECRET_KEY");
            environment.put("TEST_AWS_ACCESS_KEY", LOCALSTACK.getAccessKey());
            environment.put("TEST_AWS_SECRET_KEY", LOCALSTACK.getSecretKey());
            try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
                 S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
                test.run(store, admin, bucket, environment);
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static long stagedReadFileCount() throws Exception {
        try (var files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.filter(path -> path.getFileName().toString().startsWith("media-artifact-read-"))
                    .count();
        }
    }

    @FunctionalInterface
    private interface StoreTest {
        void run(S3PostgresqlMediaArtifactStore store, S3Client admin, String bucket,
                Map<String, String> environment) throws Exception;
    }
}
