package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Strict transport DTOs for canonical job.submit.v1 render and PXD-291 transcode submissions. */
public record MediaCanonicalJobSubmitRequest(Map<String, Object> canonicalRequest) {
    public record ProjectRevisionRef(String tenantId, String projectId, String revisionId) { }

    private static final Set<String> OUTER_FIELDS = Set.of(
            "operationRef", "operationVersion", "capabilityRef", "targetOperationRef",
            "targetOperationVersion", "directRequestFields", "parameters", "requestId",
            "typedInputs", "profile", "fallbackPolicy", "deadline", "resourceBudget",
            "purpose", "purposeRef");
    private static final Set<String> DIRECT_FIELDS = Set.of(
            "exactTargetRefs", "admittedOperationRef", "explicitConfirmation", "sourceSnapshot",
            "renderProfileRef", "destinationOptions");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$");
    private static final Pattern OPAQUE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern VERSION_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$");
    private static final Pattern SNAPSHOT_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$");
    private static final Pattern PROFILE_VERSION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$");
    private static final Set<String> TRANSCODE_REQUIRED = Set.of(
            "operationRef", "operationVersion", "capabilityRef", "targetOperationRef", "targetOperationVersion",
            "parameters", "requestId", "typedInputs", "profile", "fallbackPolicy", "deadline", "resourceBudget",
            "purpose", "purposeRef");
    private static final Set<String> TRANSCODE_OPTIONAL = Set.of(
            "directRequestFields");
    private static final ObjectMapper TRANSCODE_JSON = JsonMapper.builder(
                JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern SHA256 = Pattern.compile("^sha256:[a-f0-9]{64}$");

    public MediaCanonicalJobSubmitRequest {
        canonicalRequest = freezeObject(canonicalRequest);
    }

    public static MediaCanonicalJobSubmitRequest parse(
            byte[] body, ObjectMapper mapper, String authenticatedTenantId) throws IOException {
        if (body == null || mapper == null) throw new IllegalArgumentException("Job request is required");
        text(authenticatedTenantId, "authenticated tenant", 128, OPAQUE_ID);
        Map<String, Object> request = mapper.readValue(body, new TypeReference<>() { });
        object(request, "request");
        exactKeys(request, OUTER_FIELDS, "request");

        constant(request.get("operationRef"), "media.operation.job.submit.v1", "operationRef");
        integer(request.get("operationVersion"), "operationVersion", 1, 1);
        constant(request.get("capabilityRef"), "media.job.submit", "capabilityRef");
        constant(request.get("targetOperationRef"), "media.operation.action.submit-render", "targetOperationRef");
        integer(request.get("targetOperationVersion"), "targetOperationVersion", 1, 1);
        String requestId = text(request.get("requestId"), "requestId", 128, REQUEST_ID);

        Map<String, Object> parameters = object(request.get("parameters"), "parameters");
        exactKeys(parameters, Set.of(), "parameters");
        List<Object> typedInputs = array(request.get("typedInputs"), "typedInputs");

        Map<String, Object> profile = object(request.get("profile"), "profile");
        exactKeys(profile, Set.of("profileRef", "profileVersion", "profileVersionRef", "configurationDigest"), "profile");
        String profileRef = text(profile.get("profileRef"), "profile.profileRef", 384, null);
        text(profile.get("profileVersion"), "profile.profileVersion", 128,
                Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+:-]*$"));
        text(profile.get("profileVersionRef"), "profile.profileVersionRef", 384, null);
        digest(profile.get("configurationDigest"), "profile.configurationDigest");

        Map<String, Object> fallback = object(request.get("fallbackPolicy"), "fallbackPolicy");
        exactKeys(fallback, Set.of("mode", "alternatives"), "fallbackPolicy");
        constant(fallback.get("mode"), "DENY", "fallbackPolicy.mode");
        if (!array(fallback.get("alternatives"), "fallbackPolicy.alternatives").isEmpty()) {
            throw invalid("fallbackPolicy.alternatives must be empty");
        }

        Map<String, Object> deadline = object(request.get("deadline"), "deadline");
        exactKeys(deadline, Set.of("maximumDurationMs"), "deadline");
        integer(deadline.get("maximumDurationMs"), "deadline.maximumDurationMs", 1, 600_000);

        Map<String, Object> budget = object(request.get("resourceBudget"), "resourceBudget");
        exactKeys(budget, Set.of("maximumInputBytes", "maximumOutputBytes", "maximumAttempts", "maximumCostUnits"),
                "resourceBudget");
        integer(budget.get("maximumInputBytes"), "resourceBudget.maximumInputBytes", 1, 1_073_741_824L);
        integer(budget.get("maximumOutputBytes"), "resourceBudget.maximumOutputBytes", 1, 1_073_741_824L);
        integer(budget.get("maximumAttempts"), "resourceBudget.maximumAttempts", 1, 4);
        integer(budget.get("maximumCostUnits"), "resourceBudget.maximumCostUnits", 0, 100_000_000);
        text(request.get("purpose"), "purpose", 240, null);
        text(request.get("purposeRef"), "purposeRef", 256, null);

        Map<String, Object> direct = object(request.get("directRequestFields"), "directRequestFields");
        exactKeys(direct, DIRECT_FIELDS, "directRequestFields");
        validateTargetFields(direct, profileRef, authenticatedTenantId, typedInputs);
        return new MediaCanonicalJobSubmitRequest(request);
    }

    /** Parsed intent only. This definition parser is not bound to the current (render-only) HTTP submit handler. */
    record TranscodeRequest(Map<String, Object> canonicalRequest, MediaTranscodeSubmissionSnapshot.Inputs inputs) {
        public TranscodeRequest {
            canonicalRequest = freezeObject(canonicalRequest);
        }

        String requestId() { return (String) canonicalRequest.get("requestId"); }
        String purpose() { return (String) canonicalRequest.get("purpose"); }
        String purposeRef() { return (String) canonicalRequest.get("purposeRef"); }
        Map<String, Object> profile() { return object(canonicalRequest.get("profile"), "profile"); }
        Map<String, Object> fallbackPolicy() { return object(canonicalRequest.get("fallbackPolicy"), "fallbackPolicy"); }
        Map<String, Object> resourceBudget() { return object(canonicalRequest.get("resourceBudget"), "resourceBudget"); }
        long maximumDurationMs() {
            return integer(object(canonicalRequest.get("deadline"), "deadline").get("maximumDurationMs"),
                    "deadline.maximumDurationMs", 1, 600_000);
        }
    }

    static TranscodeRequest parseTranscode(byte[] body) throws IOException {
        if (body == null) throw invalid("Job request is required");
        Map<String, Object> request = object(TRANSCODE_JSON.readValue(body, new TypeReference<Map<String, Object>>() { }), "request");
        optionalKeys(request, TRANSCODE_REQUIRED, TRANSCODE_OPTIONAL, "request");
        constant(request.get("operationRef"), "media.operation.job.submit.v1", "operationRef");
        integer(request.get("operationVersion"), "operationVersion", 1, 1);
        constant(request.get("capabilityRef"), MediaTranscodeSubmissionSnapshot.CAPABILITY_REF, "capabilityRef");
        constant(request.get("targetOperationRef"), MediaTranscodeSubmissionSnapshot.OPERATION_REF, "targetOperationRef");
        integer(request.get("targetOperationVersion"), "targetOperationVersion",
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        text(request.get("requestId"), "requestId", 128, REQUEST_ID);
        if (request.containsKey("directRequestFields")) {
            exactKeys(object(request.get("directRequestFields"), "directRequestFields"), Set.of(), "directRequestFields");
        }

        List<Object> inputs = array(request.get("typedInputs"), "typedInputs");
        if (inputs.size() != 2) throw invalid("Transcode requires both typed input slots in canonical order");
        Map<String, Object> source = transcodeSlot(inputs.get(0), "input1", "accepted-media-artifact-or-composition");
        optionalKeys(source, Set.of("kind", "artifactId", "versionId"), Set.of("sourceRef"), "input1.payload");
        String kind = text(source.get("kind"), "input1.payload.kind", 32, null);
        var sourceVersion = new MediaArtifactVersionReference(
                text(source.get("artifactId"), "input1.payload.artifactId", 128, OPAQUE_ID),
                transcodeVersion(source.get("versionId"), "input1.payload.versionId"));
        String sourceRef = source.containsKey("sourceRef")
                ? text(source.get("sourceRef"), "input1.payload.sourceRef", 384, null) : null;

        Map<String, Object> delivery = transcodeSlot(inputs.get(1), "input2", "requested-delivery-profile-and-destination");
        exactKeys(delivery, Set.of("profileId", "profileVersion"), "input2.payload");
        Map<String, Object> parameters = object(request.get("parameters"), "parameters");
        exactKeys(parameters, Set.of("destinationRef", "deliveryProfileRef", "expectedSourceVersionRefs"), "parameters");
        List<String> expected = array(parameters.get("expectedSourceVersionRefs"), "expectedSourceVersionRefs").stream()
                .map(value -> text(value, "expectedSourceVersionRef", 384, null)).toList();
        var typed = new MediaTranscodeSubmissionSnapshot.Inputs(kind, sourceVersion, sourceRef,
                text(delivery.get("profileId"), "input2.payload.profileId", 128, OPAQUE_ID),
                text(delivery.get("profileVersion"), "input2.payload.profileVersion", 128, PROFILE_VERSION),
                text(parameters.get("destinationRef"), "destinationRef", 384, null),
                text(parameters.get("deliveryProfileRef"), "deliveryProfileRef", 384, null), expected);

        MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO.requireRequest(typed);
        validateTranscodeSubmissionControls(request);
        return new TranscodeRequest(request, typed);
    }

    /** Selects only the source-defined transcode target; the selected parser still validates the full request. */
    static boolean targetsTranscodeOperation(byte[] body) throws IOException {
        if (body == null) throw invalid("Job request is required");
        Map<String, Object> request = object(
                TRANSCODE_JSON.readValue(body, new TypeReference<Map<String, Object>>() { }), "request");
        return MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(request.get("targetOperationRef"));
    }

    private static Map<String, Object> transcodeSlot(Object raw, String name, String artifactType) {
        Map<String, Object> slot = object(raw, name);
        exactKeys(slot, Set.of("artifactType", "payload"), name);
        constant(slot.get("artifactType"), artifactType, name + ".artifactType");
        return object(slot.get("payload"), name + ".payload");
    }

    private static String transcodeVersion(Object value, String name) {
        String version = text(value, name, 128, VERSION_ID);
        if (version.equalsIgnoreCase("latest") || version.equalsIgnoreCase("current")
                || version.matches("(?i)(?:sha256:)?[a-f0-9]{64}")) {
            throw invalid(name + " must use an exact opaque version");
        }
        return version;
    }

    private static void validateTranscodeSubmissionControls(Map<String, Object> request) {
        validateTranscodeProfile(object(request.get("profile"), "profile"), "profile", true);
        Map<String, Object> fallback = object(request.get("fallbackPolicy"), "fallbackPolicy");
        exactKeys(fallback, Set.of("mode", "alternatives"), "fallbackPolicy");
        List<Object> alternatives = array(fallback.get("alternatives"), "fallbackPolicy.alternatives");
        if (!"DENY".equals(fallback.get("mode")) || !alternatives.isEmpty()) {
            throw invalid("Transcode fallback must be denied until a versioned chain is executable");
        }

        Map<String, Object> deadline = object(request.get("deadline"), "deadline");
        exactKeys(deadline, Set.of("maximumDurationMs"), "deadline");
        integer(deadline.get("maximumDurationMs"), "deadline.maximumDurationMs", 1, 600_000);
        Map<String, Object> budget = object(request.get("resourceBudget"), "resourceBudget");
        exactKeys(budget, Set.of("maximumInputBytes", "maximumOutputBytes", "maximumAttempts", "maximumCostUnits"), "resourceBudget");
        integer(budget.get("maximumInputBytes"), "resourceBudget.maximumInputBytes", 1, 1_073_741_824L);
        integer(budget.get("maximumOutputBytes"), "resourceBudget.maximumOutputBytes", 1, 1_073_741_824L);
        integer(budget.get("maximumAttempts"), "resourceBudget.maximumAttempts", 1, 4);
        integer(budget.get("maximumCostUnits"), "resourceBudget.maximumCostUnits", 0, 100_000_000);
        text(request.get("purpose"), "purpose", 240, null);
        text(request.get("purposeRef"), "purposeRef", 256, null);

        if (request.containsKey("projectContext")) {
            Map<String, Object> project = object(request.get("projectContext"), "projectContext");
            exactKeys(project, Set.of("projectId", "expectedRevisionId"), "projectContext");
            text(project.get("projectId"), "projectContext.projectId", 128, OPAQUE_ID);
            transcodeVersion(project.get("expectedRevisionId"), "projectContext.expectedRevisionId");
        }
        Map.of("consentRef", 256, "rightsDecisionRef", 384, "retentionPolicyRef", 384, "processingLocation", 128)
                .forEach((name, length) -> {
                    if (request.containsKey(name)) text(request.get(name), name, length, null);
                });
    }

    private static void validateTranscodeProfile(Map<String, Object> profile, String name, boolean topLevel) {
        exactKeys(profile, topLevel ? Set.of("profileRef", "profileVersion", "profileVersionRef", "configurationDigest")
                : Set.of("profileRef", "profileVersion", "configurationDigest"), name);
        text(profile.get("profileRef"), name + ".profileRef", 384, null);
        text(profile.get("profileVersion"), name + ".profileVersion", 128, PROFILE_VERSION);
        if (topLevel) text(profile.get("profileVersionRef"), name + ".profileVersionRef", 384, null);
        digest(profile.get("configurationDigest"), name + ".configurationDigest");
    }

    public String requestId() {
        return (String) canonicalRequest.get("requestId");
    }

    public Map<String, Object> directRequestFields() {
        @SuppressWarnings("unchecked")
        Map<String, Object> fields = (Map<String, Object>) canonicalRequest.get("directRequestFields");
        return fields;
    }

    /** Exact caller selector for the existing project owner; it is never accepted as project-state evidence. */
    public ProjectRevisionRef projectRevisionRef() {
        Map<String, Object> snapshot = object(directRequestFields().get("sourceSnapshot"), "sourceSnapshot");
        if (!Boolean.TRUE.equals(snapshot.get("projectBacked"))) return null;
        Map<String, Object> reference = object(snapshot.get("projectRevisionRef"), "sourceSnapshot.projectRevisionRef");
        Map<String, Object> identity = object(reference.get("identity"), "sourceSnapshot.projectRevisionRef.identity");
        return new ProjectRevisionRef(
                (String) identity.get("tenantId"),
                (String) identity.get("projectId"),
                (String) identity.get("revisionId"));
    }

    private static void validateTargetFields(
            Map<String, Object> direct, String profileRef, String authenticatedTenantId,
            List<Object> typedInputs) {
        List<Object> targets = array(direct.get("exactTargetRefs"), "directRequestFields.exactTargetRefs");
        if (targets.size() != 1) throw invalid("exactTargetRefs must contain exactly one target");
        Map<String, Object> target = object(targets.getFirst(), "exactTargetRefs[0]");
        exactKeys(target, Set.of("objectType", "identity", "exactVersion"), "exactTargetRefs[0]");
        constant(target.get("objectType"), "media.domain.resolved-plan", "exactTargetRefs[0].objectType");
        Map<String, Object> identity = object(target.get("identity"), "exactTargetRefs[0].identity");
        exactKeys(identity, Set.of("tenantId", "planId"), "exactTargetRefs[0].identity");
        String tenantId = text(identity.get("tenantId"), "exactTargetRefs[0].identity.tenantId", 128, OPAQUE_ID);
        if (!authenticatedTenantId.equals(tenantId)) throw invalid("resolved plan tenant must match authenticated tenant");
        String planId = text(identity.get("planId"), "exactTargetRefs[0].identity.planId", 128, OPAQUE_ID);

        Map<String, Object> exactVersion = object(target.get("exactVersion"), "exactTargetRefs[0].exactVersion");
        exactKeys(exactVersion, Set.of("planId", "fingerprint"), "exactTargetRefs[0].exactVersion");
        String versionPlanId = text(exactVersion.get("planId"), "exactTargetRefs[0].exactVersion.planId", 128, OPAQUE_ID);
        if (!planId.equals(versionPlanId)) throw invalid("resolved plan version must match target plan identity");
        digest(exactVersion.get("fingerprint"), "exactTargetRefs[0].exactVersion.fingerprint");

        constant(direct.get("admittedOperationRef"), "media.operation.action.submit-render",
                "directRequestFields.admittedOperationRef");
        Map<String, Object> confirmation = object(direct.get("explicitConfirmation"), "explicitConfirmation");
        exactKeys(confirmation, Set.of("confirmed", "targetRef", "effectDigest"), "explicitConfirmation");
        if (!Boolean.TRUE.equals(confirmation.get("confirmed"))) throw invalid("explicitConfirmation.confirmed must be true");
        Map<String, Object> confirmationTarget = object(confirmation.get("targetRef"), "explicitConfirmation.targetRef");
        exactKeys(confirmationTarget, Set.of("objectType", "identity"), "explicitConfirmation.targetRef");
        constant(confirmationTarget.get("objectType"), "media.domain.resolved-plan", "explicitConfirmation.targetRef.objectType");
        Map<String, Object> confirmationIdentity = object(confirmationTarget.get("identity"), "explicitConfirmation.targetRef.identity");
        exactKeys(confirmationIdentity, Set.of("tenantId", "planId"), "explicitConfirmation.targetRef.identity");
        if (!tenantId.equals(text(confirmationIdentity.get("tenantId"), "explicitConfirmation.targetRef.identity.tenantId", 128, OPAQUE_ID))
                || !planId.equals(text(confirmationIdentity.get("planId"), "explicitConfirmation.targetRef.identity.planId", 128, OPAQUE_ID))) {
            throw invalid("explicit confirmation must identify the exact resolved plan");
        }
        digest(confirmation.get("effectDigest"), "explicitConfirmation.effectDigest");

        Map<String, Object> snapshot = object(direct.get("sourceSnapshot"), "sourceSnapshot");
        optionalKeys(snapshot, Set.of("snapshotId", "artifactVersionRefs", "snapshotDigest", "projectBacked"),
                Set.of("projectRevisionRef"), "sourceSnapshot");
        text(snapshot.get("snapshotId"), "sourceSnapshot.snapshotId", 256, SNAPSHOT_ID);
        List<Object> versions = array(snapshot.get("artifactVersionRefs"), "sourceSnapshot.artifactVersionRefs");
        if (versions.isEmpty()) throw invalid("sourceSnapshot.artifactVersionRefs must not be empty");
        for (int index = 0; index < versions.size(); index++) {
            Map<String, Object> version = object(versions.get(index), "sourceSnapshot.artifactVersionRefs[" + index + "]");
            exactKeys(version, Set.of("objectType", "identity"), "sourceSnapshot.artifactVersionRefs[" + index + "]");
            constant(version.get("objectType"), "media.domain.artifact-version", "sourceSnapshot.artifactVersionRefs.objectType");
            Map<String, Object> versionIdentity = object(version.get("identity"), "sourceSnapshot.artifactVersionRefs.identity");
            exactKeys(versionIdentity, Set.of("tenantId", "artifactId", "versionId"), "sourceSnapshot.artifactVersionRefs.identity");
            String sourceTenant = text(versionIdentity.get("tenantId"), "sourceSnapshot.artifactVersionRefs.identity.tenantId", 128, OPAQUE_ID);
            if (!authenticatedTenantId.equals(sourceTenant)) throw invalid("source artifact tenant must match authenticated tenant");
            text(versionIdentity.get("artifactId"), "sourceSnapshot.artifactVersionRefs.identity.artifactId", 128, OPAQUE_ID);
            text(versionIdentity.get("versionId"), "sourceSnapshot.artifactVersionRefs.identity.versionId", 128, VERSION_ID);
        }
        if (typedInputs.size() != versions.size()) {
            throw invalid("typedInputs must match sourceSnapshot.artifactVersionRefs in identical order");
        }
        for (int index = 0; index < versions.size(); index++) {
            Map<String, Object> typedInput = object(typedInputs.get(index), "typedInputs[" + index + "]");
            Map<String, Object> sourceVersion = object(versions.get(index),
                    "sourceSnapshot.artifactVersionRefs[" + index + "]");
            if (!typedInput.equals(sourceVersion)) {
                throw invalid("typedInputs must match sourceSnapshot.artifactVersionRefs in identical order");
            }
        }
        digest(snapshot.get("snapshotDigest"), "sourceSnapshot.snapshotDigest");
        if (!(snapshot.get("projectBacked") instanceof Boolean projectBacked)) {
            throw invalid("sourceSnapshot.projectBacked must be a boolean");
        }
        if (projectBacked != snapshot.containsKey("projectRevisionRef")) {
            throw invalid("sourceSnapshot.projectRevisionRef must be present exactly when projectBacked is true");
        }
        if (projectBacked) {
            Map<String, Object> projectRevisionRef = object(
                    snapshot.get("projectRevisionRef"), "sourceSnapshot.projectRevisionRef");
            exactKeys(projectRevisionRef, Set.of("objectType", "identity"),
                    "sourceSnapshot.projectRevisionRef");
            constant(projectRevisionRef.get("objectType"), "media.domain.project-revision",
                    "sourceSnapshot.projectRevisionRef.objectType");
            Map<String, Object> projectRevisionIdentity = object(
                    projectRevisionRef.get("identity"), "sourceSnapshot.projectRevisionRef.identity");
            exactKeys(projectRevisionIdentity, Set.of("tenantId", "projectId", "revisionId"),
                    "sourceSnapshot.projectRevisionRef.identity");
            String projectTenant = text(projectRevisionIdentity.get("tenantId"),
                    "sourceSnapshot.projectRevisionRef.identity.tenantId", 128, OPAQUE_ID);
            if (!authenticatedTenantId.equals(projectTenant)) {
                throw invalid("project revision tenant must match authenticated tenant");
            }
            text(projectRevisionIdentity.get("projectId"),
                    "sourceSnapshot.projectRevisionRef.identity.projectId", 128, OPAQUE_ID);
            text(projectRevisionIdentity.get("revisionId"),
                    "sourceSnapshot.projectRevisionRef.identity.revisionId", 128, OPAQUE_ID);
        }

        String directProfileRef = text(direct.get("renderProfileRef"), "renderProfileRef", 384, null);
        if (!profileRef.equals(directProfileRef)) throw invalid("renderProfileRef must match profile.profileRef");
        if (!array(direct.get("destinationOptions"), "destinationOptions").isEmpty()) {
            throw invalid("destinationOptions must be empty for submit-render");
        }
    }

    private static void exactKeys(Map<String, Object> object, Set<String> keys, String field) {
        if (!object.keySet().equals(keys)) throw invalid(field + " fields do not match the closed contract");
    }

    private static void optionalKeys(Map<String, Object> object, Set<String> required, Set<String> optional, String field) {
        if (!object.keySet().containsAll(required)
                || object.keySet().stream().anyMatch(key -> !required.contains(key) && !optional.contains(key))) {
            throw invalid(field + " fields do not match the closed contract");
        }
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> source)) throw invalid(field + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw invalid(field + " contains an invalid field name");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static List<Object> array(Object value, String field) {
        if (!(value instanceof List<?> source)) throw invalid(field + " must be an array");
        return new ArrayList<>(source);
    }

    private static String text(Object value, String field, int maximumLength, Pattern pattern) {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > maximumLength
                || !text.equals(text.trim()) || (pattern != null && !pattern.matcher(text).matches())) {
            throw invalid(field + " is invalid or outside its canonical bounds");
        }
        return text;
    }

    private static void digest(Object value, String field) {
        text(value, field, 71, SHA256);
    }

    private static long integer(Object value, String field, long minimum, long maximum) {
        if (!(value instanceof Number number)) throw invalid(field + " must be an integer");
        String text = number.toString();
        if (!text.matches("-?[0-9]+")) throw invalid(field + " must be an integer");
        try {
            long parsed = Long.parseLong(text);
            if (parsed < minimum || parsed > maximum) throw invalid(field + " is outside its canonical bounds");
            return parsed;
        } catch (NumberFormatException failure) {
            throw invalid(field + " is outside its canonical bounds");
        }
    }

    private static void constant(Object value, String expected, String field) {
        if (!expected.equals(value)) throw invalid(field + " does not match the canonical operation");
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private static Map<String, Object> freezeObject(Map<String, Object> source) {
        if (source == null) throw new IllegalArgumentException("canonicalRequest is required");
        return freezeMap(source);
    }

    private static Map<String, Object> freezeMap(Map<String, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(key, freeze(value)));
        return Collections.unmodifiableMap(result);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, nested) -> result.put((String) key, freeze(nested)));
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) {
            return Collections.unmodifiableList(list.stream().map(MediaCanonicalJobSubmitRequest::freeze).toList());
        }
        return value;
    }
}
