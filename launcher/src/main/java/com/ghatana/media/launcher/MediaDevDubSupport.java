package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Shared plumbing of the DEV_ONLY translation and dubbing lanes: exact artifact-version resolution, the PROCESSING
 * rights check over the whole derivation chain (the input version, its source transcript and the original source), idempotent
 * registration of outputs as new immutable artifacts, and reading registered outputs back for replay and readback.
 *
 * <p>Rights are never self-approved here: every artifact in the chain must carry a current ADMITTED
 * {@code Scope.PROCESSING} decision from the configured {@link RightsConsentResolver}; an unconfigured authority is
 * RIGHTS_AUTHORITY_UNAVAILABLE and nothing is read beyond the metadata needed to name the chain.</p>
 */
final class MediaDevDubSupport {
    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final int MAX_DOCUMENT_BYTES = 2 * 1024 * 1024;
    // A mux includes the video and timing branches as well as the original transcript and its source.
    private static final int MAX_CHAIN = 16;

    /** One registered output: the artifact, its lineage and whether this call replayed an earlier registration. */
    record Output(MediaArtifact artifact, Map<String, Object> lineage, boolean replayed) { }

    /** The rights decision over a derivation chain: the evidence reference and the exact artifact versions checked. */
    record Rights(String evidenceRef, List<Map<String, Object>> subjects) { }

    private final MediaRuntime runtime;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final RightsConsentResolver resolver;
    private MediaDevRightsRuntime derivedRightsRegistrar;

    MediaDevDubSupport withDerivedRights(MediaDevRightsRuntime registrar) {
        this.derivedRightsRegistrar = registrar;
        return this;
    }

    boolean hasDerivedAuthority() {
        return resolver instanceof com.ghatana.media.runtime.MediaRightsConsentAuthority;
    }

    /** Resolve the exact server-authored parent reference before finalizing a published derivative. */
    void finalizeChild(MediaDevProjectRenderRuntime.RegistrationContext context, List<MediaArtifact> outputs,
                       MediaArtifact parent, String operation, String profile, String engine, String version,
                       Map<String, Object> parameters) {
        if (!(resolver instanceof com.ghatana.media.runtime.MediaRightsConsentAuthority)) return;
        MediaDevDerivedLicenseSupport.finalizeOutputs(context, runtime, resolver, derivedRightsRegistrar,
                outputs, List.of(parent), operation, profile, engine, version, parameters);
    }

    void finalizeChildren(MediaDevProjectRenderRuntime.RegistrationContext context, List<MediaArtifact> outputs,
                          List<MediaArtifact> inputs, String operation, String profile, String engine, String version,
                          Map<String, Object> parameters) {
        if (!(resolver instanceof com.ghatana.media.runtime.MediaRightsConsentAuthority)) return;
        MediaDevDerivedLicenseSupport.finalizeOutputs(context, runtime, resolver, derivedRightsRegistrar,
                outputs, inputs, operation, profile, engine, version, parameters);
    }

    MediaArtifact parent(MediaDevProjectRenderRuntime.RegistrationContext context, Map<String, Object> lineage) {
        if (!(lineage.get("parent") instanceof Map<?, ?> ref)
                || !(ref.get("artifactId") instanceof String id)
                || !(ref.get("artifactVersionId") instanceof String version)
                || !(ref.get("sha256") instanceof String digest)) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        MediaArtifact parent = exact(context.tenantId(), context.principalId(), id, version);
        if (!parent.sha256().equals(digest)) throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        requireOutputWorkspace(context, parent);
        return parent;
    }


