package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Exact-output adapter into the authoritative append-only Media rights ledger. */
final class MediaDevDerivedLicenseSupport {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(tools.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    record Input(MediaArtifact artifact, Resolution admission) {
        Input { Objects.requireNonNull(artifact, "artifact"); }
    }

    record Result(boolean registered, String reason, String attestationId, boolean replayed,
                  List<DerivedLicenseParent> parents, Set<String> allowedPurposes, String attribution,
                  String provenanceRef, String provenanceSha256) {
        Result {
            parents = List.copyOf(parents);
            allowedPurposes = Set.copyOf(allowedPurposes);
        }

        Map<String, Object> view() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("scope", Scope.PROCESSING.name());
            out.put("status", registered ? "ADMITTED" : "NOT_APPLICABLE");
            out.put("reason", reason);
            if (registered) {
                out.put("origin", AttestationOrigin.DERIVED_LICENSE.name());
                out.put("attestationId", attestationId);
                out.put("replayed", replayed);
                out.put("parentAttestationIds", parents.stream().map(DerivedLicenseParent::attestationId).sorted().toList());
                out.put("contentContributingInputs", parents.stream().map(DerivedLicenseParent::artifactVersionRef).sorted().toList());
                out.put("allowedProcessingPurposes", allowedPurposes.stream().sorted().toList());
                out.put("requiredAttribution", attribution);
                out.put("provenanceRef", provenanceRef);
                out.put("provenanceSha256", provenanceSha256);
            }
            return Map.copyOf(out);
        }

        static Result notApplicable(String reason) {
            return new Result(false, reason, "", false, List.of(), Set.of(), "", "", "");
        }
    }

    static final class RegistrationFailure extends RuntimeException {
        private final int status;
        private final String code;

        RegistrationFailure(int status, String code, String message) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
        }

