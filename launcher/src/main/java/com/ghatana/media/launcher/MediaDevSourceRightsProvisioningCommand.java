package com.ghatana.media.launcher;

import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaDeploymentProfiles;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

/** Private DEV_ONLY operator command; it is packaged as its own distribution entry point. */
public final class MediaDevSourceRightsProvisioningCommand {
    private static final String OIDC_REQUIRED_ENV = "MEDIA_OIDC_REQUIRED";
    static final String OPERATOR_PERMISSION = "media:source-rights:dev:provision";
    private static final int MAX_TOKEN_CHARS = 16_384;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> BASE_OPTIONS = Set.of("--region", "--provider-retention",
            "--expires-at", "--correlation-id");
    private static final Set<String> OPERATION_PURPOSE_OPTIONS = Set.of("--operation", "--purpose");
    private static final Set<String> COMMON_OPTIONS = Set.of("--operation", "--purpose", "--region",
            "--provider-retention", "--expires-at", "--correlation-id");
    private static final Set<String> BUNDLE_OPTIONS = Set.of("--authorization-bundle");
    private static final Set<String> REPORT_OPTIONS = Set.of("--report-artifact-id", "--report-version-id");
    private static final Set<String> SOURCE_OPTIONS = Set.of("--source-artifact-id", "--source-version-id",
            "--source-kind", "--human-consent-disposition", "--consent-decision-id",
            "--source-clock-evidence-ref", "--provenance-ref");

    private MediaDevSourceRightsProvisioningCommand() { }

    public static void main(String[] args) {
        int status = run(args, System.getenv(), System.in, System.out, System.err, Clock.systemUTC());
        if (status != 0) System.exit(status);
    }

