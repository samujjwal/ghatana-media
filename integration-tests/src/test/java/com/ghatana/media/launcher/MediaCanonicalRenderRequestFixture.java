package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the source-defined canonical recorder submit request for process-boundary integration tests.
 *
 * <p>This fixture lives in the launcher's test package so it can reuse the package-private owner resolver and
 * host digest functions without publishing a runtime preview API.</p>
 */
public final class MediaCanonicalRenderRequestFixture {
    private static final String SUBMIT_OPERATION = "media.operation.job.submit.v1";
    private static final String RENDER_OPERATION = "media.operation.action.submit-render";
    private static final String PURPOSE = "media.recording.render";
    private static final String PURPOSE_REF = "purpose-render";

    private MediaCanonicalRenderRequestFixture() { }

    /**
     * Resolves an exact persisted project revision and returns the JSON-serializable job.submit.v1 body.
     * The supplied request ID is the stable identity for this one explicit render intent.
     */
    public static Map<String, Object> resolve(
            Map<String, String> environment,
            String tenantId,
            String principalId,
            String projectId,
            String revisionId,
            String requestId) {
        return resolve(environment, tenantId, principalId, projectId, revisionId, requestId, null);
    }

    /** Resolves the exact current project revision using the J-18 DEV profile. */
    public static Map<String, Object> resolveJ18(
            Map<String, String> environment,
            String tenantId,
            String principalId,
            String projectId,
            String revisionId,
            String requestId) {
        return resolve(environment, tenantId, principalId, projectId, revisionId, requestId,
                MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID, 268_435_456L, 1_073_741_824L);
    }

    /** Resolves J-18 with caller-selected positive byte bounds for budget refusal coverage. */
    public static Map<String, Object> resolveJ18(
            Map<String, String> environment,
            String tenantId,
            String principalId,
            String projectId,
            String revisionId,
            String requestId,
            long maximumInputBytes,
            long maximumOutputBytes) {
        return resolve(environment, tenantId, principalId, projectId, revisionId, requestId,
                MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID,
                maximumInputBytes, maximumOutputBytes);
    }

    private static Map<String, Object> resolve(
            Map<String, String> environment,
            String tenantId,
            String principalId,
            String projectId,
            String revisionId,
            String requestId,
            String profileRef) {
        return resolve(environment, tenantId, principalId, projectId, revisionId, requestId, profileRef,
                268_435_456L, 1_073_741_824L);
    }

    private static Map<String, Object> resolve(
            Map<String, String> environment,
            String tenantId,
            String principalId,
            String projectId,
            String revisionId,
            String requestId,
            String profileRef,
            long maximumInputBytes,
            long maximumOutputBytes) {
        AuthenticatedPrincipal authenticated = new AuthenticatedPrincipal(
                tenantId, principalId, Instant.now());
        MediaCanonicalJobSubmitRequest.ProjectRevisionRef revisionRef =
                new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(tenantId, projectId, revisionId);

        try (MediaDevProjectTimelineRuntime projects = MediaDevProjectTimelineRuntime.compose(
                Map.copyOf(environment))) {
            if (projects == null) {
                throw new IllegalStateException("DEV project timeline owner is not configured");
            }
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner = profileRef == null
                    ? MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                            revisionRef, authenticated, projects)
                    : MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                            revisionRef, authenticated, projects, profileRef);

            Map<String, Object> direct = new LinkedHashMap<>();
            direct.put("exactTargetRefs", List.of(owner.expectedExactTargetRef()));
            direct.put("admittedOperationRef", RENDER_OPERATION);
            direct.put("explicitConfirmation", Map.of(
                    "confirmed", true,
                    "targetRef", Map.of(
                            "objectType", "media.domain.resolved-plan",
                            "identity", owner.expectedExactTargetRef().get("identity")),
                    "effectDigest", "sha256:" + "0".repeat(64)));
            direct.put("sourceSnapshot", owner.expectedSourceSnapshotValue());
            direct.put("renderProfileRef", owner.profile().version().profileRef());
            direct.put("destinationOptions", List.of());

            Map<String, Object> request = new LinkedHashMap<>();
            request.put("operationRef", SUBMIT_OPERATION);
            request.put("operationVersion", 1);
            request.put("capabilityRef", "media.job.submit");
            request.put("targetOperationRef", RENDER_OPERATION);
            request.put("targetOperationVersion", 1);
            request.put("directRequestFields", direct);
            request.put("parameters", Map.of());
            request.put("requestId", requestId);
            // The canonical submit-render HTTP adapter binds sources through its exact project revision and
            // sourceSnapshot; typedInputs is reserved for other job operations and must remain empty here.
            request.put("typedInputs", List.of());
            request.put("profile", owner.expectedProfileValue());
            request.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
            request.put("deadline", Map.of("maximumDurationMs", 60_000));
            request.put("resourceBudget", Map.of(
                    "maximumInputBytes", maximumInputBytes,
                    // The HTTP request schema caps caller budget at 1 GiB; the host further clamps it.
                    "maximumOutputBytes", maximumOutputBytes,
                    "maximumAttempts", 1,
                    "maximumCostUnits", 0));
            request.put("purpose", PURPOSE);
            request.put("purposeRef", PURPOSE_REF);

            List<Map<String, Object>> requiredCompanionValues = owner.requiredCompanionArtifacts().stream()
                    .map(RequiredCompanionArtifact::toJsonValue)
                    .toList();
            String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                    request, direct, authenticated, requiredCompanionValues);
            String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                    authenticated, requestId, owner.planVersion(), immutableInputFingerprint);
            direct.put("explicitConfirmation", Map.of(
                    "confirmed", true,
                    "targetRef", Map.of(
                            "objectType", "media.domain.resolved-plan",
                            "identity", owner.expectedExactTargetRef().get("identity")),
                    "effectDigest", effectDigest));

            return freezeMap(request);
        }
    }

    private static Map<String, Object> freezeMap(Map<String, ?> source) {
        Map<String, Object> frozen = new LinkedHashMap<>();
        source.forEach((key, value) -> frozen.put(key, freeze(value)));
        return Collections.unmodifiableMap(frozen);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> frozen = new LinkedHashMap<>();
            map.forEach((key, nested) -> frozen.put((String) key, freeze(nested)));
            return Collections.unmodifiableMap(frozen);
        }
        if (value instanceof List<?> list) {
            List<Object> frozen = new ArrayList<>(list.size());
            list.forEach(item -> frozen.add(freeze(item)));
            return Collections.unmodifiableList(frozen);
        }
        return value;
    }
}
