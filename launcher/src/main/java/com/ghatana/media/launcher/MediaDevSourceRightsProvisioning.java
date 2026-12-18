package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.SourceRecord;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** DEV source-rights registration for generated masters and exact owner-provided artifact versions. */
final class MediaDevSourceRightsProvisioning {
    static final String SINGLE_OPERATION_BUNDLE_ID = "single-operation-v1";
    static final String J18_COMPOSITION_BUNDLE_ID = "j18-composition-v1";
    static final String MULTIMODAL_CAPTURE_BUNDLE_ID = "multimodal-capture-v1";
    private static final Set<OperationPurposePair> J18_COMPOSITION_PAIRS = Set.of(
            new OperationPurposePair("media.operation-slice.attach-source-asset",
                    "media.project.source-asset.attach"),
            new OperationPurposePair("media.operation.action.submit-render", "media.recording.render"));
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private static final String REPORT_SCHEMA = MediaDevMasterRuntime.SCHEMA_REPORT;
    private static final String REPORT_KIND = MediaDevMasterRuntime.KIND_REPORT;
    private static final String WAV_KIND = MediaDevMasterRuntime.KIND_WAV;
    private static final String STEM_KIND = MediaDevMasterRuntime.KIND_STEM;

    enum Mode { PLAN, APPLY }