        int status() { return status; }
        String code() { return code; }
    }

    private MediaDevDerivedLicenseSupport() { }

    /** One bounded rights-finalization budget, separate from the already bounded media transform. */
    static MediaOperationDeadline deadline(Duration budget) {
        Objects.requireNonNull(budget, "budget");
        if (budget.isZero() || budget.isNegative()) throw new IllegalArgumentException("budget must be positive");
        final long budgetNanos = budget.toNanos();
        final long started = System.nanoTime();
        return () -> budgetNanos - Math.max(0L, System.nanoTime() - started);
    }

    static String engineVersion(String version) {
        if (version == null || version.isBlank()) throw failure(503, "DERIVED_TRANSFORM_VERSION_UNAVAILABLE");
        if (version.length() <= 128) return version;
        return version.substring(0, 96) + "+sha256:" +
                MediaDevProjectRenderRuntime.sha256Hex(version.getBytes(StandardCharsets.UTF_8)).substring(0, 24);
    }

    /** Finalize a published output from exact, currently admitted content inputs. Replays use the same
     * immutable parameters and therefore recover the same derived registration. */
    static void finalizeOutputs(MediaDevProjectRenderRuntime.RegistrationContext context,
                                MediaRuntime runtime, RightsConsentResolver resolver, MediaDevRightsRuntime registrar,
                                List<MediaArtifact> outputs, List<MediaArtifact> sources, String operation,
                                String profile, String engine, String version, Map<String, Object> parameters) {
        if (resolver == null) return;
        MediaOperationDeadline deadline = deadline(Duration.ofSeconds(30));
        List<Input> inputs = new ArrayList<>();
        try {
            for (MediaArtifact source : sources) {
                deadline.requireRemainingNanos();
                Resolution admission = resolver.resolve(new ResolutionRequest(source.tenantId(), source.artifactId(),
                        source.versionId(), source.sha256(), Scope.PROCESSING, operation), deadline);
                // Legacy unlicensed derivatives can have no direct statement while their original source
                // is checked by the existing lane. Do not manufacture a derived license for them.
                if (!admission.admitted() && sources.size() == 1
                        && admission.reasons().equals(Set.of(com.ghatana.media.runtime.MediaRightsConsentContracts.Reason.NO_ATTESTATION))) return;
                if (!admission.admitted()) throw failure(409, "DERIVED_LICENSE_INPUT_NOT_CURRENT");
                inputs.add(new Input(source, admission));
            }
            for (MediaArtifact output : outputs) {
                register(context, runtime, resolver, registrar == null ? null : registrar.authority(), registrar,
                        output, inputs, operation, profile, engine, engineVersion(version), parameters, deadline);
            }
        } catch (RuntimeException uncertain) {
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "published output exact derived-rights finalization could not be confirmed");
        }
    }

    static Result register(MediaDevProjectRenderRuntime.RegistrationContext context,
                           MediaRuntime runtime,
                           RightsConsentResolver rights,
                           MediaRightsConsentAuthority authority,
                           MediaDevRightsRuntime registrar,
                           MediaArtifact output,
                           List<Input> inputs,
                           String operation,
                           String profile,
                           String engine,
                           String engineVersion,
                           Map<String, Object> transformationParameters,
                           MediaOperationDeadline deadline) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(rights, "rights");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(deadline, "deadline");
        deadline.requireRemainingNanos();
        if (inputs.isEmpty()) return Result.notApplicable("NO_CONTENT_CONTRIBUTING_INPUTS");

        // Without the selected authoritative store there is no catalog-backed lineage to register. Preserve
        // existing non-catalog development paths without requiring a dedicated license registrar.
        if (authority == null || !rights.resolverId().equals(authority.resolverId())) {
            return Result.notApplicable("NO_VERIFIED_LICENSE_PARENT");
        }

        boolean catalogLicenseEvidence = false;
        Map<String, AttestationRecord> selectedRecords = new LinkedHashMap<>();
        for (Input input : inputs) {
            if (input.admission() == null || !input.admission().admitted()) continue;
            if (!authority.resolverId().equals(input.admission().resolverId())) continue;
            for (String id : input.admission().attestationIds().stream().sorted().toList()) {
                deadline.requireRemainingNanos();
                final AttestationRecord record;
                try {
                    record = authority.find(input.artifact().tenantId(), id, deadline).orElseThrow(() ->
                            failure(503, "DERIVED_LICENSE_PARENT_UNAVAILABLE"));
                } catch (RegistrationFailure refused) {
                    throw refused;
                } catch (MediaOperationDeadline.DeadlineExceededException expired) {
                    throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
                } catch (RuntimeException unavailable) {
                    throw failure(503, "DERIVED_LICENSE_PARENT_UNAVAILABLE");
                }
                selectedRecords.put(id, record);
                if (record.attestation().origin() == AttestationOrigin.VERIFIED_LICENSE
                        || record.attestation().origin() == AttestationOrigin.DERIVED_LICENSE) {
                    catalogLicenseEvidence = true;
                }
            }
        }
        if (!catalogLicenseEvidence) return Result.notApplicable("NO_VERIFIED_LICENSE_PARENT");
        if (registrar == null) throw failure(503, "DERIVED_LICENSE_REGISTRAR_UNAVAILABLE");

        List<DerivedLicenseParent> parents = new ArrayList<>();
        Set<String> contentInputs = new LinkedHashSet<>();
        Instant now = Instant.now();
        for (Input input : inputs) {
            if (input.admission() == null || !input.admission().admitted()) {
                throw failure(409, "DERIVED_LICENSE_INPUT_NOT_CURRENT");
            }
            MediaArtifact source = input.artifact();
            String exactInput = source.artifactId() + "@" + source.versionId() + "#" + source.sha256();
            if (!contentInputs.add(exactInput)) continue;
            List<DerivedLicenseParent> sourceParents = new ArrayList<>();
            for (String id : input.admission().attestationIds().stream().sorted().toList()) {
                final AttestationRecord record;
                try {
                    deadline.requireRemainingNanos();
                    record = selectedRecords.get(id);
                    if (record == null) throw failure(503, "DERIVED_LICENSE_PARENT_UNAVAILABLE");
                } catch (RegistrationFailure refused) {
                    throw refused;
                } catch (MediaOperationDeadline.DeadlineExceededException expired) {
                    throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
                }
                var attestation = record.attestation();
                if (attestation.origin() != AttestationOrigin.VERIFIED_LICENSE
                        && attestation.origin() != AttestationOrigin.DERIVED_LICENSE) continue;
                if (!attestation.tenantId().equals(source.tenantId())
                        || !attestation.artifactId().equals(source.artifactId())
                        || !attestation.artifactVersion().equals(source.versionId())
                        || !attestation.contentSha256().equals(source.sha256())
                        || attestation.statementKind() != StatementKind.MEDIA_RIGHTS
                        || !attestation.scopes().equals(Set.of(Scope.PROCESSING))
                        || attestation.expiresAt() == null
                        || !attestation.expiresAt().isAfter(now)
                        || record.revocation() != null
                        || !record.admits(Scope.PROCESSING, now)) {
                    throw failure(409, "DERIVED_LICENSE_PARENT_NOT_CURRENT");
                }
                if (attestation.origin() == AttestationOrigin.VERIFIED_LICENSE) {
                    var license = attestation.verifiedLicenseProvenance();
                    if (license == null || !license.preparedArtifactSha256().equals(source.sha256())
                            || !license.allowedProcessingPurposes().contains(operation)) {
                        throw failure(409, "DERIVED_LICENSE_PURPOSE_NOT_ALLOWED");
                    }
                    sourceParents.add(new DerivedLicenseParent(attestation.attestationId(), attestation.artifactId(),
                            attestation.artifactVersion(), attestation.contentSha256(), attestation.expiresAt(), license));
                } else {
                    DerivedLicenseProvenance derived = attestation.derivedLicenseProvenance();
                    if (derived == null || !derived.outputSha256().equals(source.sha256())
                            || !derived.allowedProcessingPurposes().contains(operation)) {
                        throw failure(409, "DERIVED_LICENSE_PURPOSE_NOT_ALLOWED");
                    }
                    sourceParents.add(DerivedLicenseParent.derivedLicense(attestation.attestationId(),
                            attestation.artifactId(), attestation.artifactVersion(), attestation.contentSha256(),
                            attestation.expiresAt(), derived));
                }
            }
            if (sourceParents.isEmpty()) {
                // A license-derived output cannot silently omit a content-contributing input with another rights basis.
                throw failure(409, "DERIVED_LICENSE_INPUT_BASIS_UNSUPPORTED");
            }
            parents.addAll(sourceParents);
        }
        if (parents.isEmpty()) return Result.notApplicable("NO_VERIFIED_LICENSE_PARENT");

        final MediaDevProjectRenderRuntime.RegistrationAuthority membership;
        try {
            membership = context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, deadline);
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
        }
        if (membership.kind() != MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.SHARED_MEMBERSHIP) {
            throw failure(403, "DERIVED_LICENSE_SHARED_MEMBERSHIP_REQUIRED");
        }
        final MediaArtifact exactOutput;
        final String workspace;
        try {
            deadline.requireRemainingNanos();
            exactOutput = runtime.artifact(output.tenantId(), context.principalId(),
                    new com.ghatana.media.runtime.MediaArtifactVersionReference(output.artifactId(), output.versionId()), deadline)
                    .orElseThrow(() -> failure(503, "DERIVED_OUTPUT_READBACK_UNAVAILABLE"));
            workspace = runtime.artifactWorkspaceId(output.tenantId(), context.principalId(),
                    output.artifactId(), output.versionId(), deadline).orElseThrow(() ->
                    failure(503, "DERIVED_OUTPUT_WORKSPACE_UNAVAILABLE"));
            deadline.requireRemainingNanos();
        } catch (RegistrationFailure refused) {
            throw refused;
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
        } catch (RuntimeException unavailable) {
            throw failure(503, "DERIVED_OUTPUT_READBACK_UNAVAILABLE");
        }
        if (!exactOutput.tenantId().equals(output.tenantId())
                || !exactOutput.principalId().equals(context.principalId())
                || !exactOutput.artifactId().equals(output.artifactId())
                || !exactOutput.versionId().equals(output.versionId())
                || !exactOutput.sha256().equals(output.sha256())
                || exactOutput.sizeBytes() != output.sizeBytes()
                || !exactOutput.contentType().equals(output.contentType())
                || !workspace.equals(context.workspaceId())) {
            throw failure(409, "DERIVED_OUTPUT_BINDING_MISMATCH");
        }

        TreeSet<String> purposes = null;
        TreeSet<String> attributions = new TreeSet<>();
        Instant expiresAt = exactOutput.expiresAt();
        for (DerivedLicenseParent parent : parents) {
            if (purposes == null) purposes = new TreeSet<>(parent.allowedProcessingPurposes());
            else purposes.retainAll(parent.allowedProcessingPurposes());
            if (parent.parentExpiresAt().isBefore(expiresAt)) expiresAt = parent.parentExpiresAt();
            String attribution = parent.requiredAttribution();
            if (!attribution.isBlank() && !attribution.equals("Attribution not required")) attributions.add(attribution);
        }
        if (purposes == null || purposes.isEmpty() || !purposes.contains(operation)) {
            throw failure(409, "DERIVED_LICENSE_TERMS_UNSUPPORTED");
        }
        Map<String, Object> parameters = new LinkedHashMap<>(transformationParameters);
        parameters.put("schema", "media.dev.derived-transform-provenance.v1");
        parameters.put("operation", operation);
        parameters.put("contentContributingInputs", parents.stream()
                .map(DerivedLicenseParent::artifactVersionRef).sorted().toList());
        parameters.put("output", Map.of("artifactId", exactOutput.artifactId(), "artifactVersionId",
                exactOutput.versionId(), "sha256", exactOutput.sha256(), "contentType", exactOutput.contentType()));
        String parametersJson = canonicalJson(parameters);
        String provenanceSha = MediaDevProjectRenderRuntime.sha256Hex(parametersJson.getBytes(StandardCharsets.UTF_8));
        String attribution = String.join("\n", attributions);
        DerivedLicenseProvenance provenance = new DerivedLicenseProvenance(exactOutput.sha256(), parents,
                operation, profile, engine, engineVersion, parametersJson, "sha256:" + provenanceSha,
                provenanceSha, attribution, purposes);
        DerivedLicenseRegistration registration = new DerivedLicenseRegistration(exactOutput.artifactId(),
                exactOutput.versionId(), exactOutput.sha256(), expiresAt, provenance);

        final MediaRightsConsentAuthority.DerivedLicenseRegistrationResult created;
        try {
            deadline.requireRemainingNanos();
            created = registrar.registerDerivedLicense(exactOutput.tenantId(), registration, deadline);
            deadline.requireRemainingNanos();
        } catch (MediaDevRightsRuntime.LicenseRegistrationException rejected) {
            int status = rejected.code() == MediaDevRightsRuntime.LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR
                    ? 403 : rejected.code() == MediaDevRightsRuntime.LicenseRegistrationCode.DERIVED_REGISTRAR_UNAVAILABLE
                            ? 503 : 409;
            throw failure(status, "DERIVED_LICENSE_REGISTRATION_REFUSED");
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
        }

        String attestationId = created.record().attestation().attestationId();
        final AttestationRecord durable;
        try {
            deadline.requireRemainingNanos();
            durable = authority.find(exactOutput.tenantId(), attestationId, deadline)
                    .orElseThrow(() -> failure(503, "DERIVED_LICENSE_READBACK_FAILED"));
            deadline.requireRemainingNanos();
        } catch (RegistrationFailure refused) {
            throw refused;
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
        } catch (RuntimeException unavailable) {
            throw failure(503, "DERIVED_LICENSE_READBACK_FAILED");
        }
        if (!durable.attestation().tenantId().equals(exactOutput.tenantId())
                || durable.attestation().origin() != AttestationOrigin.DERIVED_LICENSE
                || durable.attestation().statementKind() != StatementKind.MEDIA_RIGHTS
                || !durable.attestation().scopes().equals(Set.of(Scope.PROCESSING))
                || !durable.attestation().artifactId().equals(exactOutput.artifactId())
                || !durable.attestation().artifactVersion().equals(exactOutput.versionId())
                || !durable.attestation().contentSha256().equals(exactOutput.sha256())
                || !durable.attestation().expiresAt().equals(expiresAt)
                || !Objects.equals(durable.attestation().derivedLicenseProvenance(), provenance)
                || durable.revocation() != null || !durable.admits(Scope.PROCESSING, Instant.now())) {
            throw failure(503, "DERIVED_LICENSE_READBACK_FAILED");
        }
        final Resolution outputAdmission;
        try {
            outputAdmission = authority.resolve(new ResolutionRequest(exactOutput.tenantId(),
                    exactOutput.artifactId(), exactOutput.versionId(), exactOutput.sha256(), Scope.PROCESSING, operation),
                    deadline);
            deadline.requireRemainingNanos();
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
        }
        if (!outputAdmission.admitted() || !outputAdmission.attestationIds().contains(attestationId)) {
            throw failure(503, "DERIVED_LICENSE_READBACK_FAILED");
        }
        // A derived attestation is not a source-use grant. Register only the exact mapped uses through
        // the separately authenticated registrar; the source authority checks every nonhuman leaf.
        var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(purposes);
        if (!pairs.isEmpty()) {
            var operations = pairs.stream().map(MediaSourceRightsAdministration.OperationPurposePair::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var allowed = pairs.stream().map(MediaSourceRightsAdministration.OperationPurposePair::purpose)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var request = new MediaSourceRightsAdministration.RegisterRequest(exactOutput.tenantId(),
                    exactOutput.principalId(), exactOutput.artifactId(), exactOutput.versionId(), exactOutput.sha256(),
                    MediaSourceRightsAdministration.derivedSourceOwner(attestationId),
                    MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    operations, allowed, pairs, Set.of("local"), MediaSourceRightsAdministration.licensedRetentions(pairs),
                    "source-clock:not-applicable:license:" + attestationId, "derived-license:" + attestationId,
                    Instant.ofEpochMilli(expiresAt.toEpochMilli()), "derived-source-use:" + attestationId,
                    workspace, attestationId);
            try {
                var source = registrar.registerDerivedSource(request, deadline);
                if (!source.principalId().equals(exactOutput.principalId())
                        || !source.sourceWorkspaceId().equals(workspace)
                        || !source.licenseAttestationId().equals(attestationId)
                        || !source.allowedOperationPurposePairs().equals(pairs)) {
                    throw failure(503, "DERIVED_SOURCE_READBACK_FAILED");
                }
            } catch (RegistrationFailure refused) {
                throw refused;
            } catch (MediaOperationDeadline.DeadlineExceededException expired) {
                throw failure(503, "DERIVED_LICENSE_FINALIZATION_UNKNOWN");
            } catch (RuntimeException unavailable) {
                throw failure(503, "DERIVED_SOURCE_RIGHTS_UNAVAILABLE");
            }
        }
        return new Result(true, "REGISTERED", attestationId, created.replayed(), parents,
                purposes, attribution, provenance.provenanceRef(), provenanceSha);
    }

    private static String canonicalJson(Map<String, Object> value) {
        try {
            return new String(JSON.writeValueAsBytes(value), StandardCharsets.UTF_8);
        } catch (RuntimeException failure) {
            throw new RegistrationFailure(422, "DERIVED_TRANSFORM_PROVENANCE_INVALID",
                    "transformation parameters could not be frozen as canonical JSON");
        }
    }

    private static RegistrationFailure failure(int status, String code) {
        return new RegistrationFailure(status, code,
                "the exact source rights, output binding, or derived-rights readback could not be confirmed");
    }
}
