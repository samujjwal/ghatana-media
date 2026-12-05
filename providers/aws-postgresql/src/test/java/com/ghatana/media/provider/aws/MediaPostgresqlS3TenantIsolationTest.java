package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** PostgreSQL and S3 integration coverage for the existing tenant-scoped artifact store API. */
@Testcontainers(disabledWithoutDocker = true)
class MediaPostgresqlS3TenantIsolationTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void idempotentBeginAndCompletionSurviveStoreRecreation() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("restart-stable-upload".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-a", "principal-a", "restart.wav", bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            try (S3PostgresqlMediaArtifactStore initial = new S3PostgresqlMediaArtifactStore()) {
                UploadSession firstUpload = initial.begin(request, "restart-key");
                MediaArtifact firstArtifact;
                try (S3PostgresqlMediaArtifactStore firstStore = new S3PostgresqlMediaArtifactStore()) {
                    // A separately constructed store resolves the persisted request identity.
                    var replay = firstStore.begin(request, "restart-key");
                    assertThat(replay.uploadId()).isEqualTo(firstUpload.uploadId());
                    firstStore.append("tenant-a", "principal-a", replay.uploadId(), 0, bytes);
                    firstArtifact = firstStore.complete("tenant-a", "principal-a", replay.uploadId());
                    try (S3PostgresqlMediaArtifactStore restarted = new S3PostgresqlMediaArtifactStore()) {
                        firstStore.close();
                        var afterRestart = restarted.begin(request, "restart-key");
                        assertThat(afterRestart.uploadId()).isEqualTo(firstUpload.uploadId());
                        assertThat(afterRestart.createdAt()).isEqualTo(firstUpload.createdAt());
                        assertThat(afterRestart.expiresAt()).isEqualTo(firstUpload.expiresAt());
                        assertThat(restarted.complete("tenant-a", "principal-a", afterRestart.uploadId()))
                                .isEqualTo(firstArtifact);
                        assertThat(restarted.artifact("tenant-a", firstArtifact.artifactId()).orElseThrow().versionId())
                                .isEqualTo(firstArtifact.versionId());
                        assertThatThrownBy(() -> restarted.begin(
                                upload("tenant-a", "principal-a", "different.wav", bytes, Duration.ofDays(30)),
                                "restart-key"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("different upload request");
                    }
                }
            }
        }
    }

    @Test
    void uploadStartedNativeIntentIsAtomicAndSameKeyReplayDoesNotDuplicate() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("native-upload-start".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-native-start", "principal-native-start", "native.wav",
                bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            var first = store.beginWithLifecycleIntent(
                    request, "native-start-key", "RESTRICTED", "native-upload-origin-correlation-a");
            String eventId = "media:media.upload.started:" + first.session().uploadId() + ":1";

            assertThat(first.created()).isTrue();
            Map<String, Object> event = readLifecyclePayload(eventId);
            assertThat(event.keySet()).containsExactlyInAnyOrder(
                    "eventId", "eventType", "eventVersion", "tenantId", "principalRef", "correlationId",
                    "aggregateType", "aggregateId", "aggregateVersion", "occurredAt", "dataClassification", "payload");
            assertThat(event).containsEntry("eventId", eventId)
                    .containsEntry("eventType", "media.upload.started")
                    .containsEntry("eventVersion", MediaLifecycleEventIntent.EVENT_VERSION)
                    .containsEntry("tenantId", request.tenantId())
                    .containsEntry("principalRef", request.principalId())
                    .containsEntry("aggregateType", "upload")
                    .containsEntry("aggregateId", first.session().uploadId())
                    .containsEntry("dataClassification", "RESTRICTED");
            assertThat(event.get("correlationId")).isEqualTo("native-upload-origin-correlation-a")
                    .isNotEqualTo("native-start-key");
            assertThat(((Number) event.get("aggregateVersion")).longValue()).isEqualTo(1L);
            assertThat(Instant.parse((String) event.get("occurredAt"))).isEqualTo(first.session().createdAt());
            Map<?, ?> payload = (Map<?, ?>) event.get("payload");
            assertThat(payload.keySet().stream().map(String::valueOf).toList())
                    .containsExactlyInAnyOrder("uploadId", "expectedByteLength");
            assertThat(payload.get("uploadId")).isEqualTo(first.session().uploadId());
            assertThat(((Number) payload.get("expectedByteLength")).longValue())
                    .isEqualTo(request.expectedSizeBytes());
            assertThat(readLifecycleCreatedAt(eventId)).isEqualTo(first.session().createdAt().toEpochMilli());

            var replay = store.beginWithLifecycleIntent(
                    request, "native-start-key", "RESTRICTED", "native-upload-origin-correlation-b");
            assertThat(replay.created()).isFalse();
            assertThat(replay.session()).isEqualTo(first.session());
            assertThat(countLifecycleEvents(request.tenantId(), "media.upload.started")).isEqualTo(1);
            assertThat(readLifecyclePayload(eventId).get("correlationId"))
                    .isEqualTo("native-upload-origin-correlation-a");
        }
    }

    @Test
    void lifecycleWorkspaceFlowsFromUploadOwnerToArtifactAndOutboxWithoutChangingPayload() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        String tenant = "tenant-workspace-upload-" + UUID.randomUUID();
        String principal = "principal-workspace-upload";
        String workspace = "workspace-upload-" + UUID.randomUUID();
        byte[] bytes = wav("workspace-attributed-upload".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload(tenant, principal, "workspace.wav", bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            var begun = store.beginWithLifecycleIntent(
                    request, "workspace-upload-key", "RESTRICTED", "workspace-upload-origin", workspace);
            assertThat(begun.created()).isTrue();
            store.append(tenant, principal, begun.session().uploadId(), 0, bytes);
            var completion = store.completeWithLifecycleIntent(
                    tenant, principal, begun.session().uploadId(), "RESTRICTED");
            String uploadId = begun.session().uploadId();
            String artifactId = completion.artifact().artifactId();

            String secondWorkspace = workspace + "-other";
            byte[] otherBytes = wav("independent-workspace-upload".getBytes(StandardCharsets.UTF_8));
            UploadRequest otherRequest = upload(tenant, principal, "workspace-other.wav", otherBytes,
                    Duration.ofDays(30));
            var otherBegun = store.beginWithLifecycleIntent(
                    otherRequest, "workspace-other-upload-key", "RESTRICTED", "workspace-other-origin",
                    secondWorkspace);
            store.append(tenant, principal, otherBegun.session().uploadId(), 0, otherBytes);
            store.completeWithLifecycleIntent(
                    tenant, principal, otherBegun.session().uploadId(), "RESTRICTED");

            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var owners = connection.prepareStatement(
                         "SELECT workspace_id FROM media_upload_sessions WHERE tenant_id=? AND upload_id=?");
                 var artifacts = connection.prepareStatement(
                         "SELECT workspace_id FROM media_artifacts WHERE tenant_id=? AND artifact_id=?");
                 var events = connection.prepareStatement(
                         "SELECT event_type,workspace_id,workspace_family_key,workspace_native_position,native_position,payload_json "
                                 + "FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                                 + "ORDER BY workspace_id,workspace_native_position")) {
                owners.setString(1, tenant);
                owners.setString(2, uploadId);
                try (var row = owners.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo(workspace);
                }
                artifacts.setString(1, tenant);
                artifacts.setString(2, artifactId);
                try (var row = artifacts.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo(workspace);
                }
                events.setString(1, tenant);
                try (var rows = events.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("event_type")).isEqualTo("media.upload.started");
                    assertThat(rows.getString("workspace_id")).isEqualTo(workspace);
                    assertThat(rows.getString("workspace_family_key")).isEqualTo("media.lifecycle.v1");
                    assertThat(rows.getLong("workspace_native_position")).isEqualTo(1);
                    assertThat(rows.getObject("native_position")).isNull();
                    assertThat(rows.getString("payload_json")).doesNotContain("workspaceId", workspace);
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("event_type")).isEqualTo("media.artifact.completed");
                    assertThat(rows.getString("workspace_id")).isEqualTo(workspace);
                    assertThat(rows.getString("workspace_family_key")).isEqualTo("media.lifecycle.v1");
                    assertThat(rows.getLong("workspace_native_position")).isEqualTo(2);
                    assertThat(rows.getObject("native_position")).isNull();
                    assertThat(rows.getString("payload_json")).doesNotContain("workspaceId", workspace);
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("event_type")).isEqualTo("media.upload.started");
                    assertThat(rows.getString("workspace_id")).isEqualTo(secondWorkspace);
                    assertThat(rows.getString("workspace_family_key")).isEqualTo("media.lifecycle.v1");
                    assertThat(rows.getLong("workspace_native_position")).isEqualTo(1);
                    assertThat(rows.getObject("native_position")).isNull();
                    assertThat(rows.getString("payload_json")).doesNotContain("workspaceId", secondWorkspace);
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("event_type")).isEqualTo("media.artifact.completed");
                    assertThat(rows.getString("workspace_id")).isEqualTo(secondWorkspace);
                    assertThat(rows.getString("workspace_family_key")).isEqualTo("media.lifecycle.v1");
                    assertThat(rows.getLong("workspace_native_position")).isEqualTo(2);
                    assertThat(rows.getObject("native_position")).isNull();
                    assertThat(rows.getString("payload_json")).doesNotContain("workspaceId", secondWorkspace);
                    assertThat(rows.next()).isFalse();
                }
            }
            assertThatThrownBy(() -> store.beginWithLifecycleIntent(
                    request, "workspace-upload-key", "RESTRICTED", "workspace-upload-replay", "other-workspace"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("workspace does not match");
        }
    }

    @Test
    void uploadStartedIntentAcceptsServiceMaximumAndRejectsAboveItBeforeInsert() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        long maximumBytes = com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES;
        UploadRequest atLimit = new UploadRequest(
                "tenant-native-size", "principal-native-size", "large.wav", "audio/wav", maximumBytes,
                "0".repeat(64), "RESTRICTED", Duration.ofDays(30), Map.of());
        UploadRequest aboveLimit = new UploadRequest(
                "tenant-native-size", "principal-native-size", "too-large.wav", "audio/wav", maximumBytes + 1,
                "1".repeat(64), "RESTRICTED", Duration.ofDays(30), Map.of());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            var result = store.beginWithLifecycleIntent(
                    atLimit, "native-size-limit-key", "RESTRICTED", "native-size-limit-origin");
            Map<?, ?> payload = (Map<?, ?>) readLifecyclePayload(
                    "media:media.upload.started:" + result.session().uploadId() + ":1").get("payload");
            assertThat(((Number) payload.get("expectedByteLength")).longValue()).isEqualTo(maximumBytes);

            assertThatThrownBy(() -> store.beginWithLifecycleIntent(
                    aboveLimit, "native-size-over-limit-key", "RESTRICTED", "native-size-over-limit-origin"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Media artifact size limit");
            assertThat(countUploadSessions("tenant-native-size", "native-size-over-limit-key")).isZero();

            assertThatThrownBy(() -> store.begin(aboveLimit, "direct-size-over-limit-key"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Media artifact size limit");
            assertThat(countUploadSessions("tenant-native-size", "direct-size-over-limit-key")).isZero();
            assertThat(countLifecycleEvents("tenant-native-size", "media.upload.started")).isEqualTo(1);
        }
    }

    @Test
    void uploadStartedEventIdentityConflictRollsBackSessionInsert() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("native-upload-conflict".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-native-conflict", "principal-native-conflict", "conflict.wav",
                bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            installUploadEventIdentityConflictTrigger();
            try {
                assertThatThrownBy(() -> store.beginWithLifecycleIntent(
                        request, "force-upload-event-conflict", "RESTRICTED",
                        "native-upload-conflict-correlation"))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(countUploadSessions(request.tenantId(), "force-upload-event-conflict")).isZero();
                assertThat(countLifecycleEvents(request.tenantId(), "media.upload.started")).isZero();
            } finally {
                removeUploadEventIdentityConflictTrigger();
            }
        }
    }

    @Test
    void artifactCompletedNativeIntentIsAtomicAndExistingArtifactReuseDoesNotDuplicate() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("native-artifact-completed".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-native-artifact", "principal-native-artifact", "same.wav",
                bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            UploadSession firstUpload = store.beginWithLifecycleIntent(
                    request, "artifact-first-key", "RESTRICTED", "artifact-first-upload-correlation").session();
            store.append(request.tenantId(), request.principalId(), firstUpload.uploadId(), 0, bytes);
            var first = store.completeWithLifecycleIntent(
                    request.tenantId(), request.principalId(), firstUpload.uploadId(), "RESTRICTED");
            String eventId = "media:media.artifact.completed:" + first.artifact().artifactId() + ":1";

            assertThat(first.completedNow()).isTrue();
            assertThat(first.artifactCreatedNow()).isTrue();
            Map<String, Object> event = readLifecyclePayload(eventId);
            assertThat(event.keySet()).containsExactlyInAnyOrder(
                    "eventId", "eventType", "eventVersion", "tenantId", "principalRef", "correlationId",
                    "causationId", "aggregateType", "aggregateId", "aggregateVersion", "occurredAt",
                    "dataClassification", "payload");
            assertThat(event).containsEntry("eventId", eventId)
                    .containsEntry("eventType", "media.artifact.completed")
                    .containsEntry("eventVersion", MediaLifecycleEventIntent.EVENT_VERSION)
                    .containsEntry("tenantId", request.tenantId())
                    .containsEntry("principalRef", request.principalId())
                    .containsEntry("aggregateType", "artifact")
                    .containsEntry("aggregateId", first.artifact().artifactId())
                    .containsEntry("dataClassification", "RESTRICTED");
            Map<String, Object> originEvent = readLifecyclePayload(
                    "media:media.upload.started:" + firstUpload.uploadId() + ":1");
            assertThat(event.get("correlationId")).isEqualTo(originEvent.get("correlationId"));
            assertThat(event.get("causationId")).isEqualTo(originEvent.get("eventId"));
            assertThat(((Number) event.get("aggregateVersion")).longValue()).isEqualTo(1L);
            assertThat(Instant.parse((String) event.get("occurredAt"))).isEqualTo(first.artifact().createdAt());
            Map<?, ?> payload = (Map<?, ?>) event.get("payload");
            assertThat(payload.keySet().stream().map(String::valueOf).toList())
                    .containsExactlyInAnyOrder("artifactId", "artifactVersionId", "byteLength");
            assertThat(payload.get("artifactId")).isEqualTo(first.artifact().artifactId());
            assertThat(first.artifact().versionId()).startsWith("av1_")
                    .isNotEqualTo("sha256:" + first.artifact().sha256());
            assertThat(payload.get("artifactVersionId")).isEqualTo(first.artifact().versionId());
            assertThat(((Number) payload.get("byteLength")).longValue()).isEqualTo(first.artifact().sizeBytes());
            assertThat(readLifecycleCreatedAt(eventId)).isEqualTo(first.artifact().createdAt().toEpochMilli());
            assertThat(store.upload(request.tenantId(), firstUpload.uploadId()).orElseThrow().status().name())
                    .isEqualTo("COMPLETED");
            assertThat(countArtifacts(request.tenantId())).isEqualTo(1);
            assertThat(countLifecycleEvents(request.tenantId(), "media.artifact.completed")).isEqualTo(1);

            UploadSession secondUpload = store.beginWithLifecycleIntent(
                    request, "artifact-second-key", "RESTRICTED", "artifact-second-upload-correlation").session();
            store.append(request.tenantId(), request.principalId(), secondUpload.uploadId(), 0, bytes);
            var reused = store.completeWithLifecycleIntent(
                    request.tenantId(), request.principalId(), secondUpload.uploadId(), "RESTRICTED");

            assertThat(reused.completedNow()).isTrue();
            assertThat(reused.artifactCreatedNow()).isFalse();
            assertThat(reused.artifact()).isEqualTo(first.artifact());
            assertThat(reused.artifact().versionId()).isEqualTo(first.artifact().versionId());
            assertThat(store.upload(request.tenantId(), secondUpload.uploadId()).orElseThrow().status().name())
                    .isEqualTo("COMPLETED");
            assertThat(countArtifacts(request.tenantId())).isEqualTo(1);
            assertThat(countLifecycleEvents(request.tenantId(), "media.artifact.completed")).isEqualTo(1);
        }
    }

    @Test
    void artifactCompletedEventIdentityConflictRollsBackArtifactAndSessionFinality() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("native-artifact-conflict".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-native-artifact-conflict", "principal-native-artifact-conflict",
                "conflict.wav", bytes, Duration.ofDays(30));
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            UploadSession upload = store.begin(request, "artifact-conflict-key");
            store.append(request.tenantId(), request.principalId(), upload.uploadId(), 0, bytes);
            installArtifactEventIdentityConflictTrigger();
            try {
                assertThatThrownBy(() -> store.completeWithLifecycleIntent(
                        request.tenantId(), request.principalId(), upload.uploadId(), "RESTRICTED"))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(store.upload(request.tenantId(), upload.uploadId()).orElseThrow().status().name())
                        .isEqualTo("OPEN");
                assertThat(countArtifacts(request.tenantId())).isZero();
                assertThat(countLifecycleEvents(request.tenantId(), "media.artifact.completed")).isZero();
            } finally {
                removeArtifactEventIdentityConflictTrigger();
            }
        }
    }

    @Test
    void artifactCompletedIntentRejectsLegacyOversizedSessionBeforeFinalization() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        long oversizedLength = com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES + 1;
        UploadRequest request = new UploadRequest(
                "tenant-native-artifact-oversize", "principal-native-artifact-oversize", "oversized.wav",
                "audio/wav", 1, "0".repeat(64), "RESTRICTED", Duration.ofDays(30), Map.of());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            UploadSession upload = store.begin(request, "legacy-oversized-event-key");
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var update = connection.prepareStatement(
                         "UPDATE media_upload_sessions SET expected_size_bytes=?,bytes_received=?,next_chunk_index=1 "
                                 + "WHERE tenant_id=? AND upload_id=?")) {
                update.setLong(1, oversizedLength);
                update.setLong(2, oversizedLength);
                update.setString(3, request.tenantId());
                update.setString(4, upload.uploadId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            assertThatThrownBy(() -> store.completeWithLifecycleIntent(
                    request.tenantId(), request.principalId(), upload.uploadId(), "RESTRICTED"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Media artifact size limit");
            assertThat(store.upload(request.tenantId(), upload.uploadId()).orElseThrow().status().name())
                    .isEqualTo("OPEN");
            assertThat(countArtifacts(request.tenantId())).isZero();
            assertThat(countLifecycleEvents(request.tenantId(), "media.artifact.completed")).isZero();
        }
    }

    @Test
    void completedLegacyArtifactAboveNewWriteLimitRemainsReadableAndReplayable() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("legacy-artifact-readback".getBytes(StandardCharsets.UTF_8));
        UploadRequest request = upload("tenant-legacy-artifact-readback", "principal-legacy-artifact-readback",
                "legacy.wav", bytes, Duration.ofDays(30));
        long legacySize = com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES + 1;
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            UploadSession upload = store.begin(request, "legacy-artifact-readback-key");
            store.append(request.tenantId(), request.principalId(), upload.uploadId(), 0, bytes);
            MediaArtifact completed = store.complete(request.tenantId(), request.principalId(), upload.uploadId());
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var update = connection.prepareStatement(
                         "UPDATE media_artifacts SET size_bytes=? WHERE tenant_id=? AND artifact_id=?")) {
                update.setLong(1, legacySize);
                update.setString(2, request.tenantId());
                update.setString(3, completed.artifactId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            assertThat(store.artifact(request.tenantId(), completed.artifactId()).orElseThrow().sizeBytes())
                    .isEqualTo(legacySize);
            assertThat(store.complete(request.tenantId(), request.principalId(), upload.uploadId()).sizeBytes())
                    .isEqualTo(legacySize);
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var update = connection.prepareStatement(
                         "UPDATE media_artifacts SET size_bytes=? WHERE tenant_id=? AND artifact_id=?")) {
                update.setLong(1, com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_READBACK_SIZE_BYTES + 1);
                update.setString(2, request.tenantId());
                update.setString(3, completed.artifactId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(() -> store.artifact(request.tenantId(), completed.artifactId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("readback contract");
        }
    }

    @Test
    void cancellationRequestedIntentCommitsWithJobAndReadsBackExactP1Payload() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        String tenantId = "tenant-native-cancel";
        String cancellationRequestId = "cancel-native-1";
        ProcessingJob accepted = acceptedJob(tenantId, "principal-native-cancel", "job-native-cancel");
        ProcessingJob reserved = cancellationReservation(accepted, cancellationRequestId);
        String eventId = cancellationRequestEventId(accepted, cancellationRequestId);
        MediaLifecycleEventIntent intent = cancellationIntent(reserved, cancellationRequestId, eventId);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            assertThat(store.supportsAtomicCancellationRequestLifecycleIntent()).isTrue();
            store.create(accepted);
            ProcessingJob committed = store.updateWithCancellationRequestIntent(accepted, reserved, intent);

            assertThat(committed.version()).isEqualTo(2L);
            assertThat(committed.result().get("cancellationRequest")).isEqualTo(
                    reserved.result().get("cancellationRequest"));
            Map<String, Object> event = readLifecyclePayload(eventId);
            assertThat(event).containsEntry("eventId", eventId)
                    .containsEntry("eventType", "media.job.cancel_requested")
                    .containsEntry("eventVersion", MediaLifecycleEventIntent.EVENT_VERSION)
                    .containsEntry("tenantId", tenantId)
                    .containsEntry("principalRef", accepted.principalId())
                    .containsEntry("correlationId", "origin-correlation-" + cancellationRequestId)
                    .containsEntry("aggregateType", "processing-job")
                    .containsEntry("aggregateId", accepted.jobId())
                    .containsEntry("dataClassification", "RESTRICTED");
            assertThat(((Number) event.get("aggregateVersion")).longValue()).isEqualTo(2L);
            assertThat(event.keySet()).containsExactlyInAnyOrder(
                    "eventId", "eventType", "eventVersion", "tenantId", "principalRef", "correlationId",
                    "aggregateType", "aggregateId", "aggregateVersion", "occurredAt", "dataClassification", "payload");
            Map<?, ?> payload = (Map<?, ?>) event.get("payload");
            assertThat(payload.keySet().stream().map(String::valueOf).toList()).containsExactlyInAnyOrder(
                    "jobId", "cancellationRequestId", "cancellationDisposition");
            assertThat(payload.get("jobId")).isEqualTo(accepted.jobId());
            assertThat(payload.get("cancellationRequestId")).isEqualTo(cancellationRequestId);
            assertThat(payload.get("cancellationDisposition")).isEqualTo("REQUESTED_NOT_FINAL");
            assertThat(Instant.parse((String) event.get("occurredAt")).toEpochMilli())
                    .isEqualTo(readLifecycleCreatedAt(eventId));
            assertThat(countLifecycleEvents(tenantId, "media.job.cancel_requested")).isEqualTo(1);
            assertThat(store.find(tenantId, accepted.jobId())).hasValueSatisfying(readback -> {
                assertThat(readback.version()).isEqualTo(committed.version());
                Map<?, ?> storedCancellation = (Map<?, ?>) readback.result().get("cancellationRequest");
                assertThat(storedCancellation.get("requestId")).isEqualTo(cancellationRequestId);
            });
        }
    }

    @Test
    void cancellationRequestedEventIdentityConflictRollsBackJobReservation() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        String tenantId = "tenant-native-cancel-conflict";
        ProcessingJob accepted = acceptedJob(tenantId, "principal-native-cancel-conflict", "job-native-cancel-conflict");
        String cancellationRequestId = "cancel-conflict-1";
        ProcessingJob reserved = cancellationReservation(accepted, cancellationRequestId);
        String eventId = cancellationRequestEventId(accepted, cancellationRequestId);
        MediaLifecycleEventIntent intent = cancellationIntent(reserved, cancellationRequestId, eventId);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            store.create(accepted);
            MediaLifecycleEventIntent wrongIdentity = cancellationIntent(
                    reserved, cancellationRequestId, "media:media.job.cancel_requested:wrong-identity");
            assertThatThrownBy(() -> store.updateWithCancellationRequestIntent(
                    accepted, reserved, wrongIdentity))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("persisted P1 request transition");
            assertThat(store.find(tenantId, accepted.jobId())).hasValueSatisfying(readback -> {
                assertThat(readback.version()).isEqualTo(accepted.version());
                assertThat(readback.result()).doesNotContainKey("cancellationRequest");
            });
            assertThat(countLifecycleEvents(tenantId, "media.job.cancel_requested")).isZero();

            insertConflictingLifecycleEvent(eventId, tenantId, accepted.jobId(), 2L);

            assertThatThrownBy(() -> store.updateWithCancellationRequestIntent(accepted, reserved, intent))
                    .isInstanceOf(IllegalStateException.class);

            ProcessingJob afterRollback = store.find(tenantId, accepted.jobId()).orElseThrow();
            assertThat(afterRollback.version()).isEqualTo(accepted.version());
            assertThat(afterRollback.result()).doesNotContainKey("cancellationRequest");
            assertThat(countLifecycleEvents(tenantId, "media.job.cancel_requested")).isEqualTo(1);
            assertThat(readLifecyclePayload(eventId).get("payload")).isEqualTo(Map.of("conflicting", true));
        }
    }

    @Test
    void uploadAndArtifactOperationsAreScopedByTenant() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        try (S3Client admin = s3Client();
             AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            byte[] bytes = wav("tenant-scoped-upload".getBytes(StandardCharsets.UTF_8));
            var upload = store.begin(upload("tenant-a", "principal-a", "a.wav", bytes, Duration.ofDays(30)), "tenant-a-a");

            assertThat(store.upload("tenant-b", upload.uploadId())).isEmpty();
            assertThatThrownBy(() -> store.append("tenant-a", "principal-b", upload.uploadId(), 0, bytes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Open upload session not found");
            assertThatThrownBy(() -> store.complete("tenant-a", "principal-b", upload.uploadId()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Upload session not found");
            assertThatThrownBy(() -> store.append("tenant-b", upload.principalId(), upload.uploadId(), 0, bytes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Open upload session not found");
            assertThatThrownBy(() -> store.complete("tenant-b", upload.principalId(), upload.uploadId()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Upload session not found");

            assertThat(store.upload("tenant-a", upload.uploadId()).orElseThrow().bytesReceived()).isZero();
            store.append("tenant-a", upload.principalId(), upload.uploadId(), 0, bytes);
            MediaArtifact artifact = store.complete("tenant-a", upload.principalId(), upload.uploadId());
            assertThat(store.complete("tenant-a", upload.principalId(), upload.uploadId())).isEqualTo(artifact);
            String objectKey = URI.create(artifact.objectReference()).getPath().substring(1);
            assertThat(store.artifact("tenant-a", artifact.artifactId())).contains(artifact);
            assertThat(store.artifact("tenant-b", artifact.artifactId())).isEmpty();
            assertObjectExists(admin, bucket, objectKey);
        }
    }

    @Test
    void exactCurrentOpaqueArtifactVersionLookupIsTenantScopedAndRejectsStaleReferences() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            MediaArtifact artifact = complete(store, "tenant-a", "principal-a", "version-lookup.wav",
                    wav("exact-version-lookup".getBytes(StandardCharsets.UTF_8)));
            MediaArtifactVersionReference current = MediaArtifactVersionReference.from(artifact);
            MediaArtifactVersionReference stale = new MediaArtifactVersionReference(
                    artifact.artifactId(), artifact.versionId() + "-stale");

            assertThat(store.artifact("tenant-a", current)).contains(artifact);
            assertThat(store.artifact("tenant-b", current)).isEmpty();
            assertThat(store.artifact("tenant-a", new MediaArtifactVersionReference(
                    artifact.artifactId() + "-wrong", current.versionId()))).isEmpty();
            assertThat(store.artifact("tenant-a", stale)).isEmpty();
        }
    }

    @Test
    void identicalCrossTenantUploadsKeepIdempotencyAndArtifactObjectsTenantScoped() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        byte[] bytes = wav("same-bytes-in-two-tenant-namespaces".getBytes(StandardCharsets.UTF_8));
        String principal = "shared-principal";
        String idempotencyKey = "same-client-key";
        UploadRequest tenantARequest = upload("tenant-a", principal, "shared.wav", bytes, Duration.ofDays(30));
        UploadRequest tenantBRequest = upload("tenant-b", principal, "shared.wav", bytes, Duration.ofDays(30));
        String tenantAUploadId;
        String tenantBUploadId;
        MediaArtifact tenantAArtifact;
        MediaArtifact tenantBArtifact;

        try (S3Client admin = s3Client();
             AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore writer = new S3PostgresqlMediaArtifactStore()) {
            var tenantAUpload = writer.begin(tenantARequest, idempotencyKey);
            var tenantBUpload = writer.begin(tenantBRequest, idempotencyKey);
            tenantAUploadId = tenantAUpload.uploadId();
            tenantBUploadId = tenantBUpload.uploadId();
            assertThat(tenantAUploadId).isNotEqualTo(tenantBUploadId);

            writer.append("tenant-a", principal, tenantAUploadId, 0, bytes);
            writer.append("tenant-b", principal, tenantBUploadId, 0, bytes);
            tenantAArtifact = writer.complete("tenant-a", principal, tenantAUploadId);
            tenantBArtifact = writer.complete("tenant-b", principal, tenantBUploadId);
            assertThat(tenantAArtifact.artifactId()).isNotEqualTo(tenantBArtifact.artifactId());
            assertThat(objectKey(tenantAArtifact)).isNotEqualTo(objectKey(tenantBArtifact));
            assertObjectExists(admin, bucket, objectKey(tenantAArtifact));
            assertObjectExists(admin, bucket, objectKey(tenantBArtifact));
        }

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore restarted = new S3PostgresqlMediaArtifactStore()) {
            assertThat(restarted.upload("tenant-a", tenantBUploadId)).isEmpty();
            assertThat(restarted.upload("tenant-b", tenantAUploadId)).isEmpty();
            assertThat(restarted.artifact("tenant-a", tenantBArtifact.artifactId())).isEmpty();
            assertThat(restarted.artifact("tenant-b", tenantAArtifact.artifactId())).isEmpty();
            assertThat(restarted.artifact("tenant-a", tenantAArtifact.artifactId())).contains(tenantAArtifact);
            assertThat(restarted.artifact("tenant-b", tenantBArtifact.artifactId())).contains(tenantBArtifact);
            assertThat(restarted.begin(tenantARequest, idempotencyKey).uploadId()).isEqualTo(tenantAUploadId);
            assertThat(restarted.begin(tenantBRequest, idempotencyKey).uploadId()).isEqualTo(tenantBUploadId);
        }
    }

    @Test
    void expiredRetentionOnlyRemovesExpiredTenantArtifactsAndUploads() throws Exception {
        String bucket = createBucketAndStoreName();
        Map<String, String> environment = integrationEnvironment(bucket);
        try (S3Client admin = s3Client();
             AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore()) {
            byte[] bytesA = wav("expired-tenant-a-artifact".getBytes(StandardCharsets.UTF_8));
            byte[] bytesB = wav("retained-tenant-b-artifact".getBytes(StandardCharsets.UTF_8));
            MediaArtifact artifactA = complete(store, "tenant-a", "principal-a", "a.wav", bytesA);
            MediaArtifact artifactB = complete(store, "tenant-b", "principal-b", "b.wav", bytesB);
            String artifactKeyA = objectKey(artifactA);
            String artifactKeyB = objectKey(artifactB);

            byte[] chunkA = wav("expired-upload-chunk".getBytes(StandardCharsets.UTF_8));
            byte[] chunkB = wav("retained-upload-chunk".getBytes(StandardCharsets.UTF_8));
            var uploadA = store.begin(upload("tenant-a", "principal-a", "pending-a.wav", chunkA,
                    Duration.ofDays(30)), "pending-a");
            var uploadB = store.begin(upload("tenant-b", "principal-b", "pending-b.wav", chunkB,
                    Duration.ofDays(30)), "pending-b");
            store.append("tenant-a", uploadA.principalId(), uploadA.uploadId(), 0, chunkA);
            store.append("tenant-b", uploadB.principalId(), uploadB.uploadId(), 0, chunkB);
            String chunkKeyA = chunkObjectKey("tenant-a", uploadA.uploadId());
            String chunkKeyB = chunkObjectKey("tenant-b", uploadB.uploadId());
            assertObjectExists(admin, bucket, chunkKeyA);
            assertObjectExists(admin, bucket, chunkKeyB);

            expireRows(artifactA, uploadA.uploadId());
            try (PostgresqlMediaPrivacyMaintenance maintenance =
                         new PostgresqlMediaPrivacyMaintenance(environment)) {
                var report = maintenance.purgeExpired(Instant.now());
                assertThat(report.artifactsDeleted()).isEqualTo(1);
                assertThat(report.uploadsDeleted()).isEqualTo(1);
                assertThat(report.chunksDeleted()).isEqualTo(1);
            }

            assertThat(store.artifact("tenant-a", artifactA.artifactId())).isEmpty();
            assertThat(store.artifact("tenant-b", artifactB.artifactId())).contains(artifactB);
            assertThat(store.upload("tenant-a", uploadA.uploadId())).isEmpty();
            assertThat(store.upload("tenant-b", uploadB.uploadId())).isPresent();
            assertObjectAbsent(admin, bucket, artifactKeyA);
            assertObjectExists(admin, bucket, artifactKeyB);
            assertObjectAbsent(admin, bucket, chunkKeyA);
            assertObjectExists(admin, bucket, chunkKeyB);
        }
    }

    private static String createBucketAndStoreName() {
        String bucket = "media-tenant-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = s3Client()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        return bucket;
    }

    private static S3Client s3Client() {
        return S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static Map<String, String> integrationEnvironment(String bucket) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_DB_PASSWORD");
        environment.put("MEDIA_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:TEST_AWS_ACCESS_KEY");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:TEST_AWS_SECRET_KEY");
        environment.put("TEST_AWS_ACCESS_KEY", LOCALSTACK.getAccessKey());
        environment.put("TEST_AWS_SECRET_KEY", LOCALSTACK.getSecretKey());
        return environment;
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
    private static UploadRequest upload(
            String tenantId, String principalId, String fileName, byte[] bytes, Duration retention) throws Exception {
        return new UploadRequest(tenantId, principalId, fileName, "audio/wav", bytes.length,
                sha256(bytes), "RESTRICTED", retention, Map.of());
    }

    private static ProcessingJob acceptedJob(String tenantId, String principalId, String jobId) {
        return new ProcessingJob(jobId, "submit-" + jobId, tenantId, principalId, "artifact-" + jobId,
                JobType.VISION, "native-cancel-test-provider", JobStatus.ACCEPTED,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), null, null, Map.of(), "",
                1L, "", "a".repeat(64));
    }

    private static ProcessingJob cancellationReservation(ProcessingJob current, String cancellationRequestId) {
        Map<String, Object> cancellation = Map.of(
                "operationRef", "media.operation-slice.cancel-job",
                "requestId", cancellationRequestId,
                "originCorrelationId", "origin-correlation-" + cancellationRequestId,
                "requestFingerprint", "b".repeat(64),
                "expectedJobVersion", current.version(),
                "reason", "USER_REQUEST",
                "state", "CANCEL_REQUESTED",
                "providerOutcome", "NO_DISPATCH",
                "requestedAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
        Map<String, Object> result = new HashMap<>(current.result());
        result.put("cancellationRequest", cancellation);
        return new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(), current.principalId(),
                current.artifactId(), current.jobType(), current.providerId(), current.status(), current.createdAt(),
                current.startedAt(), current.completedAt(), result, current.failureCode(), current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint());
    }

    private static MediaLifecycleEventIntent cancellationIntent(
            ProcessingJob job, String cancellationRequestId, String eventId) {
        Map<?, ?> cancellation = (Map<?, ?>) job.result().get("cancellationRequest");
        return new MediaLifecycleEventIntent(eventId, "media.job.cancel_requested",
                MediaLifecycleEventIntent.EVENT_VERSION, job.tenantId(), job.principalId(),
                (String) cancellation.get("originCorrelationId"), "", "processing-job",
                job.jobId(), job.version(), Instant.parse((String) cancellation.get("requestedAt")),
                "RESTRICTED", Map.of(
                        "jobId", job.jobId(),
                        "cancellationRequestId", cancellationRequestId,
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));
    }

    private static String cancellationRequestEventId(ProcessingJob job, String cancellationRequestId) {
        String identity = "media.job.cancel_requested:" + job.tenantId() + ":" + job.jobId() + ":"
                + cancellationRequestId;
        return "media:media.job.cancel_requested:"
                + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static void insertConflictingLifecycleEvent(
            String eventId, String tenantId, String jobId, long aggregateVersion) throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement(
                     "INSERT INTO media_processing_lifecycle_outbox "
                             + "(event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,"
                             + "payload_json,classification,created_at,published_at,attempts,last_error) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,NULL,0,NULL)")) {
            insert.setString(1, eventId);
            insert.setString(2, tenantId);
            insert.setString(3, "processing-job");
            insert.setString(4, jobId);
            insert.setLong(5, aggregateVersion);
            insert.setString(6, "media.job.cancel_requested");
            insert.setString(7, "{\"payload\":{\"conflicting\":true}}");
            insert.setString(8, "RESTRICTED");
            insert.setLong(9, System.currentTimeMillis());
            insert.executeUpdate();
        }
    }

    private static Map<String, Object> readLifecyclePayload(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return JSON.readValue(row.getString(1), new TypeReference<>() { });
            }
        }
    }

    private static long readLifecycleCreatedAt(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT created_at FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long countLifecycleEvents(String tenantId, String eventType) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND event_type=?")) {
            query.setString(1, tenantId);
            query.setString(2, eventType);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long countArtifacts(String tenantId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?")) {
            query.setString(1, tenantId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long countUploadSessions(String tenantId, String idempotencyKey) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?")) {
            query.setString(1, tenantId);
            query.setString(2, idempotencyKey);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static void installUploadEventIdentityConflictTrigger() throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION media_test_upload_event_identity_conflict() RETURNS trigger AS $$
                    BEGIN
                      IF NEW.idempotency_key = 'force-upload-event-conflict' THEN
                        INSERT INTO media_processing_lifecycle_outbox
                          (event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,
                           payload_json,classification,created_at,published_at,attempts,last_error)
                        VALUES ('media:media.upload.started:' || NEW.upload_id || ':1', NEW.tenant_id,
                                'upload', NEW.upload_id, 1, 'media.upload.started', '{}', 'RESTRICTED',
                                NEW.created_at, NULL, 0, NULL);
                      END IF;
                      RETURN NEW;
                    END;
                    $$ LANGUAGE plpgsql
                    """);
            statement.execute("""
                    CREATE TRIGGER media_test_upload_event_identity_conflict
                    AFTER INSERT ON media_upload_sessions
                    FOR EACH ROW EXECUTE FUNCTION media_test_upload_event_identity_conflict()
                    """);
        }
    }

    private static void removeUploadEventIdentityConflictTrigger() throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER IF EXISTS media_test_upload_event_identity_conflict ON media_upload_sessions");
            statement.execute("DROP FUNCTION IF EXISTS media_test_upload_event_identity_conflict()");
        }
    }

    private static void installArtifactEventIdentityConflictTrigger() throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION media_test_artifact_event_identity_conflict() RETURNS trigger AS $$
                    BEGIN
                      IF NEW.tenant_id = 'tenant-native-artifact-conflict' THEN
                        INSERT INTO media_processing_lifecycle_outbox
                          (event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,
                           payload_json,classification,created_at,published_at,attempts,last_error)
                        VALUES ('media:media.artifact.completed:' || NEW.artifact_id || ':1', NEW.tenant_id,
                                'artifact', NEW.artifact_id, 1, 'media.artifact.completed', '{}', NEW.classification,
                                NEW.created_at, NULL, 0, NULL);
                      END IF;
                      RETURN NEW;
                    END;
                    $$ LANGUAGE plpgsql
                    """);
            statement.execute("""
                    CREATE TRIGGER media_test_artifact_event_identity_conflict
                    AFTER INSERT ON media_artifacts
                    FOR EACH ROW EXECUTE FUNCTION media_test_artifact_event_identity_conflict()
                    """);
        }
    }

    private static void removeArtifactEventIdentityConflictTrigger() throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER IF EXISTS media_test_artifact_event_identity_conflict ON media_artifacts");
            statement.execute("DROP FUNCTION IF EXISTS media_test_artifact_event_identity_conflict()");
        }
    }

    private static MediaArtifact complete(
            S3PostgresqlMediaArtifactStore store,
            String tenantId,
            String principalId,
            String fileName,
            byte[] bytes) throws Exception {
        var upload = store.begin(upload(tenantId, principalId, fileName, bytes, Duration.ofDays(30)),
                java.util.UUID.randomUUID().toString());
        store.append(tenantId, upload.principalId(), upload.uploadId(), 0, bytes);
        return store.complete(tenantId, upload.principalId(), upload.uploadId());
    }

    private static void expireRows(MediaArtifact artifact, String uploadId) throws Exception {
        long expiredAt = Instant.now().minus(Duration.ofDays(1)).toEpochMilli();
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var artifactUpdate = connection.prepareStatement(
                     "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?");
             var uploadUpdate = connection.prepareStatement(
                     "UPDATE media_upload_sessions SET expires_at=? WHERE tenant_id=? AND upload_id=?")) {
            artifactUpdate.setLong(1, expiredAt);
            artifactUpdate.setString(2, artifact.tenantId());
            artifactUpdate.setString(3, artifact.artifactId());
            assertThat(artifactUpdate.executeUpdate()).isEqualTo(1);
            uploadUpdate.setLong(1, expiredAt);
            uploadUpdate.setString(2, "tenant-a");
            uploadUpdate.setString(3, uploadId);
            assertThat(uploadUpdate.executeUpdate()).isEqualTo(1);
        }
    }

    private static String objectKey(MediaArtifact artifact) {
        return URI.create(artifact.objectReference()).getPath().substring(1);
    }

    private static String chunkObjectKey(String tenantId, String uploadId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, uploadId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getString(1);
            }
        }
    }

    private static void assertObjectExists(S3Client client, String bucket, String key) {
        assertThat(client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength())
                .isPositive();
    }

    private static void assertObjectAbsent(S3Client client, String bucket, String key) {
        assertThatThrownBy(() -> client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()))
                .isInstanceOf(software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