    static int run(String[] args, Map<String, String> environment, InputStream input,
            PrintStream output, PrintStream error, Clock clock) {
        try {
            String profile = MediaDeploymentProfiles.canonical(environment.getOrDefault(
                    "MEDIA_RUNTIME_ENVIRONMENT", environment.getOrDefault("MEDIA_PROFILE", "local")));
            if (!"dev".equals(profile)) throw new CommandFailure("DEV_PROFILE_REQUIRED");
            MediaRuntimeConfig runtimeConfig = MediaRuntimeConfig.fromEnvironment(environment);
            // This root-managed exact target binding must pass before ServiceLoader can construct a provider;
            // the PostgreSQL adapter runs Flyway from its constructor.
            MediaDevSourceRightsTargetAllowlist.requireExactDevTarget(environment);

            String token = readToken(input);
            if (!"true".equalsIgnoreCase(environment.get(OIDC_REQUIRED_ENV))) {
                throw new CommandFailure("OIDC_REQUIRED_MUST_BE_TRUE");
            }
            OidcAccessTokenVerifier verifier = OidcAccessTokenVerifier.fromEnvironment(environment, clock)
                    .orElseThrow(() -> new CommandFailure("OIDC_CONFIGURATION_REQUIRED"));
            OidcAccessTokenVerifier.Result verified = verifier.verifyToken(token);
            if (!verified.verified() || !verified.permissions().contains(OPERATOR_PERMISSION)) {
                throw new CommandFailure("VERIFIED_SOURCE_OWNER_OPERATOR_REQUIRED");
            }
            VerifiedIdentity identity = verified.identity();
            Parsed parsed = parse(args);

            List<MediaArtifactStore> stores = ServiceLoader.load(MediaArtifactStore.class).stream()
                    .map(ServiceLoader.Provider::get).toList();
            List<MediaSourceRightsAdministration> administrations = ServiceLoader
                    .load(MediaSourceRightsAdministration.class).stream().map(ServiceLoader.Provider::get).toList();
            if (stores.size() != 1 || administrations.size() != 1) {
                closeAll(stores, administrations);
                throw new CommandFailure("UNIQUE_DURABLE_DEV_STORES_REQUIRED");
            }
            MediaArtifactStore store = stores.getFirst();
            MediaSourceRightsAdministration rights = administrations.getFirst();
            try (store; rights) {
                MediaDevSourceRightsProvisioning provisioning = new MediaDevSourceRightsProvisioning(
                        store, rights, clock, runtimeConfig.maximumArtifactBytes());
                Map<String, Object> response = new HashMap<>();
                if (parsed.sourceInputs() != null) {
                    MediaDevSourceRightsProvisioning.SourceInputs sourceInputs = parsed.sourceInputs();
                    MediaDevSourceRightsProvisioning.SourceResult result = provisioning.executeSource(
                            parsed.mode(), sourceInputs, identity);
                    response.put("status", parsed.mode() == MediaDevSourceRightsProvisioning.Mode.PLAN
                            ? (result.replayed() ? "ALREADY_REGISTERED_EXACT" : "PLAN_VALID")
                            : (result.replayed() ? "APPLIED_EXACT_REPLAY" : "APPLIED"));
                    response.put("source", com.ghatana.media.runtime.MediaArtifactVersionReference
                            .from(result.source()).canonicalRef());
                    response.put("sourceSha256", result.source().sha256());
                    response.put("tenantId", identity.tenantId());
                    response.put("principalId", identity.principalId());
                    response.put("sourceOwnerId", identity.principalId());
                    response.put("sourceWorkspaceId", result.sourceWorkspaceId());
                    response.put("authorizationBundle", sourceInputs.authorizationBundleId());
                    response.put("allowedOperationPurposePairs", result.allowedOperationPurposePairs().stream()
                            .sorted(java.util.Comparator.comparing(
                                    com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair::operation)
                                    .thenComparing(
                                            com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair::purpose))
                            .map(pair -> Map.of("operation", pair.operation(), "purpose", pair.purpose())).toList());
                    response.put("allowedRegions", List.of(sourceInputs.region()));
                    response.put("providerRetention", sourceInputs.providerRetention().name());
                    response.put("expiresAt", sourceInputs.expiresAt().toString());
                    response.put("correlationId", sourceInputs.correlationId());
                    response.put("provenance", result.provenanceRef());
                    response.put("sourceClockEvidenceRef", result.sourceClockEvidenceRef());
                    response.put("sourceKind", sourceInputs.sourceKind().name());
                    response.put("humanConsentDisposition", sourceInputs.humanConsentDisposition().name());
                    response.put("consentDecisionId", sourceInputs.consentDecisionId());
                    response.put("rightsRecordPersisted", result.record() != null);
                } else {
                    MediaDevSourceRightsProvisioning.Result result = provisioning.execute(
                            parsed.mode(), parsed.inputs(), identity);
                    response.put("status", parsed.mode() == MediaDevSourceRightsProvisioning.Mode.PLAN
                            ? (result.replayed() ? "ALREADY_REGISTERED_EXACT" : "PLAN_VALID")
                            : (result.replayed() ? "APPLIED_EXACT_REPLAY" : "APPLIED"));
                    response.put("source", com.ghatana.media.runtime.MediaArtifactVersionReference
                            .from(result.wav()).canonicalRef());
                    response.put("sourceSha256", result.wav().sha256());
                    response.put("provenance", com.ghatana.media.runtime.MediaArtifactVersionReference
                            .from(result.report()).canonicalRef());
                    response.put("sourceClockEvidenceRef", result.sourceClockEvidenceRef());
                    response.put("rightsRecordPersisted", result.record() != null);
                }
                output.println(JSON.writeValueAsString(response));
                return 0;
            }
        } catch (CommandFailure failure) {
            error.println(failure.code);
            return 2;
        } catch (MediaDevSourceRightsTargetAllowlist.TargetGuardException failure) {
            error.println(failure.code());
            return 2;
        } catch (MediaDevSourceRightsProvisioning.ProvisioningException failure) {
            error.println(failure.code());
            return 3;
        } catch (IllegalArgumentException failure) {
            error.println("INVALID_INPUT");
            return 2;
        } catch (Exception failure) {
            error.println("SOURCE_RIGHTS_PROVISIONING_FAILED");
            return 3;
        }
    }