    record Inputs(String reportArtifactId, String reportVersionId, String operation, String purpose,
                  String region, ProviderDataRetention providerRetention, Instant expiresAt,
                  String correlationId) {
        Inputs {
            MediaArtifactVersionReference reference = new MediaArtifactVersionReference(reportArtifactId, reportVersionId);
            reportArtifactId = reference.artifactId();
            reportVersionId = reference.versionId();
            operation = narrow(operation, "operation", "[a-z][a-z0-9._:-]{0,63}");
            purpose = narrow(purpose, "purpose", "[a-z][a-z0-9._:-]{0,254}");
            region = narrow(region, "region", "[a-z][a-z0-9._-]{0,63}");
            if (operation.contains("*") || purpose.contains("*") || region.contains("*")) {
                throw new IllegalArgumentException("wildcard source scope is not allowed");
            }
            Objects.requireNonNull(providerRetention, "providerRetention");
            if (providerRetention == ProviderDataRetention.UNKNOWN) {
                throw new IllegalArgumentException("providerRetention must be an explicit known value");
            }
            Objects.requireNonNull(expiresAt, "expiresAt");
            // The durable source-rights schema stores expiry as epoch milliseconds; normalize at
            // ingress so the immediate authority readback compares the exact persisted value.
            expiresAt = Instant.ofEpochMilli(expiresAt.toEpochMilli());
            correlationId = narrow(correlationId, "correlationId", "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
        }
    }

    /** Owner-supplied rights for an exact existing artifact version. */
    record SourceInputs(String sourceArtifactId, String sourceVersionId,
            MediaSourceAuthorizationContracts.SourceKind sourceKind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
            String consentDecisionId, String sourceClockEvidenceRef, String provenanceRef,
            Set<OperationPurposePair> allowedOperationPurposePairs, String authorizationBundleId,
            String region, ProviderDataRetention providerRetention, Instant expiresAt, String correlationId) {
        SourceInputs(String sourceArtifactId, String sourceVersionId,
                MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, String sourceClockEvidenceRef, String provenanceRef,
                String operation, String purpose, String region, ProviderDataRetention providerRetention,
                Instant expiresAt, String correlationId) {
            this(sourceArtifactId, sourceVersionId, sourceKind, humanConsentDisposition, consentDecisionId,
                    sourceClockEvidenceRef, provenanceRef, Set.of(new OperationPurposePair(operation, purpose)),
                    SINGLE_OPERATION_BUNDLE_ID, region, providerRetention, expiresAt, correlationId);
        }

        static SourceInputs j18Composition(String sourceArtifactId, String sourceVersionId,
                MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, String sourceClockEvidenceRef, String provenanceRef,
                String region, ProviderDataRetention providerRetention, Instant expiresAt, String correlationId) {
            return new SourceInputs(sourceArtifactId, sourceVersionId, sourceKind, humanConsentDisposition,
                    consentDecisionId, sourceClockEvidenceRef, provenanceRef, J18_COMPOSITION_PAIRS,
                    J18_COMPOSITION_BUNDLE_ID, region, providerRetention, expiresAt, correlationId);
        }

        static SourceInputs multimodalCapture(String sourceArtifactId, String sourceVersionId,
                MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, String sourceClockEvidenceRef, String provenanceRef,
                String purpose, String region, ProviderDataRetention providerRetention,
                Instant expiresAt, String correlationId) {
            return new SourceInputs(sourceArtifactId, sourceVersionId, sourceKind, humanConsentDisposition,
                    consentDecisionId, sourceClockEvidenceRef, provenanceRef, capturePairs(purpose),
                    MULTIMODAL_CAPTURE_BUNDLE_ID, region, providerRetention, expiresAt, correlationId);
        }

        private static Set<OperationPurposePair> capturePairs(String purpose) {
            return Set.of(new OperationPurposePair("stream:multimodal", purpose),
                    new OperationPurposePair("stream:audio", purpose), new OperationPurposePair("stream:video", purpose));
        }

        SourceInputs {
            MediaArtifactVersionReference reference = new MediaArtifactVersionReference(sourceArtifactId, sourceVersionId);
            sourceArtifactId = reference.artifactId();
            sourceVersionId = reference.versionId();
            Objects.requireNonNull(sourceKind, "sourceKind");
            Objects.requireNonNull(humanConsentDisposition, "humanConsentDisposition");
            consentDecisionId = consentDecisionId == null ? "" : consentDecisionId;
            if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN) {
                if (humanConsentDisposition
                        != MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                        || !consentDecisionId.isEmpty()) {
                    throw new IllegalArgumentException("nonhuman source must explicitly exclude a consent decision");
                }
            } else if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING
                    || sourceKind == MediaSourceAuthorizationContracts.SourceKind.THIRD_PARTY) {
                if (humanConsentDisposition != MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                        || consentDecisionId.isBlank()) {
                    throw new IllegalArgumentException("human or third-party source requires an exact consent decision");
                }
                consentDecisionId = narrow(consentDecisionId, "consentDecisionId", "[A-Za-z0-9][A-Za-z0-9._:-]{0,254}");
            } else {
                throw new IllegalArgumentException("unknown source kind cannot be registered");
            }
            sourceClockEvidenceRef = narrow(sourceClockEvidenceRef, "sourceClockEvidenceRef",
                    "[A-Za-z0-9][A-Za-z0-9._:-]{0,511}");
            provenanceRef = narrow(provenanceRef, "provenanceRef", "[A-Za-z0-9][A-Za-z0-9._:-]{0,511}");
            allowedOperationPurposePairs = Set.copyOf(
                    Objects.requireNonNull(allowedOperationPurposePairs, "allowedOperationPurposePairs"));
            authorizationBundleId = narrow(authorizationBundleId, "authorizationBundleId",
                    "[a-z][a-z0-9-]{0,63}");
            if (SINGLE_OPERATION_BUNDLE_ID.equals(authorizationBundleId)) {
                if (allowedOperationPurposePairs.size() != 1) {
                    throw new IllegalArgumentException("single-operation source rights require exactly one pair");
                }
            } else if (J18_COMPOSITION_BUNDLE_ID.equals(authorizationBundleId)) {
                if (!J18_COMPOSITION_PAIRS.equals(allowedOperationPurposePairs)) {
                    throw new IllegalArgumentException("J-18 composition rights bundle must match its exact pairs");
                }
            } else if (MULTIMODAL_CAPTURE_BUNDLE_ID.equals(authorizationBundleId)) {
                String purpose = allowedOperationPurposePairs.stream().findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("capture purpose required")).purpose();
                if (!allowedOperationPurposePairs.equals(capturePairs(purpose))
                        || !"local".equals(region) || providerRetention != ProviderDataRetention.NONE) {
                    throw new IllegalArgumentException("multimodal capture rights must bind the exact local, nonretaining scope");
                }
            } else {
                throw new IllegalArgumentException("unsupported source authorization bundle");
            }
            region = narrow(region, "region", "[a-z][a-z0-9._-]{0,63}");
            if (region.contains("*")) {
                throw new IllegalArgumentException("wildcard source scope is not allowed");
            }
            Objects.requireNonNull(providerRetention, "providerRetention");
            if (providerRetention == ProviderDataRetention.UNKNOWN) {
                throw new IllegalArgumentException("providerRetention must be an explicit known value");
            }
            Objects.requireNonNull(expiresAt, "expiresAt");
            expiresAt = Instant.ofEpochMilli(expiresAt.toEpochMilli());
            correlationId = narrow(correlationId, "correlationId", "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
        }
    }

    record Result(boolean applied, boolean replayed, MediaArtifact report, MediaArtifact wav,
                  String sourceClockEvidenceRef, SourceRecord record) { }

    record SourceResult(boolean applied, boolean replayed, MediaArtifact source,
            String sourceClockEvidenceRef, String provenanceRef, String sourceWorkspaceId,
            Set<OperationPurposePair> allowedOperationPurposePairs, SourceRecord record) { }

    private record Persistence(boolean applied, boolean replayed, SourceRecord record) { }

    static final class ProvisioningException extends RuntimeException {
        private final String code;
        ProvisioningException(String code) { super(code); this.code = code; }
        ProvisioningException(String code, Throwable cause) { super(code, cause); this.code = code; }
        String code() { return code; }
    }

    private final MediaArtifactStore artifacts;
    private final MediaSourceRightsAdministration rights;
    private final Clock clock;
    private final long maximumArtifactBytes;

    MediaDevSourceRightsProvisioning(MediaArtifactStore artifacts,
            MediaSourceRightsAdministration rights, Clock clock) {
        this(artifacts, rights, clock, MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES);
    }

    MediaDevSourceRightsProvisioning(MediaArtifactStore artifacts,
            MediaSourceRightsAdministration rights, Clock clock, long maximumArtifactBytes) {
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        this.rights = Objects.requireNonNull(rights, "rights");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maximumArtifactBytes < 1 || maximumArtifactBytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
            throw new IllegalArgumentException("maximumArtifactBytes is outside the Media service limit");
        }
        this.maximumArtifactBytes = maximumArtifactBytes;
    }

    SourceResult executeSource(Mode mode, SourceInputs inputs, VerifiedIdentity identity) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(identity, "identity");
        if (!identity.idpVerified()) throw new ProvisioningException("OIDC_IDENTITY_REQUIRED");
        if (!inputs.expiresAt().isAfter(clock.instant())) {
            throw new ProvisioningException("SOURCE_RIGHTS_EXPIRY_NOT_FUTURE");
        }
        requireDevAdapters();

        String tenantId = identity.tenantId();
        String principalId = identity.principalId();
        MediaArtifactVersionReference reference = new MediaArtifactVersionReference(
                inputs.sourceArtifactId(), inputs.sourceVersionId());
        MediaArtifact source = requireOwnedSource(tenantId, principalId, reference);
        String workspaceId = exactSourceWorkspace(tenantId, principalId, source);
        verifySourceBytes(source, tenantId, principalId);

        Set<String> operations = inputs.allowedOperationPurposePairs().stream()
                .map(OperationPurposePair::operation).collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> purposes = inputs.allowedOperationPurposePairs().stream()
                .map(OperationPurposePair::purpose).collect(java.util.stream.Collectors.toUnmodifiableSet());

        RegisterRequest request = new RegisterRequest(
                tenantId, principalId, source.artifactId(), source.versionId(), source.sha256(), principalId,
                inputs.sourceKind(), inputs.humanConsentDisposition(), inputs.consentDecisionId(),
                operations, purposes, inputs.allowedOperationPurposePairs(), Set.of(inputs.region()),
                Set.of(inputs.providerRetention()), inputs.sourceClockEvidenceRef(), inputs.provenanceRef(),
                inputs.expiresAt(), inputs.correlationId(), workspaceId);
        Persistence persistence = persist(mode, request, identity);
        return new SourceResult(persistence.applied(), persistence.replayed(), source,
                inputs.sourceClockEvidenceRef(), inputs.provenanceRef(), workspaceId,
                inputs.allowedOperationPurposePairs(), persistence.record());
    }

    Result execute(Mode mode, Inputs inputs, VerifiedIdentity identity) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(identity, "identity");
        if (!identity.idpVerified()) throw new ProvisioningException("OIDC_IDENTITY_REQUIRED");
        if (inputs.expiresAt().compareTo(clock.instant()) <= 0) {
            throw new ProvisioningException("SOURCE_RIGHTS_EXPIRY_NOT_FUTURE");
        }
        requireDevAdapters();

        String tenantId = identity.tenantId();
        String principalId = identity.principalId();
        MediaArtifact report = requireOwnedArtifact(tenantId, principalId,
                new MediaArtifactVersionReference(inputs.reportArtifactId(), inputs.reportVersionId()),
                "application/json", MediaDevSourceClockEvidence.MAX_REPORT_BYTES);
        if (!MediaDevMasterRuntime.SCHEMA_MASTER.equals(report.metadata().get("masterSchema"))
                || !REPORT_KIND.equals(report.metadata().get("kind"))
                || !"DEV_ONLY".equals(report.metadata().get("scope"))) {
            throw new ProvisioningException("MASTER_REPORT_NOT_DEV_PROCEDURAL_OUTPUT");
        }

        Map<String, Object> document = readJsonArtifact(report, tenantId, principalId,
                MediaDevSourceClockEvidence.MAX_REPORT_BYTES, "MASTER_REPORT_CONTENT_INVALID");
        VerifiedSource verified = verifyReportAndWav(document, report, tenantId, principalId);
        String reportRef = MediaArtifactVersionReference.from(report).canonicalRef();
        String clockEvidenceRef = verified.clockEvidenceRef();
        if (reportRef.startsWith("fixture:") || clockEvidenceRef.startsWith("fixture:")) {
            throw new ProvisioningException("FIXTURE_EVIDENCE_NOT_ALLOWED");
        }

        String sourceWorkspaceId;
        try {
            sourceWorkspaceId = artifacts.lifecycleWorkspaceId(tenantId, principalId,
                    verified.wav().artifactId(), verified.wav().versionId()).filter(value -> !value.isBlank())
                    .orElse("");
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("SOURCE_WORKSPACE_READ_UNAVAILABLE", unavailable);
        }

        RegisterRequest request = new RegisterRequest(
                tenantId, principalId, verified.wav().artifactId(), verified.wav().versionId(),
                verified.wav().sha256(), principalId,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of(inputs.operation()), Set.of(inputs.purpose()), Set.of(inputs.region()),
                Set.of(inputs.providerRetention()), clockEvidenceRef, reportRef,
                inputs.expiresAt(), inputs.correlationId(), sourceWorkspaceId);

        Persistence persistence = persist(mode, request, identity);
        return new Result(persistence.applied(), persistence.replayed(), report, verified.wav(),
                clockEvidenceRef, persistence.record());
    }

    private Persistence persist(Mode mode, RegisterRequest request, VerifiedIdentity identity) {
        Optional<SourceRecord> existing;
        try {
            existing = rights.record(request.tenantId(), request.artifactId(), request.sourceVersion());
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("SOURCE_RIGHTS_READ_UNAVAILABLE", unavailable);
        }
        if (existing.isPresent()) {
            SourceRecord record = existing.orElseThrow();
            if (!matches(record, request) || record.revoked()) {
                throw new ProvisioningException("SOURCE_RIGHTS_REPLAY_CONFLICT");
            }
            return new Persistence(mode == Mode.APPLY, true, record);
        }
        if (mode == Mode.PLAN) return new Persistence(false, false, null);

        boolean replayed = false;
        try {
            rights.register(request, identity.toAuthenticatedPrincipal());
        } catch (RuntimeException registrationFailure) {
            // Accept a race only when the exact source-version record is present and current.
            try {
                Optional<SourceRecord> afterRace = rights.record(
                        request.tenantId(), request.artifactId(), request.sourceVersion());
                if (afterRace.isEmpty() || !matches(afterRace.orElseThrow(), request)
                        || afterRace.orElseThrow().revoked()) {
                    throw new ProvisioningException("SOURCE_RIGHTS_REGISTER_FAILED", registrationFailure);
                }
                replayed = true;
            } catch (ProvisioningException preserved) {
                throw preserved;
            } catch (RuntimeException readFailure) {
                registrationFailure.addSuppressed(readFailure);
                throw new ProvisioningException("SOURCE_RIGHTS_REGISTER_FAILED", registrationFailure);
            }
        }
        SourceRecord persisted;
        try {
            persisted = rights.record(request.tenantId(), request.artifactId(), request.sourceVersion())
                    .orElseThrow(() -> new ProvisioningException("SOURCE_RIGHTS_READBACK_MISSING"));
        } catch (ProvisioningException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("SOURCE_RIGHTS_READBACK_UNAVAILABLE", unavailable);
        }
        if (!matches(persisted, request) || persisted.revoked()) {
            throw new ProvisioningException("SOURCE_RIGHTS_READBACK_MISMATCH");
        }
        return new Persistence(true, replayed, persisted);
    }

    private void requireDevAdapters() {
        try {
            if (!artifacts.ready() || !artifacts.durable() || artifacts.productionEligible()
                    || !"s3-postgresql".equals(artifacts.storeId())) {
                throw new ProvisioningException("DEV_CANONICAL_ARTIFACT_STORE_REQUIRED");
            }
            if (!rights.ready() || rights.productionEligible()
                    || !"postgresql-media-source-rights".equals(rights.administrationId())) {
                throw new ProvisioningException("DEV_POSTGRESQL_SOURCE_RIGHTS_REQUIRED");
            }
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("DEV_SOURCE_STORAGE_UNAVAILABLE", unavailable);
        }
    }

    private MediaArtifact requireOwnedArtifact(String tenant, String principal,
            MediaArtifactVersionReference reference, String mediaType, long maximumBytes) {
        final MediaArtifact artifact;
        try {
            artifact = artifacts.artifact(tenant, reference)
                    .orElseThrow(() -> new ProvisioningException("EXACT_SOURCE_ARTIFACT_UNAVAILABLE"));
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("EXACT_SOURCE_ARTIFACT_UNAVAILABLE", unavailable);
        }
        if (!tenant.equals(artifact.tenantId()) || !principal.equals(artifact.principalId())
                || !reference.artifactId().equals(artifact.artifactId())
                || !reference.versionId().equals(artifact.versionId())
                || !mediaType.equals(artifact.contentType()) || artifact.sizeBytes() > maximumBytes) {
            throw new ProvisioningException("EXACT_SOURCE_OWNER_OR_VERSION_MISMATCH");
        }
        return artifact;
    }

    private MediaArtifact requireOwnedSource(String tenant, String principal,
            MediaArtifactVersionReference reference) {
        final MediaArtifact artifact;
        try {
            artifact = artifacts.artifact(tenant, reference)
                    .orElseThrow(() -> new ProvisioningException("EXACT_SOURCE_ARTIFACT_UNAVAILABLE"));
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("EXACT_SOURCE_ARTIFACT_UNAVAILABLE", unavailable);
        }
        if (!tenant.equals(artifact.tenantId()) || !principal.equals(artifact.principalId())
                || !reference.artifactId().equals(artifact.artifactId())
                || !reference.versionId().equals(artifact.versionId())) {
            throw new ProvisioningException("EXACT_SOURCE_OWNER_OR_VERSION_MISMATCH");
        }
        if (artifact.contentType() == null || artifact.contentType().isBlank()
                || artifact.sizeBytes() < 1 || artifact.sizeBytes() > maximumArtifactBytes) {
            throw new ProvisioningException("EXACT_SOURCE_CONTENT_BOUNDS_INVALID");
        }
        return artifact;
    }

    private String exactSourceWorkspace(String tenant, String principal, MediaArtifact source) {
        try {
            return artifacts.lifecycleWorkspaceId(tenant, principal, source.artifactId(), source.versionId())
                    .filter(value -> !value.isBlank())
                    .orElseThrow(() -> new ProvisioningException("SOURCE_WORKSPACE_READ_UNAVAILABLE"));
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (RuntimeException unavailable) {
            throw new ProvisioningException("SOURCE_WORKSPACE_READ_UNAVAILABLE", unavailable);
        }
    }

    private void verifySourceBytes(MediaArtifact source, String tenant, String principal) {
        if (source.sizeBytes() > maximumArtifactBytes) {
            throw new ProvisioningException("EXACT_SOURCE_CONTENT_BOUNDS_INVALID");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        try (DigestOutputStream sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
            Optional<ArtifactContentReadReceipt> receipt = artifacts.copyContent(tenant, principal,
                    source.artifactId(), source.version(), sink, maximumArtifactBytes);
            if (receipt.isEmpty() || receipt.orElseThrow().bytesCopied() != source.sizeBytes()
                    || !receipt.orElseThrow().sha256().equals(source.sha256())
                    || !HexFormat.of().formatHex(digest.digest()).equals(source.sha256())) {
                throw new ProvisioningException("EXACT_SOURCE_CONTENT_INVALID");
            }
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (IOException | RuntimeException unavailable) {
            throw new ProvisioningException("EXACT_SOURCE_CONTENT_INVALID", unavailable);
        }
    }

    private Map<String, Object> readJsonArtifact(MediaArtifact artifact, String tenant, String principal,
            long maxBytes, String errorCode) {
        byte[] bytes = readBytes(artifact, tenant, principal, maxBytes, errorCode);
        try {
            if (!sha256(bytes).equals(artifact.sha256())) throw new ProvisioningException(errorCode);
            return JSON.readValue(bytes, new TypeReference<Map<String, Object>>() { });
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (RuntimeException malformed) {
            throw new ProvisioningException(errorCode, malformed);
        }
    }

    private byte[] readBytes(MediaArtifact artifact, String tenant, String principal,
            long maxBytes, String errorCode) {
        ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(artifact.sizeBytes(), 8192));
        try {
            Optional<ArtifactContentReadReceipt> receipt = artifacts.copyContent(
                    tenant, principal, artifact.artifactId(), artifact.version(), output, maxBytes);
            byte[] bytes = output.toByteArray();
            if (receipt.isEmpty() || receipt.orElseThrow().bytesCopied() != artifact.sizeBytes()
                    || !receipt.orElseThrow().sha256().equals(artifact.sha256())
                    || bytes.length != artifact.sizeBytes() || !sha256(bytes).equals(artifact.sha256())) {
                throw new ProvisioningException(errorCode);
            }
            return bytes;
        } catch (ProvisioningException expected) {
            throw expected;
        } catch (IOException | RuntimeException unavailable) {
            throw new ProvisioningException(errorCode, unavailable);
        }
    }

    private VerifiedSource verifyReportAndWav(Map<String, Object> document, MediaArtifact report,
            String tenant, String principal) {
        if (!REPORT_SCHEMA.equals(document.get("schema")) || !"DEV_ONLY".equals(document.get("scope"))) {
            throw new ProvisioningException("MASTER_REPORT_SCHEMA_MISMATCH");
        }
        Map<String, Object> format = object(document.get("format"), "MASTER_REPORT_FORMAT_INVALID");
        long frames = positive(number(format.get("frames"), "MASTER_REPORT_FRAME_COUNT_INVALID"),
                "MASTER_REPORT_FRAME_COUNT_INVALID");
        if (frames > MediaDevMasterSpec.MAX_MASTER_FRAMES) {
            throw new ProvisioningException("MASTER_REPORT_FRAME_COUNT_INVALID");
        }
        if (number(format.get("sampleRate"), "MASTER_REPORT_RATE_INVALID") != MediaDevSourceClockEvidence.PCM_RATE_HZ
                || number(format.get("channels"), "MASTER_REPORT_CHANNELS_INVALID") != 2
                || number(format.get("bitsPerSample"), "MASTER_REPORT_SAMPLE_FORMAT_INVALID") != 16) {
            throw new ProvisioningException("MASTER_REPORT_SAMPLE_FORMAT_INVALID");
        }
        Map<String, Object> outputs = object(document.get("outputs"), "MASTER_REPORT_OUTPUT_MISSING");
        Map<String, Object> wavOutput = object(outputs.get("wav"), "MASTER_REPORT_WAV_OUTPUT_MISSING");
        MediaArtifactVersionReference wavReference = new MediaArtifactVersionReference(
                text(wavOutput.get("artifactId"), "MASTER_REPORT_WAV_ID_INVALID"),
                text(wavOutput.get("artifactVersionId"), "MASTER_REPORT_WAV_VERSION_INVALID"));
        MediaArtifact wav = requireOwnedArtifact(tenant, principal, wavReference, "audio/wav",
                MediaDevSourceClockEvidence.MAX_WAV_BYTES);
        if (!wav.sha256().equals(text(wavOutput.get("sha256"), "MASTER_REPORT_WAV_SHA_INVALID"))
                || wav.sizeBytes() != number(wavOutput.get("bytes"), "MASTER_REPORT_WAV_SIZE_INVALID")
                || !"audio/wav".equals(wavOutput.get("contentType"))
                || !MediaArtifactVersionReference.from(wav).canonicalRef().equals(wavOutput.get("canonicalRef"))) {
            throw new ProvisioningException("MASTER_REPORT_WAV_IDENTITY_MISMATCH");
        }

        Map<String, Object> siblings = object(report.metadata().get("siblings"), "MASTER_REPORT_LINEAGE_MISSING");
        Map<String, Object> siblingWav = object(siblings.get("wav"), "MASTER_REPORT_LINEAGE_MISSING");
        requireArtifactRef(siblingWav, wav, "MASTER_REPORT_LINEAGE_MISMATCH");

        byte[] wavBytes = readBytes(wav, tenant, principal,
                MediaDevSourceClockEvidence.MAX_WAV_BYTES, "MASTER_WAV_CONTENT_INVALID");
        MediaDevAudioWav.Pcm pcm;
        try {
            pcm = MediaDevAudioWav.parse(wavBytes, true);
        } catch (RuntimeException malformed) {
            throw new ProvisioningException("MASTER_WAV_CONTENT_INVALID", malformed);
        }
        if (pcm.sampleRate() != MediaDevSourceClockEvidence.PCM_RATE_HZ || pcm.channels() != 2
                || pcm.frames() != frames || wav.sizeBytes() != wavBytes.length) {
            throw new ProvisioningException("MASTER_WAV_CLOCK_MISMATCH");
        }

        Map<String, Object> receipt = object(document.get("sourceClockEvidence"), "SOURCE_CLOCK_RECEIPT_MISSING");
        Map<String, Object> validReceipt;
        try {
            validReceipt = MediaDevSourceClockEvidence.requireValidReceipt(
                    JSON.valueToTree(receipt), wav.sha256(), frames);
        } catch (RuntimeException malformed) {
            throw new ProvisioningException("SOURCE_CLOCK_RECEIPT_INVALID", malformed);
        }
        Map<String, Object> receiptSource = object(validReceipt.get("source"), "SOURCE_CLOCK_SOURCE_MISSING");
        requireCanonicalArtifactRef(receiptSource, wav, "SOURCE_CLOCK_SOURCE_MISMATCH");
        if (!clockId(wav.metadata()).equals(MediaDevSourceClockEvidence.clockId(validReceipt))
                || !text(wav.metadata().get("sourceClockMappingEvidenceRef"), "WAV_CLOCK_REF_MISSING")
                        .equals(MediaDevSourceClockEvidence.evidenceRef(validReceipt))
                || number(wav.metadata().get("sourceClockTicksPerSecond"), "WAV_CLOCK_RATE_MISSING")
                        != MediaDevSourceClockEvidence.PCM_RATE_HZ
                || number(wav.metadata().get("sourceDurationTicks"), "WAV_CLOCK_DURATION_MISSING") != frames
                || !text(wav.metadata().get("sourceClockEvidenceRef"), "WAV_CLOCK_EVIDENCE_REF_MISSING")
                        .equals(MediaDevSourceClockEvidence.evidenceRef(validReceipt))) {
            throw new ProvisioningException("WAV_CLOCK_METADATA_MISMATCH");
        }
        Map<String, Object> reportClock = object(report.metadata().get("sourceClockEvidence"),
                "MASTER_REPORT_CLOCK_LINEAGE_MISSING");
        if (!Arrays.equals(MediaDevSourceClockEvidence.canonicalJson(reportClock),
                MediaDevSourceClockEvidence.canonicalJson(validReceipt))
                || !MediaDevSourceClockEvidence.evidenceRef(validReceipt)
                        .equals(report.metadata().get("sourceClockEvidenceRef"))) {
            throw new ProvisioningException("MASTER_REPORT_CLOCK_LINEAGE_MISMATCH");
        }

        VerifiedGeneratorSource generator = verifyOneGeneratedSource(document, validReceipt, tenant, principal);
        verifyMasterBytes(document, wav, wavBytes, frames, tenant, principal, generator);
        return new VerifiedSource(wav, MediaDevSourceClockEvidence.evidenceRef(validReceipt));
    }

    private VerifiedGeneratorSource verifyOneGeneratedSource(Map<String, Object> document, Map<String, Object> receipt,
            String tenant, String principal) {
        Object sourcesValue = document.get("sources");
        Object stemsValue = document.get("stems");
        Object generatorsValue = receipt.get("generators");
        if (!(sourcesValue instanceof List<?> sources) || sources.size() != 1
                || !(stemsValue instanceof List<?> stems) || stems.size() != 1
                || !(generatorsValue instanceof List<?> generators) || generators.size() != 1) {
            throw new ProvisioningException("ONE_PROCEDURAL_SOURCE_REQUIRED");
        }
        Map<String, Object> sourceLineage = object(sources.getFirst(), "SOURCE_LINEAGE_INVALID");
        Map<String, Object> stemLineage = object(stems.getFirst(), "STEM_LINEAGE_INVALID");
        Map<String, Object> generatorEvidence = object(generators.getFirst(), "GENERATOR_EVIDENCE_INVALID");
        if (!"ORIGINAL_PROCEDURAL_SYNTHESIS".equals(sourceLineage.get("origin"))
                || !"ORIGINAL_PROCEDURAL_SYNTHESIS".equals(stemLineage.get("origin"))
                || !"ORIGINAL_PROCEDURAL_SYNTHESIS".equals(generatorEvidence.get("origin"))
                || !Boolean.FALSE.equals(generatorEvidence.get("thirdPartyMaterial"))) {
            throw new ProvisioningException("NON_PROCEDURAL_SOURCE_NOT_ALLOWED");
        }
        Map<String, Object> sourceRef = object(generatorEvidence.get("source"), "GENERATOR_SOURCE_REF_INVALID");
        String sourceArtifactId = text(sourceRef.get("artifactId"), "GENERATOR_SOURCE_ID_INVALID");
        String sourceVersion = text(sourceRef.get("artifactVersionId"), "GENERATOR_SOURCE_VERSION_INVALID");
        String sourceSha256 = text(sourceRef.get("sha256"), "GENERATOR_SOURCE_SHA_INVALID");
        MediaArtifactVersionReference sourceReference = new MediaArtifactVersionReference(sourceArtifactId, sourceVersion);
        MediaArtifact sourceArtifact = requireOwnedArtifact(tenant, principal, sourceReference, "audio/wav",
                MediaDevSourceClockEvidence.MAX_WAV_BYTES);
        requireCanonicalArtifactRef(sourceLineage, sourceArtifact, "MASTER_SOURCE_VERSION_MISMATCH");
        requireCanonicalArtifactRef(stemLineage, sourceArtifact, "MASTER_STEM_VERSION_MISMATCH");
        if (!sourceSha256.equals(sourceArtifact.sha256())) throw new ProvisioningException("GENERATOR_SOURCE_SHA_MISMATCH");

        Map<String, Object> specMap = object(generatorEvidence.get("spec"), "GENERATOR_SPEC_INVALID");
        MediaDevMasterSpec.Stem parsed;
        try {
            parsed = MediaDevMasterSpec.parseStem(specMap, "$.sourceClockEvidence.generators[0].spec");
        } catch (RuntimeException malformed) {
            throw new ProvisioningException("GENERATOR_SPEC_INVALID", malformed);
        }
        Map<String, Object> canonicalSpec = parsed.canonical();
        String specSha256 = MediaDevProjectRenderRuntime.sha256Hex(MediaDevSourceClockEvidence.canonicalJson(canonicalSpec));
        if (!Arrays.equals(MediaDevSourceClockEvidence.canonicalJson(specMap),
                MediaDevSourceClockEvidence.canonicalJson(canonicalSpec))
                || !specSha256.equals(generatorEvidence.get("specSha256"))
                || !specSha256.equals(stemLineage.get("generatorSpecSha256"))
                || !Arrays.equals(MediaDevSourceClockEvidence.canonicalJson(stemLineage.get("generatorSpec")),
                        MediaDevSourceClockEvidence.canonicalJson(canonicalSpec))) {
            throw new ProvisioningException("GENERATOR_SPEC_DIGEST_MISMATCH");
        }
        Map<String, Object> sourceMetadata = sourceArtifact.metadata();
        Map<String, Object> sourceGenerator = object(sourceMetadata.get("generator"), "SOURCE_GENERATOR_METADATA_MISSING");
        if (!MediaDevMasterRuntime.SCHEMA_STEM.equals(sourceMetadata.get("stemSchema"))
                || !STEM_KIND.equals(sourceMetadata.get("kind"))
                || !"DEV_ONLY".equals(sourceMetadata.get("scope"))
                || !Arrays.equals(MediaDevSourceClockEvidence.canonicalJson(sourceMetadata.get("generatorSpec")),
                        MediaDevSourceClockEvidence.canonicalJson(canonicalSpec))
                || !specSha256.equals(sourceMetadata.get("generatorSpecSha256"))
                || !MediaDevMasterDsp.SYNTH_ALGORITHM.equals(generatorEvidence.get("algorithm"))
                || !MediaDevMasterDsp.SYNTH_VERSION.equals(generatorEvidence.get("version"))
                || !MediaDevMasterDsp.SYNTH_ALGORITHM.equals(sourceGenerator.get("algorithm"))
                || !MediaDevMasterDsp.SYNTH_VERSION.equals(sourceGenerator.get("version"))
                || !Boolean.FALSE.equals(sourceGenerator.get("thirdPartyMaterial"))) {
            throw new ProvisioningException("SOURCE_GENERATOR_PROVENANCE_MISMATCH");
        }
        byte[] sourceBytes = readBytes(sourceArtifact, tenant, principal,
                MediaDevSourceClockEvidence.MAX_WAV_BYTES, "GENERATOR_SOURCE_CONTENT_INVALID");
        byte[] expected = MediaDevAudioWav.write(
                new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, parsed.channels(),
                        MediaDevMasterDsp.synthesize(parsed)),
                MediaDevMasterRuntime.ownerComment("original procedural stem", tenant, principal));
        if (!Arrays.equals(sourceBytes, expected)
                || !sha256(sourceBytes).equals(sourceArtifact.sha256())) {
            throw new ProvisioningException("PROCEDURAL_SOURCE_BYTES_MISMATCH");
        }
        return new VerifiedGeneratorSource(sourceArtifact, parsed,
                new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, parsed.channels(), MediaDevMasterDsp.synthesize(parsed)));
    }

    private void verifyMasterBytes(Map<String, Object> document, MediaArtifact wav, byte[] wavBytes, long frames,
            String tenant, String principal, VerifiedGeneratorSource generator) {
        Map<String, Object> requestDocument = new LinkedHashMap<>(
                object(document.get("request"), "MASTER_REQUEST_INVALID"));
        requestDocument.put("requestId", "source-rights-provisioning-reconstruction");
        MediaDevMasterSpec.Master request;
        try {
            request = MediaDevMasterSpec.parseMaster(requestDocument);
        } catch (RuntimeException malformed) {
            throw new ProvisioningException("MASTER_REQUEST_INVALID", malformed);
        }
        if (request.placements().size() != 1 || (request.durationFrames() != null && request.durationFrames() != frames)) {
            throw new ProvisioningException("ONE_PROCEDURAL_MASTER_PLACEMENT_REQUIRED");
        }
        MediaDevMasterSpec.Placement placement = request.placements().getFirst();
        if (!placement.artifactId().equals(generator.artifact().artifactId())
                || !placement.artifactVersionId().equals(generator.artifact().versionId())) {
            throw new ProvisioningException("MASTER_REQUEST_SOURCE_MISMATCH");
        }
        double[][] bus = MediaDevMasterDsp.mix(List.of(new MediaDevMasterDsp.Placed(
                generator.pcm().samples(), generator.pcm().channels(), placement.gainDb(), placement.pan(),
                placement.startFrame(), placement.fadeInFrames(), placement.fadeOutFrames())), (int) frames);
        MediaDevMasterDsp.Mastered mastered;
        try {
            mastered = MediaDevMasterDsp.master(bus[0], bus[1], request.targetLufs(), request.truePeakDbtp());
        } catch (RuntimeException failure) {
            throw new ProvisioningException("MASTER_RECONSTRUCTION_FAILED", failure);
        }
        byte[] expected = MediaDevAudioWav.write(
                new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, 2, mastered.pcm()),
                MediaDevMasterRuntime.ownerComment("master", tenant, principal));
        if (!Arrays.equals(wavBytes, expected) || !sha256(wavBytes).equals(wav.sha256())) {
            throw new ProvisioningException("MASTER_OUTPUT_PROVENANCE_MISMATCH");
        }
    }

    private static boolean matches(SourceRecord record, RegisterRequest request) {
        return request.tenantId().equals(record.tenantId())
                && request.principalId().equals(record.principalId())
                && request.sourceOwnerId().equals(record.sourceOwnerId())
                && request.artifactId().equals(record.artifactId())
                && request.sourceVersion().equals(record.sourceVersion())
                && request.sourceSha256().equals(record.sourceSha256())
                && request.sourceKind() == record.sourceKind()
                && request.humanConsentDisposition() == record.humanConsentDisposition()
                && request.consentDecisionId().equals(record.consentDecisionId())
                && request.allowedOperations().equals(record.allowedOperations())
                && request.allowedPurposes().equals(record.allowedPurposes())
                && request.allowedOperationPurposePairs().equals(record.allowedOperationPurposePairs())
                && request.allowedRegions().equals(record.allowedRegions())
                && request.allowedProviderRetentions().equals(record.allowedProviderRetentions())
                && request.sourceClockEvidenceRef().equals(record.sourceClockEvidenceRef())
                && request.sourceWorkspaceId().equals(record.sourceWorkspaceId())
                && request.provenanceRef().equals(record.provenanceRef())
                && request.expiresAt().equals(record.expiresAt())
                && record.revocationEpoch() == 0
                && record.revokedAt() == null
                && request.principalId().equals(record.registeredBy());
    }

    private static void requireArtifactRef(Map<String, Object> reference, MediaArtifact artifact, String code) {
        if (!artifact.artifactId().equals(reference.get("artifactId"))
                || !artifact.versionId().equals(reference.get("artifactVersionId"))
                || !artifact.sha256().equals(reference.get("sha256"))) {
            throw new ProvisioningException(code);
        }
        Object canonical = reference.get("canonicalRef");
        if (canonical != null && !MediaArtifactVersionReference.from(artifact).canonicalRef().equals(canonical)) {
            throw new ProvisioningException(code);
        }
    }

    private static void requireCanonicalArtifactRef(
            Map<String, Object> reference, MediaArtifact artifact, String code) {
        requireArtifactRef(reference, artifact, code);
        if (!MediaArtifactVersionReference.from(artifact).canonicalRef().equals(reference.get("canonicalRef"))) {
            throw new ProvisioningException(code);
        }
    }

    private static Map<String, Object> object(Object value, String code) {
        if (!(value instanceof Map<?, ?> map)) throw new ProvisioningException(code);
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new ProvisioningException(code);
            result.put(key, entry.getValue());
        }
        return Map.copyOf(result);
    }

    private static String text(Object value, String code) {
        if (!(value instanceof String text) || text.isBlank()) throw new ProvisioningException(code);
        return text;
    }

    private static long number(Object value, String code) {
        if (!(value instanceof Number number)) throw new ProvisioningException(code);
        try {
            return new java.math.BigDecimal(number.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new ProvisioningException(code, invalid);
        }
    }

    private static long positive(long value, String code) {
        if (value <= 0) throw new ProvisioningException(code);
        return value;
    }

    private static String clockId(Map<String, Object> metadata) {
        return text(metadata.get("sourceClockId"), "WAV_CLOCK_ID_MISSING");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String narrow(String value, String name, String pattern) {
        if (value == null || !value.equals(value.strip()) || !value.matches(pattern)
                || value.toLowerCase(java.util.Locale.ROOT).contains("fixture")) {
            throw new IllegalArgumentException(name + " must be a bounded exact non-fixture value");
        }
        return value;
    }

    private record VerifiedSource(MediaArtifact wav, String clockEvidenceRef) { }
    private record VerifiedGeneratorSource(
            MediaArtifact artifact, MediaDevMasterSpec.Stem spec, MediaDevAudioWav.Pcm pcm) { }

}