    MediaDevDubSupport(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                       RightsConsentResolver resolver) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.registrar = java.util.Objects.requireNonNull(registrar, "registrar");
        this.resolver = resolver == null ? RightsConsentResolver.unavailable() : resolver;
    }

    MediaArtifact exact(String tenantId, String principalId, String artifactId, String versionId) {
        return runtime.artifact(tenantId, principalId, new MediaArtifactVersionReference(artifactId, versionId))
                .filter(found -> found.tenantId().equals(tenantId) && found.principalId().equals(principalId)
                        && found.artifactId().equals(artifactId) && found.versionId().equals(versionId))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
    }

    byte[] read(String tenantId, String principalId, MediaArtifact artifact) {
        if (artifact.sizeBytes() > MAX_DOCUMENT_BYTES) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "SPEECH_LIMIT_EXCEEDED",
                    "the artifact exceeds the document byte ceiling");
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), content,
                    MAX_DOCUMENT_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException unreadable) {
            throw new IllegalStateException("artifact content could not be read", unreadable);
        }
        byte[] bytes = content.toByteArray();
        if (bytes.length != artifact.sizeBytes() || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        return bytes;
    }

    JsonNode readDocument(String tenantId, String principalId, MediaArtifact artifact) {
        try {
            return JSON.readTree(read(tenantId, principalId, artifact));
        } catch (RuntimeException malformed) {
            if (malformed instanceof MediaDevSpeechRuntime.SpeechRefusedException refused) throw refused;
            if (malformed instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) throw missing;
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "SOURCE_DOCUMENT_INVALID",
                    "the artifact version is not a readable JSON document");
        }
    }

    // ---- rights ----

    /**
     * Requires an ADMITTED PROCESSING decision for the root source of {@code start} (the artifact that names no further
     * {@code source}, {@code sourceTranscript} or {@code parent} in its lineage), following the lineage transitively (at
     * most {@value #MAX_CHAIN} hops). A derived artifact needs no statement of its own, but any explicit decision on it or on
     * an intermediate version that is not ADMITTED refuses the request. A revoked original source therefore refuses every
     * derivative step, a replay included.
     */
    Rights requireProcessing(String tenantId, String principalId, MediaArtifact start) {
        return requireProcessing(tenantId, principalId, start, "");
    }

    /** Requires PROCESSING for the exact operation purpose, while retaining compatibility for legacy callers. */
    Rights requireProcessing(String tenantId, String principalId, MediaArtifact start, String purpose) {
        List<Map<String, Object>> subjects = new ArrayList<>();
        List<String> attestations = new ArrayList<>();
        Set<MediaArtifactVersionReference> seen = new LinkedHashSet<>();
        List<MediaArtifact> queue = new ArrayList<>(List.of(start));
        List<String> roles = new ArrayList<>(List.of("input"));
        for (int hop = 0; hop < queue.size(); hop++) {
            MediaArtifact artifact = queue.get(hop);
            if (!seen.add(MediaArtifactVersionReference.from(artifact))) continue;
            if (seen.size() > MAX_CHAIN) {
                throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "RIGHTS_CHAIN_LIMIT_EXCEEDED",
                        "the full source chain could not be authorized within the supported limit");
            }
            // The artifacts this one was derived from (an unknown one is a missing source version, never skipped).
            List<MediaArtifact> parents = new ArrayList<>();
            List<String> parentRoles = new ArrayList<>();
            for (String key : List.of("sourceTranscript", "source", "parent")) {
                if (!artifact.metadata().containsKey(key)) continue;
                Object ref = artifact.metadata().get(key);
                if (!(ref instanceof Map<?, ?> map) || !(map.get("artifactId") instanceof String id)
                        || !(map.get("artifactVersionId") instanceof String version)
                        || !(map.get("sha256") instanceof String digest)) {
                    throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                }
                MediaArtifact parent = exact(tenantId, principalId, id, version);
                if (!parent.sha256().equals(digest)) {
                    throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                }
                parents.add(parent);
                parentRoles.add(key);
            }
            boolean root = parents.isEmpty();
            if ((MediaDevSpeechRuntime.KIND_TRANSCRIPT.equals(artifact.metadata().get("kind"))
                    && !artifact.metadata().containsKey("source"))
                    || (MediaDevTranslationRuntime.SCHEMA.equals(artifact.metadata().get("translationSchema"))
                    && (!artifact.metadata().containsKey("parent") || !artifact.metadata().containsKey("sourceTranscript")))) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            Resolution resolution;
            try {
                resolution = resolver.resolve(new MediaRightsConsentContracts.ResolutionRequest(tenantId,
                        artifact.artifactId(), artifact.versionId(), artifact.sha256(),
                        MediaRightsConsentContracts.Scope.PROCESSING, purpose));
            } catch (RuntimeException unavailable) {
                resolution = null;
            }
            Map<String, Object> subject = new LinkedHashMap<>();
            subject.put("subject", roles.get(hop));
            subject.put("artifactId", artifact.artifactId());
            subject.put("artifactVersionId", artifact.versionId());
            // Only a definitive absence allows inheritance. An outage might conceal revocation.
            if (resolution == null || resolution.verdict() == MediaRightsConsentContracts.Verdict.UNAVAILABLE) {
                throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                        "current source rights could not be resolved", Map.of("subject", subject, "scope", "PROCESSING"));
            }
            boolean noStatement = !root && resolution.verdict() == MediaRightsConsentContracts.Verdict.DENIED
                    && resolution.reasons().equals(Set.of(MediaRightsConsentContracts.Reason.NO_ATTESTATION));
            if (!noStatement) {
                if (resolution.verdict() != MediaRightsConsentContracts.Verdict.ADMITTED) {
                    throw new MediaDevSpeechRuntime.SpeechRefusedException(403,
                            "RIGHTS_DECISION_" + resolution.verdict().name(),
                            "source rights and consent do not admit this processing request",
                            Map.of("subject", subject, "scope", "PROCESSING"));
                }
                attestations.addAll(resolution.attestationIds());
                subjects.add(subject);
            }
            // A derivative needs no statement of its own (its rights come from its source), but an explicit decision
            // on it that is not ADMITTED (for example a revocation) is honoured above.
            queue.addAll(parents);
            roles.addAll(parentRoles);
        }
        if (attestations.isEmpty()) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "the source chain has no current rights evidence");
        }
        return new Rights("rights-attestation:" + String.join(",", attestations), List.copyOf(subjects));
    }

    /** A clock derived from the exact registered PCM source, never a caller-supplied duration. */
    record SourceClock(MediaArtifact source, int sampleRate, int sampleFrames) {
        long durationMillisCeiling() { return (sampleFrames * 1000L + sampleRate - 1) / sampleRate; }
        Map<String, Object> view() {
            return Map.of("kind", "DECODED_PCM_SAMPLE_CLOCK", "source", ref(source), "sampleRate", sampleRate,
                    "sampleFrames", sampleFrames, "ticksPerSecond", sampleRate, "durationTicks", sampleFrames);
        }
    }

    SourceClock sourceClock(String tenantId, String principalId, MediaArtifact transcript) {
        Object reference = transcript.metadata().get("source");
        if (!(reference instanceof Map<?, ?> ref) || !(ref.get("artifactId") instanceof String id)
                || !(ref.get("artifactVersionId") instanceof String version)
                || !(ref.get("sha256") instanceof String digest)) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        MediaArtifact source = exact(tenantId, principalId, id, version);
        if (!source.sha256().equals(digest)) throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        if (!Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave")
                .contains(source.contentType().toLowerCase(java.util.Locale.ROOT))
                || source.sizeBytes() > MediaDevSpeechRuntime.MAX_SOURCE_BYTES) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "SOURCE_CLOCK_UNAVAILABLE",
                    "the exact source must be a bounded PCM WAV to establish the decoded sample clock");
        }
        var bytes = new ByteArrayOutputStream((int) source.sizeBytes());
        try {
            runtime.copyArtifactContent(tenantId, principalId, id, source.version(), bytes,
                    MediaDevSpeechRuntime.MAX_SOURCE_BYTES)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            if (bytes.size() != source.sizeBytes()
                    || !source.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.toByteArray()))) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            var pcm = com.ghatana.stt.local.PcmWav.decode(bytes.toByteArray());
            return new SourceClock(source, pcm.sampleRate(), pcm.samples().length);
        } catch (IOException | com.ghatana.stt.local.LocalSpeechException failure) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "SOURCE_CLOCK_UNAVAILABLE",
                    "the exact source PCM could not be decoded");
        }
    }

    void requireCurrentProcessing(String tenantId, String principalId, MediaArtifact base, String purpose, Rights expected) {
        MediaArtifact current = exact(tenantId, principalId, base.artifactId(), base.versionId());
        if (!base.sha256().equals(current.sha256()) || !base.metadata().equals(current.metadata())
                || !expected.equals(requireProcessing(tenantId, principalId, current, purpose))) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(403, "RIGHTS_DECISION_STALE",
                    "the original source authorization changed");
        }
    }

    // ---- registration and readback ----

    Output register(MediaDevProjectRenderRuntime.RegistrationContext context, String registrationScope,
                    String tenantId, String principalId, String classification, String lane, String requestId,
                    byte[] bytes, String contentType, String extension, String namePrefix, String purpose,
                    Map<String, Object> lineage) {
        return register(context, registrationScope, tenantId, principalId, classification, lane, requestId, bytes,
                contentType, extension, namePrefix, purpose, lineage, () -> { });
    }

    Output register(MediaDevProjectRenderRuntime.RegistrationContext context, String registrationScope,
                    String tenantId, String principalId, String classification, String lane, String requestId,
                    byte[] bytes, String contentType, String extension, String namePrefix, String purpose,
                    Map<String, Object> lineage, Runnable reauthorize) {
        requireContext(context, tenantId, principalId, requestId);
        context.authorize(registrationScope);
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", purpose);
        UploadRequest upload = new UploadRequest(tenantId, principalId, namePrefix + "." + extension, contentType,
                bytes.length, sha256, classification, Duration.ofDays(30), metadata);
        String idempotencyKey = "dev-dub:" + lane + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                (tenantId + "\u0000" + principalId + "\u0000" + requestId).getBytes(StandardCharsets.UTF_8));
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            registered = registrar.register(context, upload, idempotencyKey, bytes,
                    () -> {
                        context.authorize(registrationScope);
                        reauthorize.run();
                    });
        } catch (MediaDevSpeechRuntime.SpeechRefusedException refusal) {
            throw refusal;
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new MediaDevSpeechRuntime.SpeechRequestReusedException(conflict);
            }
            throw new MediaDevSpeechRuntime.SpeechRegistrationFailedException(conflict);
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException authority) {
            throw authority;
        } catch (SecurityException denied) {
            throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
        } catch (RuntimeException failure) {
            throw new MediaDevSpeechRuntime.SpeechRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new MediaDevSpeechRuntime.SpeechRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return new Output(artifact, lineage, registered.replayed());
    }

    static void requireContext(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
                               String principalId, String requestId) {
        if (context == null || !context.tenantId().equals(tenantId) || !context.principalId().equals(principalId)
                || !context.requestId().equals(requestId)) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "producer request does not match its server-resolved workspace registration context");
        }
    }

    static MediaDevProjectRenderRuntime.RegistrationContext requestContext(
            MediaDevProjectRenderRuntime.RegistrationContext context, String requestId) {
        java.util.Objects.requireNonNull(context, "context");
        return new MediaDevProjectRenderRuntime.RegistrationContext(context.authenticatedPrincipal(),
                context.workspaceId(), requestId, context::authorize);
    }

    void requireOutputWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context, MediaArtifact artifact) {
        String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(context.tenantId(), context.principalId(),
                    artifact.artifactId(), artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "registered output workspace is unavailable: " + unavailable.getClass().getSimpleName());
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "registered output workspace is unavailable");
        }
        if (!context.workspaceId().equals(workspaceId)) {
            throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
        }
    }

    /** Reopens a registered output of the given schema for its owner; anything else is absent. */
    Optional<Output> reopen(String tenantId, String principalId, String artifactId, String schemaKey,
                            String schema, List<String> lineageKeys) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> schema.equals(artifact.metadata().get(schemaKey)))
                .map(artifact -> {
                    Map<String, Object> lineage = new LinkedHashMap<>();
                    for (String key : lineageKeys) {
                        if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
                    }
                    return new Output(artifact, lineage, true);
                });
    }

    static Map<String, Object> ref(MediaArtifact artifact) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("artifactId", artifact.artifactId());
        ref.put("artifactVersionId", artifact.versionId());
        ref.put("sha256", artifact.sha256());
        return ref;
    }

    static Map<String, Object> outputView(Output output) {
        MediaArtifact artifact = output.artifact();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("outputId", artifact.artifactId());
        view.put("artifact", Map.of(
                "artifactId", artifact.artifactId(),
                "artifactVersionId", artifact.versionId(),
                "contentType", artifact.contentType(),
                "sizeBytes", artifact.sizeBytes(),
                "sha256", artifact.sha256(),
                "artifactPath", "/api/v1/artifacts/" + artifact.artifactId()));
        view.put("lineage", output.lineage());
        view.put("replayed", output.replayed());
        return view;
    }

    static byte[] json(Object value) {
        try {
            return JSON.writeValueAsBytes(value);
        } catch (RuntimeException failure) {
            throw new MediaDevSpeechRuntime.SpeechRegistrationFailedException(failure);
        }
    }

    static String safeName(String value) {
        String safe = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    static String boundedId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque id");
        }
        return value;
    }
}