    static Parsed parse(String[] args) {
        if (args == null || args.length < 1) throw new CommandFailure("MODE_REQUIRED_PLAN_OR_APPLY");
        MediaDevSourceRightsProvisioning.Mode mode = switch (args[0]) {
            case "plan" -> MediaDevSourceRightsProvisioning.Mode.PLAN;
            case "apply" -> MediaDevSourceRightsProvisioning.Mode.APPLY;
            default -> throw new CommandFailure("MODE_REQUIRED_PLAN_OR_APPLY");
        };
        if ((args.length - 1) % 2 != 0) throw new CommandFailure("EXACT_OPTIONS_REQUIRED");
        Map<String, String> values = new HashMap<>();
        for (int index = 1; index < args.length; index += 2) {
            String key = args[index];
            String value = args[index + 1];
            if (!BASE_OPTIONS.contains(key) && !OPERATION_PURPOSE_OPTIONS.contains(key)
                    && !BUNDLE_OPTIONS.contains(key) && !REPORT_OPTIONS.contains(key) && !SOURCE_OPTIONS.contains(key)
                    || value == null || values.putIfAbsent(key, value) != null) {
                throw new CommandFailure("INVALID_OR_DUPLICATE_OPTION");
            }
        }
        boolean reportMode = values.keySet().containsAll(COMMON_OPTIONS)
                && values.keySet().containsAll(REPORT_OPTIONS)
                && values.keySet().size() == COMMON_OPTIONS.size() + REPORT_OPTIONS.size();
        boolean sourceMode = values.keySet().containsAll(COMMON_OPTIONS)
                && values.keySet().containsAll(SOURCE_OPTIONS)
                && values.keySet().size() == COMMON_OPTIONS.size() + SOURCE_OPTIONS.size();
        Set<String> bundleSourceRequired = new java.util.HashSet<>(BASE_OPTIONS);
        bundleSourceRequired.addAll(BUNDLE_OPTIONS);
        bundleSourceRequired.addAll(SOURCE_OPTIONS);
        boolean bundleSourceMode = values.keySet().containsAll(bundleSourceRequired)
                && values.keySet().size() == bundleSourceRequired.size();
        Set<String> captureBundleRequired = new java.util.HashSet<>(bundleSourceRequired);
        captureBundleRequired.add("--purpose");
        boolean captureBundleMode = values.keySet().containsAll(captureBundleRequired)
                && values.keySet().size() == captureBundleRequired.size()
                && MediaDevSourceRightsProvisioning.MULTIMODAL_CAPTURE_BUNDLE_ID.equals(values.get("--authorization-bundle"));
        if (!reportMode && !sourceMode && !bundleSourceMode && !captureBundleMode) {
            throw new CommandFailure("EXACT_OPTIONS_REQUIRED");
        }
        ProviderDataRetention retention;
        try {
            retention = ProviderDataRetention.valueOf(values.get("--provider-retention"));
        } catch (IllegalArgumentException invalid) {
            throw new CommandFailure("KNOWN_PROVIDER_RETENTION_REQUIRED");
        }
        if (retention == ProviderDataRetention.UNKNOWN) throw new CommandFailure("KNOWN_PROVIDER_RETENTION_REQUIRED");
        final Instant expiresAt;
        try {
            expiresAt = Instant.parse(values.get("--expires-at"));
        } catch (RuntimeException invalid) {
            throw new CommandFailure("ISO_INSTANT_EXPIRY_REQUIRED");
        }
        if (sourceMode || bundleSourceMode || captureBundleMode) {
            final MediaSourceAuthorizationContracts.SourceKind sourceKind;
            final MediaSourceAuthorizationContracts.HumanConsentDisposition consentDisposition;
            try {
                sourceKind = MediaSourceAuthorizationContracts.SourceKind.valueOf(values.get("--source-kind"));
                consentDisposition = MediaSourceAuthorizationContracts.HumanConsentDisposition.valueOf(
                        values.get("--human-consent-disposition"));
            } catch (RuntimeException invalid) {
                throw new CommandFailure("SOURCE_KIND_AND_CONSENT_DISPOSITION_REQUIRED");
            }
            MediaDevSourceRightsProvisioning.SourceInputs sourceInputs;
            if (captureBundleMode) {
                sourceInputs = MediaDevSourceRightsProvisioning.SourceInputs.multimodalCapture(
                        values.get("--source-artifact-id"), values.get("--source-version-id"), sourceKind,
                        consentDisposition, values.get("--consent-decision-id"),
                        values.get("--source-clock-evidence-ref"), values.get("--provenance-ref"),
                        values.get("--purpose"), values.get("--region"), retention, expiresAt, values.get("--correlation-id"));
            } else if (bundleSourceMode) {
                if (!MediaDevSourceRightsProvisioning.J18_COMPOSITION_BUNDLE_ID.equals(
                        values.get("--authorization-bundle"))) {
                    throw new CommandFailure("UNSUPPORTED_SOURCE_AUTHORIZATION_BUNDLE");
                }
                sourceInputs = MediaDevSourceRightsProvisioning.SourceInputs.j18Composition(
                        values.get("--source-artifact-id"), values.get("--source-version-id"), sourceKind,
                        consentDisposition, values.get("--consent-decision-id"),
                        values.get("--source-clock-evidence-ref"), values.get("--provenance-ref"),
                        values.get("--region"), retention, expiresAt, values.get("--correlation-id"));
            } else {
                sourceInputs = new MediaDevSourceRightsProvisioning.SourceInputs(
                        values.get("--source-artifact-id"), values.get("--source-version-id"), sourceKind,
                        consentDisposition, values.get("--consent-decision-id"),
                        values.get("--source-clock-evidence-ref"), values.get("--provenance-ref"),
                        values.get("--operation"), values.get("--purpose"), values.get("--region"),
                        retention, expiresAt, values.get("--correlation-id"));
            }
            return new Parsed(mode, null, sourceInputs);
        }
        return new Parsed(mode, new MediaDevSourceRightsProvisioning.Inputs(
                values.get("--report-artifact-id"), values.get("--report-version-id"),
                values.get("--operation"), values.get("--purpose"), values.get("--region"),
                retention, expiresAt, values.get("--correlation-id")), null);
    }

