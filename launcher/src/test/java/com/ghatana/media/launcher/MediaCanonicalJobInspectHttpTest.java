package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionRegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptionTimingBinding;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyInt;

class MediaCanonicalJobInspectHttpTest {
    private static final String TENANT = "tenant-inspect";
    private static final String PRINCIPAL = "principal-inspect";
    private static final String JOB_ID = "render-inspect-job";
    private static final String REQUEST_ID = "render-inspect-request";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String AUTHORITY_ID = "rights-authority-inspect";
    private static final String PURPOSE = "final-render";
    private static final String READ_AUTHORITY_REF =
            ".product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead";
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final AuthenticatedPrincipal OWNER = new AuthenticatedPrincipal(TENANT, PRINCIPAL, NOW);
    private static final JsonMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules())
            .build();

    @Test
    void canonicalInspectPublishesExactPdp1EnvelopeAfterCurrentRightsRevalidation() throws Exception {
        List<SourceRightsDecisionRef> rights = rightsReferences();
        RecorderRenderResult result = result(rights);
        var authority = allowedAuthority(rights);
        try (RuntimeFixture fixture = runtime(renderJob(Map.of()), Optional.of(result), authority)) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, PRINCIPAL);
            assertThat(read.status()).isEqualTo(200);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            Map<String, Object> job = (Map<String, Object>) envelope.get("job");
            Map<String, Object> observation = (Map<String, Object>) envelope.get("readObservation");
            Map<String, Object> resultProjection = (Map<String, Object>) job.get("result");

            assertThat(envelope).containsEntry("outcome", "OBSERVED")
                    .containsEntry("operationRef", "media.operation-slice.inspect-job")
                    .containsEntry("operationVersion", 1);
            assertThat(envelope).containsEntry("tenantId", TENANT).containsEntry("principalId", PRINCIPAL);
            assertThat(job).containsEntry("jobId", JOB_ID).containsEntry("requestId", REQUEST_ID)
                    .containsEntry("artifactId", "")
                    .containsEntry("requestFingerprint", "sha256:" + FINGERPRINT);
            assertThat(observation).containsEntry("tenantId", TENANT).containsEntry("principalId", PRINCIPAL)
                    .containsEntry("readVersion", 2)
                    .containsEntry("readAuthorityRef", READ_AUTHORITY_REF)
                    .containsEntry("effectFinality", "PUBLISHED");
            assertThat((List<String>) resultProjection.get("outputVersionRefs"))
                    .containsExactly(new MediaArtifactVersionReference("render-output", "output-v1").canonicalRef());
            assertThat(resultProjection.get("recorderRenderResult")).isInstanceOf(Map.class);
            Map<String, Object> recorderResult = (Map<String, Object>) resultProjection.get("recorderRenderResult");
            assertThat(recorderResult).containsEntry("schemaVersion", "media.recorder.render-result.v2")
                    .containsKey("companionArtifacts")
                    .containsOnlyKeys("schemaVersion", "requestId", "requestFingerprint", "logicalJobId",
                            "jobRevisionRef", "sourceSnapshotId", "sourceSnapshotDigest", "exactSourceVersionRefs",
                            "resolvedPlanRef", "resolvedPlanVersionRef", "renderProfileRef",
                            "renderProfileVersionRef", "expectedOutputSlotRef", "artifactVersionRef", "contentDigest",
                            "registrationReceiptRef", "decoderProbeEvidenceRef", "purposeBinding",
                            "sourceRightsDecisionRefs", "resultAuthorityRef", "companionArtifacts");
            assertThat((List<?>) recorderResult.get("companionArtifacts")).isEmpty();
            assertThat(observation.get("observedAt")).isEqualTo("2026-12-01T12:00:00.000Z");

            String declaredDigest = (String) observation.get("resultDigest");
            Map<String, Object> digestMaterial = new LinkedHashMap<>(envelope);
            Map<String, Object> digestObservation = new LinkedHashMap<>((Map<String, Object>) digestMaterial.get("readObservation"));
            digestObservation.remove("resultDigest");
            digestMaterial.put("readObservation", digestObservation);
            String actualDigest = "sha256:" + hex(MessageDigest.getInstance("SHA-256").digest(
                    MediaJobRequestFingerprint.canonicalJson(digestMaterial).getBytes(StandardCharsets.UTF_8)));
            assertThat(declaredDigest).isEqualTo(actualDigest);
        }
    }

    @Test
    void recorderResultProjectsCompanionAsOnlyThePdp1V2Fields() {
        Map<String, Object> projected = resultWithCaptionCompanion(rightsReferences()).toPdpV2JsonValue();
        List<Map<String, Object>> companions = (List<Map<String, Object>>) projected.get("companionArtifacts");
        assertThat(companions).hasSize(1);
        Map<String, Object> companion = companions.get(0);
        assertThat(companion).containsOnlyKeys("kind", "expectedOutputSlotRef", "tenantId", "artifactVersionRef",
                "contentDigest", "exactCaptionSourceVersionRefs", "captionCueTimingDigest", "registrationReceiptRef")
                .containsEntry("kind", "CAPTION_WEBVTT_SIDECAR")
                .containsEntry("tenantId", TENANT)
                .containsEntry("captionCueTimingDigest", "sha256:" + "8".repeat(64));
        assertThat((List<Map<String, Object>>) companion.get("exactCaptionSourceVersionRefs"))
                .containsExactly(Map.of("tenantId", TENANT, "artifactId", "source-a", "versionId", "version-a"));
        Map<String, Object> artifact = (Map<String, Object>) companion.get("artifactVersionRef");
        assertThat(artifact).containsOnlyKeys("tenantId", "artifactId", "versionId")
                .containsEntry("tenantId", TENANT)
                .containsEntry("artifactId", "caption-sidecar")
                .containsEntry("versionId", "caption-v1");
        Map<String, Object> receipt = (Map<String, Object>) companion.get("registrationReceiptRef");
        assertThat(receipt).containsOnlyKeys("owner", "tenantId", "jobId", "attemptNumber", "artifactVersionRef")
                .containsEntry("owner", "media_processing_attempt_outputs")
                .containsEntry("tenantId", TENANT)
                .containsEntry("jobId", JOB_ID)
                .containsEntry("attemptNumber", 1)
                .containsEntry("artifactVersionRef", artifact);
    }

    @Test
    void unavailableRightsReadReturnsUnknownWithoutRecorderResultDisclosure() throws Exception {
        List<SourceRightsDecisionRef> rights = rightsReferences();
        RecorderRenderResult result = result(rights);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        when(authority.revalidatePersistedDecision(rights.get(0), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.UNAVAILABLE, null));
        when(authority.revalidatePersistedDecision(rights.get(1), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED, evidence(rights.get(1), OWNER)));
        try (RuntimeFixture fixture = runtime(renderJob(Map.of("recorderRenderResult", "private-result")),
                Optional.of(result), authority)) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, PRINCIPAL);
            assertThat(read.status()).isEqualTo(200);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            assertThat(envelope).containsEntry("outcome", "OBSERVATION_UNAVAILABLE")
                    .containsEntry("observationDisposition", "READ_UNAVAILABLE")
                    .containsEntry("effectFinality", "UNKNOWN")
                    .containsEntry("retryDisposition", "BOUNDED_REOBSERVATION_ONLY");
            assertThat(envelope).doesNotContainKey("job");
            assertThat(read.body()).doesNotContain("recorderRenderResult", "render-output", "private-result");
        }
    }

    @Test
    void deniedRightsReturnObservedUnverifiedResultWithoutRecorderContent() throws Exception {
        List<SourceRightsDecisionRef> rights = rightsReferences();
        RecorderRenderResult result = result(rights);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        when(authority.revalidatePersistedDecision(rights.get(0), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED, evidence(rights.get(0), OWNER)));
        when(authority.revalidatePersistedDecision(rights.get(1), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.DENIED, null));
        try (RuntimeFixture fixture = runtime(renderJob(Map.of("recorderRenderResult", "private-result")),
                Optional.of(result), authority)) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, PRINCIPAL);
            assertThat(read.status()).isEqualTo(200);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            Map<String, Object> job = (Map<String, Object>) envelope.get("job");
            Map<String, Object> resultProjection = (Map<String, Object>) job.get("result");
            Map<String, Object> observation = (Map<String, Object>) envelope.get("readObservation");
            assertThat(observation).containsEntry("effectFinality", "OUTPUT_REGISTRATION_UNVERIFIED");
            assertThat(resultProjection).containsEntry("disposition", "RENDER_RESULT_WITHHELD")
                    .containsEntry("reason", "PUBLISHED_FINALITY_NOT_ESTABLISHED");
            assertThat(read.body()).doesNotContain("private-result", "render-output", "recorderRenderResult");
        }
    }

    @Test
    void changedSecondJobReadReturnsUnknownInsteadOfJoiningDifferentRevision() throws Exception {
        List<SourceRightsDecisionRef> rights = rightsReferences();
        var authority = allowedAuthority(rights);
        var root = Files.createTempDirectory("media-inspect-job-race-");
        var jobStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        ProcessingJob projected = renderJob(Map.of());
        ProcessingJob current = new ProcessingJob(JOB_ID, REQUEST_ID, TENANT, PRINCIPAL, "", JobType.RENDER, "",
                JobStatus.RUNNING, projected.createdAt(), projected.startedAt(), null, Map.of(), "", 3,
                "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
        jobStore.create(projected, FINGERPRINT);
        doReturn(Optional.of(projected), Optional.of(current)).when(jobStore).find(TENANT, JOB_ID);
        doReturn(Optional.of(result(rights))).when(jobStore).findRecorderRenderResult(TENANT, JOB_ID);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(), List.of(), List.of(), authority, null, CLOCK);
        try (RuntimeFixture fixture = new RuntimeFixture(runtime, jobStore)) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, PRINCIPAL);
            assertThat(read.status()).isEqualTo(200);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            assertThat(envelope).containsEntry("outcome", "OBSERVATION_UNAVAILABLE")
                    .containsEntry("effectFinality", "UNKNOWN");
            assertThat(envelope).doesNotContainKey("job");
            assertThat(read.body()).doesNotContain("recorderRenderResult", "render-output");
        }
    }

    @Test
    void absentOrWrongPrincipalReadRetains404ScopeWithoutJobIdentity() throws Exception {
        try (RuntimeFixture fixture = runtime(renderJob(Map.of()), Optional.empty(),
                mock(MediaSourceAuthorizationContracts.Authority.class))) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, "different-principal");
            assertThat(read.status()).isEqualTo(404);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            assertThat(envelope).containsEntry("outcome", "NOT_FOUND_IN_CALLER_SCOPE")
                    .containsEntry("operationRef", "media.operation-slice.inspect-job")
                    .containsEntry("tenantId", TENANT)
                    .containsEntry("principalId", "different-principal")
                    .containsEntry("observationDisposition", "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE")
                    .containsEntry("effectFinality", "NOT_PROVEN_FROM_ABSENCE")
                    .containsEntry("errorCode", "JOB_NOT_FOUND");
            assertThat(read.body()).doesNotContain(JOB_ID, PRINCIPAL, "global");
        }
    }

    @Test
    void unavailableJobStoreReturnsUnknownInspectEnvelope() throws Exception {
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        try (RuntimeFixture fixture = runtimeWithUnavailableJobRead(authority)) {
            ExchangeResult read = request(new MediaHttpHandler(fixture.runtime()), JOB_ID, PRINCIPAL);
            assertThat(read.status()).isEqualTo(200);
            Map<String, Object> envelope = JSON.readValue(read.body(), Map.class);
            assertThat(envelope).containsEntry("outcome", "OBSERVATION_UNAVAILABLE")
                    .containsEntry("observationDisposition", "READ_UNAVAILABLE")
                    .containsEntry("effectFinality", "UNKNOWN");
            assertThat(envelope).doesNotContainKey("job");
            assertThat(read.body()).doesNotContain(JOB_ID);
        }
    }

    private static RuntimeFixture runtime(
            ProcessingJob job, Optional<RecorderRenderResult> result,
            MediaSourceAuthorizationContracts.Authority authority) throws Exception {
        var root = Files.createTempDirectory("media-inspect-job-read-");
        var jobStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        jobStore.create(job, FINGERPRINT);
        doReturn(result).when(jobStore).findRecorderRenderResult(TENANT, job.jobId());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(), List.of(), List.of(), authority, null, CLOCK);
        return new RuntimeFixture(runtime, jobStore);
    }

    private static RuntimeFixture runtimeWithUnavailableJobRead(
            MediaSourceAuthorizationContracts.Authority authority) throws Exception {
        var root = Files.createTempDirectory("media-inspect-job-unavailable-");
        var jobStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        org.mockito.Mockito.doThrow(new IllegalStateException("job store unavailable"))
                .when(jobStore).find(TENANT, JOB_ID);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(), List.of(), List.of(), authority, null, CLOCK);
        return new RuntimeFixture(runtime, jobStore);
    }

    private static ProcessingJob renderJob(Map<String, Object> result) {
        return new ProcessingJob(JOB_ID, REQUEST_ID, TENANT, PRINCIPAL, "", JobType.RENDER, "",
                JobStatus.COMPLETED, NOW.minusSeconds(60), NOW.minusSeconds(45), NOW.minusSeconds(1),
                result, "", 2, "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static List<SourceRightsDecisionRef> rightsReferences() {
        Instant verifiedAt = NOW.minusSeconds(30);
        Instant expiresAt = NOW.plusSeconds(300);
        return List.of(
                new SourceRightsDecisionRef(AUTHORITY_ID, "decision-a",
                        new RenderSourceArtifactVersionRef(TENANT, "source-a", "version-a"), PURPOSE,
                        verifiedAt, expiresAt, 4),
                new SourceRightsDecisionRef(AUTHORITY_ID, "decision-b",
                        new RenderSourceArtifactVersionRef(TENANT, "source-b", "version-b"), PURPOSE,
                        verifiedAt, expiresAt, 7));
    }

    private static MediaSourceAuthorizationContracts.Authority allowedAuthority(
            List<SourceRightsDecisionRef> rights) {
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        rights.forEach(reference -> when(authority.revalidatePersistedDecision(reference, OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED, evidence(reference, OWNER))));
        return authority;
    }

    private static Evidence evidence(SourceRightsDecisionRef reference, AuthenticatedPrincipal principal) {
        var source = reference.exactSourceArtifactVersionRef();
        String digest = "a".repeat(64);
        String operation = RenderSubmissionSnapshot.OPERATION_REF;
        return new Evidence(reference.authorityId(), reference.decisionId(), principal.tenantId(), principal.principalId(),
                "source-owner", source.artifactId(), new ArtifactVersion("sha256:" + digest), digest,
                operation, reference.purpose(), "local-renderer", "test-v1", ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, Set.of(operation), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), reference.decisionId(), "policy-decision", "policy-v1",
                SourceKind.ORIGINAL_NONHUMAN, HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "source-clock-evidence", reference.revocationEpoch(), reference.verifiedAt(),
                reference.expiresAt(), source.versionId());
    }

    private static RecorderRenderResult result(List<SourceRightsDecisionRef> rights) {
        var sources = rights.stream().map(SourceRightsDecisionRef::exactSourceArtifactVersionRef).toList();
        var outputRef = new MediaArtifactVersionReference("render-output", "output-v1");
        var purpose = new RenderPurposeBinding(PURPOSE, "purpose-ref");
        return new RecorderRenderResult(
                MediaRecorderRenderContracts.RECORDER_RENDER_RESULT_VERSION,
                REQUEST_ID, FINGERPRINT, JOB_ID,
                new JobRevisionRef(TENANT, JOB_ID, 2),
                "snapshot-1", "sha256:" + "1".repeat(64), sources,
                new PlanIdentityRef(TENANT, "plan-1"),
                new RenderPlanVersionRef(TENANT, "plan-1", "sha256:" + "2".repeat(64)),
                "profile-1", new RenderProfileVersionRef("profile-1", "v1", "profile-version-1",
                        "sha256:" + "3".repeat(64)),
                "output-slot-1", outputRef, "4".repeat(64),
                new RegistrationReceiptRef("media_processing_attempt_outputs", TENANT, JOB_ID, 1, outputRef),
                new UploadReceiptIdentity("upload-session-1",
                        MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                                TENANT, JOB_ID, REQUEST_ID, FINGERPRINT, 1, 9, "output-slot-1"),
                        "sha256:" + "5".repeat(64)),
                "decoder-probe-1", purpose, rights,
                new ResultAuthorityRef("media_processing_jobs", TENANT, JOB_ID, 2, 1, 9));
    }

    private static RecorderRenderResult resultWithCaptionCompanion(List<SourceRightsDecisionRef> rights) {
        RecorderRenderResult base = result(rights);
        RequiredCompanionArtifactKind kind = RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR;
        VerifiedCaptionWebVttCompanion verified = new VerifiedCaptionWebVttCompanion(
                kind, base.expectedOutputSlotRef(), List.of(base.exactSourceVersionRefs().get(0)),
                new CaptionTimingBinding(CaptionTimingBinding.SCHEMA_ID,
                        "sha256:" + "9".repeat(64), CaptionTimingBinding.COMPARISON_RULE),
                MediaRecorderRenderContracts.CAPTION_CUE_TIMING_SCHEMA_ID,
                "sha256:" + "8".repeat(64), 1, "text/vtt", "6".repeat(64), base.contentDigest(), 32);
        MediaArtifactVersionReference artifact = new MediaArtifactVersionReference("caption-sidecar", "caption-v1");
        CompanionRegistrationReceiptRef receipt = new CompanionRegistrationReceiptRef(
                "media_processing_attempt_outputs", TENANT, JOB_ID, 1, kind,
                base.expectedOutputSlotRef(), artifact);
        UploadReceiptIdentity upload = new UploadReceiptIdentity("caption-upload-session",
                MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                        TENANT, JOB_ID, REQUEST_ID, FINGERPRINT, 1, 9, base.expectedOutputSlotRef(), kind),
                "sha256:" + "7".repeat(64));
        CompanionArtifactResult companion = new CompanionArtifactResult(
                verified, artifact, "6".repeat(64), receipt, upload);
        return new RecorderRenderResult(base.schemaVersion(), base.requestId(), base.requestFingerprint(),
                base.logicalJobId(), base.jobRevisionRef(), base.sourceSnapshotId(), base.sourceSnapshotDigest(),
                base.exactSourceVersionRefs(), base.resolvedPlanRef(), base.resolvedPlanVersionRef(),
                base.renderProfileRef(), base.renderProfileVersionRef(), base.expectedOutputSlotRef(),
                base.artifactVersionRef(), base.contentDigest(), base.registrationReceiptRef(),
                base.uploadReceiptIdentity(), base.decoderProbeEvidenceRef(), base.purposeBinding(),
                base.sourceRightsDecisionRefs(), base.resultAuthorityRef(), List.of(companion));
    }

    private static ExchangeResult request(MediaHttpHandler handler, String jobId, String principalId) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        Headers requestHeaders = new Headers();
        requestHeaders.set("X-Tenant-Id", TENANT);
        requestHeaders.set("X-Principal-Id", principalId);
        Headers responseHeaders = new Headers();
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        AtomicInteger status = new AtomicInteger();
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost/api/v2/jobs/" + jobId));
        when(exchange.getRequestMethod()).thenReturn("GET");
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getAttribute(MediaSecurityFilter.AUTHENTICATED_PRINCIPAL_ATTRIBUTE))
                .thenReturn(new AuthenticatedPrincipal(TENANT, principalId, NOW));
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        doAnswer(invocation -> { status.set((Integer) invocation.getArgument(0)); return null; })
                .when(exchange).sendResponseHeaders(anyInt(), anyLong());
        handler.handle(exchange);
        return new ExchangeResult(status.get(), responseBody.toString(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] value) { return java.util.HexFormat.of().formatHex(value); }

    private record RuntimeFixture(MediaRuntime runtime, LocalMediaRuntimeSupport.JobStore jobStore)
            implements AutoCloseable {
        @Override public void close() { runtime.close(); }
    }

    private record ExchangeResult(int status, String body) { }
}
