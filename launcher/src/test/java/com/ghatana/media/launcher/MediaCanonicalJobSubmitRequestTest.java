package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalJobSubmitRequestTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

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
    }

    @Test
    void rejectsMalformedOrNonemptyTypedInputs() throws Exception {
        Map<String, Object> malformed = requestShape();
        malformed.put("typedInputs", "[]");
        assertInvalid(malformed, "tenant-a");

        Map<String, Object> nonempty = requestShape();
        nonempty.put("typedInputs", List.of(Map.of("artifactType", "unused")));
        assertInvalid(nonempty, "tenant-a");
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
            assertThat(object(response, "error")).containsEntry("code", "NOT_ADMITTED");
            assertThat(jobs.list("tenant-a", 100)).isEmpty();
        } finally {
            runtime.close();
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
        String planFingerprint = digest("a");
        String effectDigest = digest("b");
        String sourceDigest = digest("c");
        String configurationDigest = digest("d");
        String profileRef = "media.render-profile.final.v1";
        Map<String, Object> planIdentity = map("tenantId", "tenant-a", "planId", "plan-one");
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
                        "artifactVersionRefs", new ArrayList<>(List.of(map(
                                "objectType", "media.domain.artifact-version",
                                "identity", map("tenantId", "tenant-a", "artifactId", "artifact-one",
                                        "versionId", "version-one")))),
                        "snapshotDigest", sourceDigest,
                        "projectBacked", true,
                        "projectRevisionRef", "project-revision:one"),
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