    private static String readToken(InputStream input) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            String token = reader.readLine();
            if (token == null || token.isBlank() || token.length() > MAX_TOKEN_CHARS
                    || token.chars().anyMatch(Character::isISOControl)) {
                throw new CommandFailure("OIDC_ACCESS_TOKEN_REQUIRED_ON_STDIN");
            }
            String trailing = reader.readLine();
            if (trailing != null && !trailing.isBlank()) throw new CommandFailure("SINGLE_TOKEN_LINE_REQUIRED");
            return token;
        } catch (java.io.IOException failure) {
            throw new CommandFailure("OIDC_ACCESS_TOKEN_READ_FAILED");
        }
    }

    private static void closeAll(List<MediaArtifactStore> stores,
            List<MediaSourceRightsAdministration> administrations) {
        stores.forEach(value -> { try { value.close(); } catch (Exception ignored) { } });
        administrations.forEach(value -> { try { value.close(); } catch (Exception ignored) { } });
    }

    record Parsed(MediaDevSourceRightsProvisioning.Mode mode,
            MediaDevSourceRightsProvisioning.Inputs inputs,
            MediaDevSourceRightsProvisioning.SourceInputs sourceInputs) { }

    private static final class CommandFailure extends RuntimeException {
        private final String code;
        private CommandFailure(String code) {
            super(code);
            this.code = code;
        }
    }

}
