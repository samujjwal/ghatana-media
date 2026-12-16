package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalJobSubmitRequestTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void parsesExactTranscodeIntentWithoutAdmittingTheRenderTransport() throws Exception {
        Map<String, Object> request = transcodeIntent();
        assertThat(MediaCanonicalJobSubmitRequest.targetsTranscodeOperation(JSON.writeValueAsBytes(request))).isTrue();
        var parsed = MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request));
        assertThat(parsed.canonicalRequest()).isEqualTo(request);
        assertThat(parsed.inputs().source().artifactId()).isEqualTo("source-1");
        assertThat(parsed.inputs().source().versionId()).isEqualTo("source-v1");
        assertThat(parsed.inputs().profileVersion()).isEqualTo("1");
        assertThat(parsed.inputs().profileId()).isEqualTo("media.dev.transcode.flac-8khz-mono");
        assertThat(parsed.inputs().deliveryProfileRef())
                .isEqualTo("delivery-profile:media.dev.transcode.flac-8khz-mono:1");
        assertThat(parsed.inputs().destinationRef())
                .isEqualTo("delivery-destination:media.dev.private-artifact-registration:1");
        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parse(
                JSON.writeValueAsBytes(request), JSON, "tenant-1")).isInstanceOf(IllegalArgumentException.class);
        request.put("targetOperationRef", "media.operation.action.submit-render");
        assertThat(MediaCanonicalJobSubmitRequest.targetsTranscodeOperation(JSON.writeValueAsBytes(request))).isFalse();
    }

    @Test
    void rejectsCallerSuppliedTranscodeAuthorityAndUnmappedProjectContext() throws Exception {
        for (String field : List.of("projectContext", "consentRef", "rightsDecisionRef",
                "retentionPolicyRef", "processingLocation")) {
            Map<String, Object> request = transcodeIntent();
            request.put(field, field.equals("projectContext")
                    ? Map.of("projectId", "project-1", "expectedRevisionId", "revision-1")
                    : "caller-selected-reference");
            assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request)))
                    .as("unmapped field %s", field)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsTranscodeFallbackChainsUntilTheRuntimeCanExecuteThem() throws Exception {
        Map<String, Object> request = transcodeIntent();
        request.put("fallbackPolicy", Map.of("mode", "EXPLICIT_VERSIONED_CHAIN", "alternatives", List.of(
                Map.of("profileRef", "codec@fallback", "profileVersion", "v1",
                        "configurationDigest", "sha256:" + "b".repeat(64)))));

        assertRejected(request, "Transcode fallback must be denied");
    }

    @Test
    void rejectsPxd291ProfileSourceAndDestinationMismatchesWithoutAdmission() throws Exception {
        var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
        assertThat(candidate.sourceKind()).isEqualTo("accepted-media-artifact");
        assertThat(candidate.sourceContentType()).isEqualTo("audio/wav");
        assertThat(candidate.container()).isEqualTo("flac");
        assertThat(candidate.codec()).isEqualTo("flac");
        assertThat(candidate.outputContentType()).isEqualTo("audio/flac");
        assertThat(candidate.sampleRateHz()).isEqualTo(8_000);
        assertThat(candidate.channels()).isEqualTo(1);
        assertThat(candidate.destinationClassification())
                .isEqualTo("PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION");
        assertThat(candidate.ownerApproval()).isEqualTo(MediaDevTranscodeProfileCatalog.ApprovalState.PENDING);
        assertThat(candidate.qualification()).isEqualTo(MediaDevTranscodeProfileCatalog.QualificationState.NOT_EVALUATED);
        assertThat(candidate.runtimeAdmission()).isEqualTo(MediaDevTranscodeProfileCatalog.RuntimeAdmission.NOT_ADMITTED);

        Map<String, Object> request = transcodeIntent();
        Map<String, Object> input0 = mutableMap((Map<?, ?>) ((List<?>) request.get("typedInputs")).getFirst());
        Map<String, Object> payload0 = mutableMap((Map<?, ?>) input0.get("payload"));
        payload0.put("kind", "composition");
        input0.put("payload", payload0);
        replaceTypedInputs(request, List.of(input0, ((List<?>) request.get("typedInputs")).get(1)));
        assertRejected(request, "accepted-media-artifact source");

        request = transcodeIntent();
        Map<String, Object> input1 = mutableMap((Map<?, ?>) ((List<?>) request.get("typedInputs")).get(1));
        Map<String, Object> payload1 = mutableMap((Map<?, ?>) input1.get("payload"));
        payload1.put("profileId", "other-profile");
        input1.put("payload", payload1);
        replaceTypedInputs(request, List.of(((List<?>) request.get("typedInputs")).getFirst(), input1));
        assertRejected(request, "candidate profile identity and reference");

        request = transcodeIntent();
        input1 = mutableMap((Map<?, ?>) ((List<?>) request.get("typedInputs")).get(1));
        payload1 = mutableMap((Map<?, ?>) input1.get("payload"));
        payload1.put("profileVersion", "2");
        input1.put("payload", payload1);
        replaceTypedInputs(request, List.of(((List<?>) request.get("typedInputs")).getFirst(), input1));
        assertRejected(request, "candidate profile identity and reference");

        request = transcodeIntent();
        Map<String, Object> parameters = mutableMap((Map<?, ?>) request.get("parameters"));
        parameters.put("deliveryProfileRef", "delivery-profile:other:1");
        request.put("parameters", parameters);
        assertRejected(request, "candidate profile identity and reference");

        request = transcodeIntent();
        parameters = mutableMap((Map<?, ?>) request.get("parameters"));
        parameters.put("destinationRef", "delivery-destination:external:1");
        request.put("parameters", parameters);
        assertRejected(request, "private registration destination");

        request = transcodeIntent();
        parameters = mutableMap((Map<?, ?>) request.get("parameters"));
        parameters.put("expectedSourceVersionRefs", List.of(
                new MediaArtifactVersionReference("other-source", "source-v1").canonicalRef()));
        request.put("parameters", parameters);
        assertRejected(request, "must equal the selected immutable source version");

        request = transcodeIntent();
        parameters = mutableMap((Map<?, ?>) request.get("parameters"));
        parameters.put("expectedSourceVersionRefs", List.of(
                new MediaArtifactVersionReference("source-1", "other-version").canonicalRef()));
        request.put("parameters", parameters);
        assertRejected(request, "must equal the selected immutable source version");
    }

    @Test
    void rejectsAmbiguousOrUnboundTranscodeRequestFields() throws Exception {
        Map<String, Object> request = transcodeIntent();
        List<?> typedInputs = (List<?>) request.get("typedInputs");
        request.put("typedInputs", List.of(typedInputs.get(1), typedInputs.get(0)));
        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("input1.artifactType");

        request.put("typedInputs", typedInputs);
        request.put("directRequestFields", Map.of("providerHint", "provider-not-authorized"));
        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("directRequestFields");
        request.remove("directRequestFields");

        request.put("typedInputs", List.of(Map.of("artifactType", "accepted-media-artifact-or-composition",
                "payload", Map.of("kind", "accepted-media-artifact", "artifactId", "source-1", "versionId", "latest")), typedInputs.get(1)));
        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exact opaque version");

        request.put("typedInputs", typedInputs);
        String valid = new String(JSON.writeValueAsBytes(request), StandardCharsets.UTF_8);
        for (String invalid : List.of("{\"requestId\":\"other\"," + valid.substring(1), valid + "{}")) {
            assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(invalid.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(tools.jackson.core.JacksonException.class);
        }
    }

    private static Map<String, Object> transcodeIntent() {
        var request = new LinkedHashMap<String, Object>();
        request.put("operationRef", "media.operation.job.submit.v1");
        request.put("operationVersion", 1);
        request.put("capabilityRef", "media.deliver.transcode");
        request.put("targetOperationRef", "media.operation.capability.media-deliver-transcode");
        request.put("targetOperationVersion", 1);
        request.put("requestId", "transcode-1");
        request.put("typedInputs", List.of(
                Map.of("artifactType", "accepted-media-artifact-or-composition",
                        "payload", Map.of("kind", "accepted-media-artifact", "artifactId", "source-1", "versionId", "source-v1")),
                Map.of("artifactType", "requested-delivery-profile-and-destination",
                        "payload", Map.of("profileId", "media.dev.transcode.flac-8khz-mono", "profileVersion", "1"))));
        request.put("parameters", Map.of(
                "destinationRef", "delivery-destination:media.dev.private-artifact-registration:1",
                "deliveryProfileRef", "delivery-profile:media.dev.transcode.flac-8khz-mono:1",
                "expectedSourceVersionRefs", List.of(
                        new MediaArtifactVersionReference("source-1", "source-v1").canonicalRef())));
        request.put("profile", Map.of("profileRef", "codec@v1", "profileVersion", "v1", "profileVersionRef", "codec@v1",
                "configurationDigest", "sha256:" + "a".repeat(64)));
        request.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        request.put("deadline", Map.of("maximumDurationMs", 2_000));
        request.put("resourceBudget", Map.of("maximumInputBytes", 1024, "maximumOutputBytes", 1024,
                "maximumAttempts", 1, "maximumCostUnits", 1));
        request.put("purpose", "delivery");
        request.put("purposeRef", "delivery-purpose@v1");
        return request;
    }

    private static void assertRejected(Map<String, Object> request, String message) throws Exception {
        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(request)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    private static void replaceTypedInputs(Map<String, Object> request, List<?> inputs) {
        request.put("typedInputs", inputs);
    }

    private static Map<String, Object> mutableMap(Map<?, ?> value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        value.forEach((key, item) -> copy.put((String) key, item));
        return copy;
    }

    @Test
    void genericRenderSubmissionIsRejectedBeforeJobOrAttemptAdmission() {
        LocalMediaRuntimeSupport.JobStore jobs = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger admissionEffects = new AtomicInteger();
        MediaJobStore observedJobs = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(),
                new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (Set.of("create", "createRenderJob", "claim", "startRenderAttempt")
                            .contains(method.getName())) {
                        admissionEffects.incrementAndGet();
                    }
                    try {
                        return method.invoke(jobs, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        MediaRuntime runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8_093, 4_096, 1_024, 1_024,
                        Duration.ofSeconds(10), 2, "", "", true, false, tempDir,
                        0, 1, 1, false),
                new LocalMediaRuntimeSupport.FileArtifactStore(tempDir.resolve("generic-render-artifacts")),
                observedJobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(),
                List.of());
        try {
            ProcessingJobRequest legacyRender = new ProcessingJobRequest(
                    "generic-render-request", "tenant-a", "principal-a", "generic-render-correlation",
                    "", null, JobType.RENDER, "", Map.of(), MediaGovernanceContext.compatibilityDefault(),
                    "media.operation.action.submit-render", 1L);

            assertThatThrownBy(() -> runtime.submit(legacyRender, authenticatedPrincipal()))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED))
                    .hasMessageContaining("generic job submission cannot admit rendering")
                    .hasMessageContaining("durable pre-mux claim");
            assertThatThrownBy(() -> runtime.submit(legacyRender))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED))
                    .hasMessageContaining("generic job submission cannot admit rendering")
                    .hasMessageContaining("durable pre-mux claim");
            // No accepted job means no lease, durable LOCAL_RENDER attempt, or codec dispatch can exist.
            assertThat(jobs.list("tenant-a", 100)).isEmpty();
            assertThat(admissionEffects).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void parsesCanonicalShapeAndRejectsUnknownOuterAndDirectFields() throws Exception {
        MediaCanonicalJobSubmitRequest parsed = parse(requestShape(), "tenant-a");

        assertThat(parsed.requestId()).isEqualTo("render-intent:one");
        assertThat(parsed.canonicalRequest()).containsOnlyKeys(
                "operationRef", "operationVersion", "capabilityRef", "targetOperationRef",
                "targetOperationVersion", "directRequestFields", "parameters", "requestId",
                "typedInputs", "profile", "fallbackPolicy", "deadline", "resourceBudget",
                "purpose", "purposeRef");
        assertThat(parsed.directRequestFields()).containsOnlyKeys(
                "exactTargetRefs", "admittedOperationRef", "explicitConfirmation", "sourceSnapshot",
                "renderProfileRef", "destinationOptions");
        assertThat(parsed.canonicalRequest().get("typedInputs")).isEqualTo(List.of());
        assertThat(object(parsed.directRequestFields(), "sourceSnapshot").get("artifactVersionRefs"))
                .isEqualTo(List.of(artifactVersionRef("tenant-a", "artifact-one", "version-one")));
        assertThat(parsed.projectRevisionRef()).isEqualTo(
                new MediaCanonicalJobSubmitRequest.ProjectRevisionRef("tenant-a", "project-one", "revision-one"));

        Map<String, Object> withUnknownOuterField = requestShape();
        withUnknownOuterField.put("tenantId", "tenant-a");
        assertInvalid(withUnknownOuterField, "tenant-a");

        Map<String, Object> withUnknownDirectField = requestShape();
        object(withUnknownDirectField, "directRequestFields").put("unresolvedTarget", "value");
        assertInvalid(withUnknownDirectField, "tenant-a");

        Map<String, Object> missingDirectField = requestShape();
        object(missingDirectField, "directRequestFields").remove("destinationOptions");
        assertInvalid(missingDirectField, "tenant-a");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsPlanAndSourceTenantsThatDoNotMatchAuthenticatedHost() throws Exception {
        Map<String, Object> planTenantMismatch = requestShape();
        List<?> targets = (List<?>) object(planTenantMismatch, "directRequestFields").get("exactTargetRefs");
        Map<String, Object> target = (Map<String, Object>) targets.get(0);
        object(target, "identity").put("tenantId", "tenant-other");
        assertInvalid(planTenantMismatch, "tenant-a");

        Map<String, Object> sourceTenantMismatch = requestShape();
        Map<String, Object> sourceDirectFields = object(sourceTenantMismatch, "directRequestFields");
        Map<String, Object> sourceSnapshot = object(sourceDirectFields, "sourceSnapshot");
        List<?> sourceVersions = (List<?>) sourceSnapshot.get("artifactVersionRefs");
        Map<String, Object> sourceVersion = (Map<String, Object>) sourceVersions.get(0);
        object(sourceVersion, "identity").put("tenantId", "tenant-other");
        assertInvalid(sourceTenantMismatch, "tenant-a");

        Map<String, Object> projectRevisionTenantMismatch = requestShape();
        Map<String, Object> source = object(object(projectRevisionTenantMismatch, "directRequestFields"), "sourceSnapshot");
        object(object(source, "projectRevisionRef"), "identity").put("tenantId", "tenant-other");
        assertInvalid(projectRevisionTenantMismatch, "tenant-a");
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitRenderKeepsSourceSnapshotInDirectFieldsAndRequiresEmptyOuterTypedInputs() throws Exception {
        Map<String, Object> malformed = requestShape();
        malformed.put("typedInputs", "[]");
        assertInvalid(malformed, "tenant-a");

        Map<String, Object> populated = requestShape();
        populated.put("typedInputs", List.of(artifactVersionRef("tenant-a", "artifact-one", "version-one")));
        assertInvalid(populated, "tenant-a");

        Map<String, Object> empty = requestShape();
        assertThat(parse(empty, "tenant-a").canonicalRequest().get("typedInputs")).isEqualTo(List.of());
    }

    @Test
    void rejectsTrailingJsonAfterCanonicalSubmitRenderRequest() throws Exception {
        String request = new String(JSON.writeValueAsBytes(requestShape()), StandardCharsets.UTF_8) + " {}";

        assertThatThrownBy(() -> MediaCanonicalJobSubmitRequest.parse(
                request.getBytes(StandardCharsets.UTF_8), JSON, "tenant-a"))
                .isInstanceOf(MismatchedInputException.class);
    }

    @Test
    void hostObservedEffectDigestDoesNotAffectInputFingerprintAndBindsTrustedEffectIdentity() throws Exception {
        Map<String, Object> request = requestShape();
        Map<String, Object> direct = object(request, "directRequestFields");
        Map<String, Object> snapshot = object(direct, "sourceSnapshot");
        snapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(snapshot));
        AuthenticatedPrincipal principal = authenticatedPrincipal();
        String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                request, direct, principal, List.of());
        String requestFingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(request, direct, principal);
        RenderPlanVersionRef resolvedPlan = new RenderPlanVersionRef("tenant-a", "plan-one", digest("a"));
        String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                principal, (String) request.get("requestId"), resolvedPlan, immutableInputFingerprint);

        Map<String, Object> changedConfirmation = new LinkedHashMap<>(object(direct, "explicitConfirmation"));
        changedConfirmation.put("effectDigest", digest("f"));
        Map<String, Object> changedDirect = new LinkedHashMap<>(direct);
        changedDirect.put("explicitConfirmation", changedConfirmation);
        Map<String, Object> changedRequest = new LinkedHashMap<>(request);
        changedRequest.put("directRequestFields", changedDirect);
        assertThat(MediaRuntime.canonicalRenderSubmissionFingerprint(changedRequest, changedDirect, principal))
                .isNotEqualTo(requestFingerprint);
        assertThat(MediaRuntime.canonicalRenderImmutableInputFingerprint(
                changedRequest, changedDirect, principal, List.of()))
                .isEqualTo(immutableInputFingerprint);

        assertThat(MediaRuntime.canonicalRenderEffectDigest(
                principal, (String) request.get("requestId"),
                new RenderPlanVersionRef("tenant-a", "plan-one", digest("e")), immutableInputFingerprint))
                .isNotEqualTo(effectDigest);
        assertThat(MediaRuntime.canonicalRenderEffectDigest(
                principal, (String) request.get("requestId"),
                new RenderPlanVersionRef("tenant-a", "plan-other", digest("a")), immutableInputFingerprint))
                .isNotEqualTo(effectDigest);
        assertThat(MediaRuntime.canonicalRenderEffectDigest(
                new AuthenticatedPrincipal("tenant-a", "principal-other",
                        Instant.parse("2026-12-01T00:00:00Z"), AssuranceSource.LOCAL_UNVERIFIED),
                (String) request.get("requestId"), resolvedPlan, immutableInputFingerprint))
                .isNotEqualTo(effectDigest);
        assertThat(MediaRuntime.canonicalRenderEffectDigest(
                principal, (String) request.get("requestId"), resolvedPlan, digest("f")))
                .isNotEqualTo(effectDigest);
    }

    @Test
    void hostConfirmationReceiptUsesTrustedPrincipalAndTimeAndRejectsCallerMismatches() throws Exception {
        Map<String, Object> request = requestShape();
        Map<String, Object> direct = object(request, "directRequestFields");
        Map<String, Object> snapshot = object(direct, "sourceSnapshot");
        snapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(snapshot));
        AuthenticatedPrincipal principal = authenticatedPrincipal();
        String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                request, direct, principal, List.of());
        RenderPlanVersionRef resolvedPlan = new RenderPlanVersionRef("tenant-a", "plan-one", digest("a"));
        String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                principal, (String) request.get("requestId"), resolvedPlan, immutableInputFingerprint);
        Instant hostObservedAt = Instant.parse("2026-12-02T12:34:56Z");

        Map<String, Object> callerConfirmation = new LinkedHashMap<>(object(direct, "explicitConfirmation"));
        callerConfirmation.put("actorPrincipalId", "caller-forged-principal");
        callerConfirmation.put("observedAt", "1999-01-01T00:00:00Z");
        callerConfirmation.put("effectDigest", effectDigest);
        Map<String, Object> receipt = MediaRuntime.canonicalRenderConfirmationReceipt(
                callerConfirmation, principal, (String) request.get("requestId"), resolvedPlan,
                immutableInputFingerprint, hostObservedAt);

        assertThat(receipt)
                .containsEntry("actorPrincipalId", principal.principalId())
                .containsEntry("observedAt", hostObservedAt.toString())
                .containsEntry("requestId", request.get("requestId"))
                .containsEntry("effectDigest", effectDigest)
                .doesNotContainValue("caller-forged-principal")
                .doesNotContainValue("1999-01-01T00:00:00Z");

        Map<String, Object> wrongTarget = new LinkedHashMap<>(callerConfirmation);
        wrongTarget.put("targetRef", map(
                "objectType", "media.domain.resolved-plan",
                "identity", map("tenantId", "tenant-a", "planId", "plan-other")));
        assertThatThrownBy(() -> MediaRuntime.canonicalRenderConfirmationReceipt(
                wrongTarget, principal, (String) request.get("requestId"), resolvedPlan,
                immutableInputFingerprint, hostObservedAt)).isInstanceOf(SecurityException.class);

        Map<String, Object> wrongDigest = new LinkedHashMap<>(callerConfirmation);
        wrongDigest.put("effectDigest", digest("f"));
        assertThatThrownBy(() -> MediaRuntime.canonicalRenderConfirmationReceipt(
                wrongDigest, principal, (String) request.get("requestId"), resolvedPlan,
                immutableInputFingerprint, hostObservedAt)).isInstanceOf(SecurityException.class);
    }

    @Test
    void unresolvedCanonicalOwnersRejectBeforeCreatingAJob() throws Exception {
        Map<String, Object> wireRequest = requestShape();
        Map<String, Object> directFields = object(wireRequest, "directRequestFields");
        Map<String, Object> sourceSnapshot = object(directFields, "sourceSnapshot");
        sourceSnapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(sourceSnapshot));
        MediaCanonicalJobSubmitRequest request = parse(wireRequest, "tenant-a");
        LocalMediaRuntimeSupport.JobStore jobs = new LocalMediaRuntimeSupport.JobStore();
        MediaRuntime runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8_093, 4_096, 1_024, 1_024,
                        Duration.ofSeconds(10), 2, "", "", true, false, tempDir,
                        0, 1, 1, false),
                new LocalMediaRuntimeSupport.FileArtifactStore(tempDir.resolve("artifacts")),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(),
                List.of());
        try {
            Map<String, Object> response = runtime.submitCanonicalRenderJob(request,
                    new AuthenticatedPrincipal("tenant-a", "principal-a", Instant.parse("2026-12-01T00:00:00Z"),
                            AssuranceSource.LOCAL_UNVERIFIED));

            assertThat(response).containsEntry("outcome", "REJECTED");
            assertThat(object(response, "error")).containsEntry("code", "SOURCE_UNAVAILABLE");
            assertThat(jobs.list("tenant-a", 100)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolvedExactProjectRevisionStillDoesNotAdmitWithoutPlanRoleProfileAndConfirmationOwners() throws Exception {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        String workspace = projects.workspaceId("tenant-a", "principal-a");
        var project = projects.createProject(
                "tenant-a", "principal-a", workspace, "Recorder plan", "project-create-resolved-submit");
        Map<String, Object> wireRequest = requestShape();
        Map<String, Object> sourceSnapshot = object(
                object(wireRequest, "directRequestFields"), "sourceSnapshot");
        sourceSnapshot.put("projectRevisionRef", map(
                "objectType", "media.domain.project-revision",
                "identity", map("tenantId", "tenant-a", "projectId", project.project().projectId(),
                        "revisionId", project.initialRevision().revisionId())));
        sourceSnapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(sourceSnapshot));
        MediaCanonicalJobSubmitRequest request = parse(wireRequest, "tenant-a");
        LocalMediaRuntimeSupport.JobStore jobs = new LocalMediaRuntimeSupport.JobStore();
        MediaRuntime runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8_093, 4_096, 1_024, 1_024,
                        Duration.ofSeconds(10), 2, "", "", true, false, tempDir,
                        0, 1, 1, false),
                new LocalMediaRuntimeSupport.FileArtifactStore(tempDir.resolve("resolved-artifacts")),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(),
                List.of());
        try {
            Map<String, Object> response = runtime.submitCanonicalRenderJob(
                    request,
                    new AuthenticatedPrincipal("tenant-a", "principal-a",
                            Instant.parse("2026-12-01T00:00:00Z"), AssuranceSource.LOCAL_UNVERIFIED),
                    projects);

            assertThat(response).containsEntry("outcome", "REJECTED");
            assertThat(object(response, "error"))
                    .containsEntry("code", "SOURCE_UNAVAILABLE");
            assertThat((String) object(response, "error").get("message"))
                    .contains("exact project revision resolved", "role-bound", "render-profile", "confirmation");
            assertThat(jobs.list("tenant-a", 100)).isEmpty();
        } finally {
            runtime.close();
            projects.close();
        }
    }

    @Test
    void validatesSourceDefinedAdmissionAcknowledgmentJoins() throws Exception {
        MediaCanonicalJobSubmitRequest request = requestForAcknowledgment();
        AuthenticatedPrincipal principal = authenticatedPrincipal();
        Map<String, Object> acknowledgment = admissionAcknowledgment(request, principal);

        assertThatCode(() -> MediaHttpHandler.validateCanonicalRenderAdmissionAcknowledgment(
                request, principal, acknowledgment)).doesNotThrowAnyException();

        Map<String, Object> missingRequiredJoin = admissionAcknowledgment(request, principal);
        missingRequiredJoin.remove("renderProfileVersionRef");
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderAdmissionAcknowledgment(
                request, principal, missingRequiredJoin)).isInstanceOf(IllegalStateException.class);

        Map<String, Object> mismatchedFingerprint = admissionAcknowledgment(request, principal);
        mismatchedFingerprint.put("requestFingerprint", digest("e"));
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderAdmissionAcknowledgment(
                request, principal, mismatchedFingerprint)).isInstanceOf(IllegalStateException.class);

        Map<String, Object> mismatchedReceipt = admissionAcknowledgment(request, principal);
        object(mismatchedReceipt, "durableAdmissionReceipt").put("jobId", "job-other");
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderAdmissionAcknowledgment(
                request, principal, mismatchedReceipt)).isInstanceOf(IllegalStateException.class);

        Map<String, Object> mismatchedReadbackJoin = admissionAcknowledgment(request, principal);
        object(object(mismatchedReadbackJoin, "durableAdmissionReceipt"), "observationLocation")
                .put("jobId", "job-other");
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderAdmissionAcknowledgment(
                request, principal, mismatchedReadbackJoin)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void validatesSourceDefinedRejectedAndUnknownSubmitResponseShapes() throws Exception {
        MediaCanonicalJobSubmitRequest request = requestForAcknowledgment();
        AuthenticatedPrincipal principal = authenticatedPrincipal();
        String fingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                request.canonicalRequest(), request.directRequestFields(), principal);
        Map<String, Object> rejected = map(
                "outcome", "REJECTED",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "observedAt", "2026-12-01T00:00:00Z",
                "error", map("code", "SOURCE_UNAVAILABLE", "message", "no owner source"));
        Map<String, Object> unknown = map(
                "outcome", "UNKNOWN_OUTCOME",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "observedAt", "2026-12-01T00:00:00Z",
                "uncertaintyReason", "read the same request identity again");

        assertThatCode(() -> MediaHttpHandler.validateCanonicalRenderSubmitResponse(
                request, principal, rejected)).doesNotThrowAnyException();
        assertThatCode(() -> MediaHttpHandler.validateCanonicalRenderSubmitResponse(
                request, principal, unknown)).doesNotThrowAnyException();

        Map<String, Object> mismatchedRequest = new LinkedHashMap<>(unknown);
        mismatchedRequest.put("requestId", "different-request");
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderSubmitResponse(
                request, principal, mismatchedRequest)).isInstanceOf(IllegalStateException.class);

        Map<String, Object> legacyUnknownShape = new LinkedHashMap<>(unknown);
        legacyUnknownShape.remove("uncertaintyReason");
        legacyUnknownShape.put("error", Map.of("code", "DURABLE_OUTCOME_UNKNOWN"));
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderSubmitResponse(
                request, principal, legacyUnknownShape)).isInstanceOf(IllegalStateException.class);

        Map<String, Object> widenedError = new LinkedHashMap<>(rejected);
        object(widenedError, "error").put("debug", "not declared");
        assertThatThrownBy(() -> MediaHttpHandler.validateCanonicalRenderSubmitResponse(
                request, principal, widenedError)).isInstanceOf(IllegalStateException.class);
    }

    private static MediaCanonicalJobSubmitRequest parse(Map<String, Object> request, String tenantId)
            throws Exception {
        return MediaCanonicalJobSubmitRequest.parse(JSON.writeValueAsBytes(request), JSON, tenantId);
    }

    private static void assertInvalid(Map<String, Object> request, String tenantId) {
        assertThatThrownBy(() -> parse(request, tenantId)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MediaCanonicalJobSubmitRequest requestForAcknowledgment() throws Exception {
        Map<String, Object> request = requestShape();
        Map<String, Object> snapshot = object(object(request, "directRequestFields"), "sourceSnapshot");
        snapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(snapshot));
        return parse(request, "tenant-a");
    }

    static String validCanonicalRenderRequestJson(String tenantId) throws Exception {
        Map<String, Object> request = requestShape(tenantId);
        Map<String, Object> snapshot = object(object(request, "directRequestFields"), "sourceSnapshot");
        snapshot.put("snapshotDigest", canonicalDigestWithoutDigestField(snapshot));
        return JSON.writeValueAsString(request);
    }

    private static AuthenticatedPrincipal authenticatedPrincipal() {
        return new AuthenticatedPrincipal("tenant-a", "principal-a",
                Instant.parse("2026-12-01T00:00:00Z"), AssuranceSource.LOCAL_UNVERIFIED);
    }

    private static Map<String, Object> admissionAcknowledgment(
            MediaCanonicalJobSubmitRequest request, AuthenticatedPrincipal principal) {
        String fingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                request.canonicalRequest(), request.directRequestFields(), principal);
        Map<String, Object> receipt = map(
                "outcome", "REQUEST_ACKNOWLEDGED",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "jobId", "job-one",
                "canonicalStatus", "QUEUED",
                "observationLocation", map(
                        "operationRef", "media.operation-slice.inspect-job",
                        "jobId", "job-one",
                        "observedAt", "2026-12-01T00:00:01Z"),
                "replayDisposition", "NEW_LOGICAL_REQUEST",
                "acceptedAt", "2026-12-01T00:00:00Z");
        Map<String, Object> profile = object(request.canonicalRequest(), "profile");
        Map<String, Object> snapshot = object(request.directRequestFields(), "sourceSnapshot");
        return map(
                "operationRef", "media.operation.action.submit-render",
                "operationVersion", 1,
                "outcome", "REQUEST_ACKNOWLEDGED",
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "logicalJobId", "job-one",
                "canonicalStatus", "QUEUED",
                "sourceSnapshotDigest", snapshot.get("snapshotDigest"),
                "renderProfileRef", profile.get("profileRef"),
                "renderProfileVersionRef", profile.get("profileVersionRef"),
                "durableAdmissionReceipt", receipt);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> parent, String field) {
        return (Map<String, Object>) parent.get(field);
    }

    private static Map<String, Object> requestShape() {
        return requestShape("tenant-a");
    }

    private static Map<String, Object> requestShape(String tenantId) {
        String planFingerprint = digest("a");
        String effectDigest = digest("b");
        String sourceDigest = digest("c");
        String configurationDigest = digest("d");
        String profileRef = "media.render-profile.final.v1";
        Map<String, Object> sourceVersion = artifactVersionRef(tenantId, "artifact-one", "version-one");
        Map<String, Object> planIdentity = map("tenantId", tenantId, "planId", "plan-one");
        Map<String, Object> profile = map(
                "profileRef", profileRef,
                "profileVersion", "1.0.0",
                "profileVersionRef", "render-profile-version:one",
                "configurationDigest", configurationDigest);
        Map<String, Object> exactTarget = map(
                "objectType", "media.domain.resolved-plan",
                "identity", new LinkedHashMap<>(planIdentity),
                "exactVersion", map("planId", "plan-one", "fingerprint", planFingerprint));
        Map<String, Object> directFields = map(
                "exactTargetRefs", new ArrayList<>(List.of(exactTarget)),
                "admittedOperationRef", "media.operation.action.submit-render",
                "explicitConfirmation", map(
                        "confirmed", true,
                        "targetRef", map(
                                "objectType", "media.domain.resolved-plan",
                                "identity", new LinkedHashMap<>(planIdentity)),
                        "effectDigest", effectDigest),
                "sourceSnapshot", map(
                        "snapshotId", "snapshot-one",
                        "artifactVersionRefs", new ArrayList<>(List.of(sourceVersion)),
                        "snapshotDigest", sourceDigest,
                        "projectBacked", true,
                        "projectRevisionRef", map(
                                "objectType", "media.domain.project-revision",
                                "identity", map("tenantId", tenantId, "projectId", "project-one",
                                        "revisionId", "revision-one"))),
                "renderProfileRef", profileRef,
                "destinationOptions", new ArrayList<>());
        return map(
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "capabilityRef", "media.job.submit",
                "targetOperationRef", "media.operation.action.submit-render",
                "targetOperationVersion", 1,
                "directRequestFields", directFields,
                "parameters", new LinkedHashMap<>(),
                "requestId", "render-intent:one",
                "typedInputs", new ArrayList<>(),
                "profile", profile,
                "fallbackPolicy", map("mode", "DENY", "alternatives", new ArrayList<>()),
                "deadline", map("maximumDurationMs", 120_000),
                "resourceBudget", map("maximumInputBytes", 100_000_000,
                        "maximumOutputBytes", 200_000_000, "maximumAttempts", 1, "maximumCostUnits", 0),
                "purpose", "recording production",
                "purposeRef", "purpose:recording-production-v1");
    }

    private static Map<String, Object> artifactVersionRef(String tenantId, String artifactId, String versionId) {
        return map("objectType", "media.domain.artifact-version",
                "identity", map("tenantId", tenantId, "artifactId", artifactId, "versionId", versionId));
    }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            result.put((String) entries[index], entries[index + 1]);
        }
        return result;
    }

    private static String digest(String character) {
        return "sha256:" + character.repeat(64);
    }

    private static String canonicalDigestWithoutDigestField(Map<String, Object> value) throws Exception {
        Map<String, Object> material = new LinkedHashMap<>(value);
        material.remove("snapshotDigest");
        byte[] canonical = MediaJobRequestFingerprint.canonicalJson(material).getBytes(StandardCharsets.UTF_8);
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
    }
}
