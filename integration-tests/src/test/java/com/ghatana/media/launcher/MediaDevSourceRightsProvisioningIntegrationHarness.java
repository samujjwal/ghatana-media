package com.ghatana.media.launcher;

import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/** Test-only process harness for the core provisioner; it deliberately does not exercise deployer target binding. */
public final class MediaDevSourceRightsProvisioningIntegrationHarness {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MediaDevSourceRightsProvisioningIntegrationHarness() { }

    public static void main(String[] args) {
        try {
            if (!"dev".equals(System.getenv().getOrDefault("MEDIA_RUNTIME_ENVIRONMENT", ""))) {
                throw new IllegalArgumentException("DEV_PROFILE_REQUIRED");
            }
            if (!"true".equalsIgnoreCase(System.getenv().get("MEDIA_OIDC_REQUIRED"))) {
                throw new IllegalArgumentException("OIDC_REQUIRED_MUST_BE_TRUE");
            }
            String token = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            OidcAccessTokenVerifier verifier = OidcAccessTokenVerifier.fromEnvironment(System.getenv(), Clock.systemUTC())
                    .orElseThrow(() -> new IllegalArgumentException("OIDC_CONFIGURATION_REQUIRED"));
            OidcAccessTokenVerifier.Result verified = verifier.verifyToken(token);
            if (!verified.verified()
                    || !verified.permissions().contains(MediaDevSourceRightsProvisioningCommand.OPERATOR_PERMISSION)) {
                throw new IllegalArgumentException("VERIFIED_SOURCE_OWNER_OPERATOR_REQUIRED");
            }
            if (args.length > 0 && "master".equals(args[0])) {
                runMaster(args, verified);
                return;
            }
            if (args.length > 0 && "image-upload".equals(args[0])) {
                runSourceImageUpload(args, verified);
                return;
            }
            if (args.length > 0 && "revoke".equals(args[0])) {
                revokeOwnedSource(args, verified);
                return;
            }
            MediaDevSourceRightsProvisioningCommand.Parsed parsed =
                    MediaDevSourceRightsProvisioningCommand.parse(args);

            // Test-only ephemeral target: the integration test owns the Postgres/LocalStack containers. Production
            // command target admission remains separately gated by the root-managed exact target allowlist.
            List<MediaArtifactStore> stores = ServiceLoader.load(MediaArtifactStore.class).stream()
                    .map(ServiceLoader.Provider::get).toList();
            List<MediaSourceRightsAdministration> rightsStores = ServiceLoader
                    .load(MediaSourceRightsAdministration.class).stream().map(ServiceLoader.Provider::get).toList();
            if (stores.size() != 1 || rightsStores.size() != 1) {
                throw new IllegalStateException("UNIQUE_DURABLE_DEV_STORES_REQUIRED");
            }
            MediaArtifactStore artifacts = stores.getFirst();
            MediaSourceRightsAdministration rights = rightsStores.getFirst();
            try (artifacts; rights) {
                Map<String, Object> output = new HashMap<>();
                MediaDevSourceRightsProvisioning provisioning = new MediaDevSourceRightsProvisioning(
                        artifacts, rights, Clock.systemUTC());
                if (parsed.sourceInputs() != null) {
                    var sourceInputs = parsed.sourceInputs();
                    var result = provisioning.executeSource(parsed.mode(), sourceInputs, verified.identity());
                    output.put("status", parsed.mode() == MediaDevSourceRightsProvisioning.Mode.PLAN
                            ? (result.replayed() ? "ALREADY_REGISTERED_EXACT" : "PLAN_VALID")
                            : (result.replayed() ? "APPLIED_EXACT_REPLAY" : "APPLIED"));
                    output.put("source", MediaArtifactVersionReference.from(result.source()).canonicalRef());
                    output.put("sourceSha256", result.source().sha256());
                    output.put("tenantId", verified.identity().tenantId());
                    output.put("principalId", verified.identity().principalId());
                    output.put("sourceOwnerId", verified.identity().principalId());
                    output.put("sourceWorkspaceId", result.sourceWorkspaceId());
                    output.put("authorizationBundle", sourceInputs.authorizationBundleId());
                    output.put("allowedOperationPurposePairs", result.allowedOperationPurposePairs().stream()
                            .sorted(java.util.Comparator.comparing(
                                    com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair::operation)
                                    .thenComparing(
                                            com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair::purpose))
                            .map(pair -> Map.of("operation", pair.operation(), "purpose", pair.purpose())).toList());
                    output.put("allowedRegions", List.of(sourceInputs.region()));
                    output.put("providerRetention", sourceInputs.providerRetention().name());
                    output.put("expiresAt", sourceInputs.expiresAt().toString());
                    output.put("correlationId", sourceInputs.correlationId());
                    output.put("provenance", result.provenanceRef());
                    output.put("sourceClockEvidenceRef", result.sourceClockEvidenceRef());
                    output.put("sourceKind", sourceInputs.sourceKind().name());
                    output.put("humanConsentDisposition", sourceInputs.humanConsentDisposition().name());
                    output.put("consentDecisionId", sourceInputs.consentDecisionId());
                    output.put("rightsRecordPersisted", result.record() != null);
                } else {
                    var result = provisioning.execute(parsed.mode(), parsed.inputs(), verified.identity());
                    output.put("status", parsed.mode() == MediaDevSourceRightsProvisioning.Mode.PLAN
                            ? (result.replayed() ? "ALREADY_REGISTERED_EXACT" : "PLAN_VALID")
                            : (result.replayed() ? "APPLIED_EXACT_REPLAY" : "APPLIED"));
                    output.put("source", MediaArtifactVersionReference.from(result.wav()).canonicalRef());
                    output.put("sourceSha256", result.wav().sha256());
                    output.put("provenance", MediaArtifactVersionReference.from(result.report()).canonicalRef());
                    output.put("sourceClockEvidenceRef", result.sourceClockEvidenceRef());
                    output.put("rightsRecordPersisted", result.record() != null);
                }
                System.out.println(JSON.writeValueAsString(output));
            }
        } catch (MediaDevSourceRightsProvisioning.ProvisioningException failure) {
            System.err.println(failure.code());
            System.exit(3);
        } catch (Exception failure) {
            System.err.println(failure.getMessage() == null ? "SOURCE_RIGHTS_INTEGRATION_FAILED" : failure.getMessage());
            System.exit(2);
        }
    }

    /** Revokes only an exact source owned by the verified operator in the isolated DEV store. */
    private static void revokeOwnedSource(String[] args, OidcAccessTokenVerifier.Result verified) {
        if (args.length != 5 || !verified.identity().idpVerified()
                || !"true".equalsIgnoreCase(System.getenv("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION"))
                || !args[3].matches("[0-9a-f]{64}") || !args[4].matches("[a-zA-Z0-9-]{1,100}")) {
            throw new IllegalArgumentException("EXACT_DEV_SOURCE_OWNER_REQUIRED");
        }
        var candidates = ServiceLoader.load(MediaSourceRightsAdministration.class).stream()
                .map(ServiceLoader.Provider::get).toList();
        if (candidates.size() != 1) {
            closeAll(candidates);
            throw new IllegalStateException("UNIQUE_DURABLE_DEV_STORES_REQUIRED");
        }
        try (var rights = candidates.getFirst()) {
            if (!rights.ready() || rights.productionEligible()
                    || !"postgresql-media-source-rights".equals(rights.administrationId())) {
                throw new IllegalStateException("DEV_POSTGRESQL_SOURCE_RIGHTS_REQUIRED");
            }
            var identity = verified.identity();
            var before = rights.record(identity.tenantId(), args[1], args[2])
                    .orElseThrow(() -> new IllegalArgumentException("EXACT_SOURCE_NOT_FOUND"));
            if (!identity.principalId().equals(before.principalId())
                    || !identity.principalId().equals(before.sourceOwnerId())
                    || !args[3].equals(before.sourceSha256()) || before.revoked()) {
                throw new SecurityException("EXACT_SOURCE_OWNER_REQUIRED");
            }
            var revoked = rights.revoke(identity.tenantId(), args[1], args[2],
                    identity.toAuthenticatedPrincipal(), args[4]).orElseThrow();
            var persisted = rights.record(identity.tenantId(), args[1], args[2]).orElseThrow();
            if (!revoked.revoked() || revoked.revocationEpoch() != before.revocationEpoch() + 1
                    || !revoked.equals(persisted)) {
                throw new IllegalStateException("SOURCE_REVOCATION_READBACK_MISMATCH");
            }
            System.out.println(JSON.writeValueAsString(Map.of("status", "REVOKED", "artifactId", args[1],
                    "artifactVersionId", args[2], "sha256", args[3], "revocationEpoch", persisted.revocationEpoch())));
        }
    }

    /** Uploads a synthetic owner image version through the selected durable artifact-store contract. */
    private static void runSourceImageUpload(String[] args, OidcAccessTokenVerifier.Result verified) throws Exception {
        var identity = verified.identity();
        if (args.length != 2 || !args[1].matches("[a-f0-9]{32}") || !verified.verified()
                || !identity.idpVerified() || !verified.permissions().contains("media:artifact:create")) {
            throw new IllegalArgumentException("VERIFIED_SOURCE_IMAGE_OWNER_REQUIRED");
        }
        String run = args[1];
        String workspaceId = requiredEnvironment("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID");
        byte[] png = new byte[24];
        byte[] pngHeader = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a};
        System.arraycopy(pngHeader, 0, png, 0, pngHeader.length);
        System.arraycopy(java.util.HexFormat.of().parseHex(run), 0, png, pngHeader.length, 16);
        String sha256 = sha256Hex(png);
        String fileName = "owner-source-" + run + ".png";
        UploadRequest request = new UploadRequest(identity.tenantId(), identity.principalId(),
                fileName, "image/png", png.length, sha256,
                "INTERNAL", Duration.ofDays(30), Map.of("scope", "DEV_ONLY", "fixture", "synthetic-owner-image"));
        MediaArtifactStore artifacts = exactlyOneReady(ServiceLoader.load(MediaArtifactStore.class).stream()
                .map(ServiceLoader.Provider::get).toList(), MediaArtifactStore::ready, "ARTIFACT_STORE");
        if (!artifacts.durable() || artifacts.productionEligible() || !"s3-postgresql".equals(artifacts.storeId())) {
            closeAll(List.of(artifacts));
            throw new IllegalStateException("EPHEMERAL_POSTGRES_S3_ARTIFACT_STORE_REQUIRED");
        }
        try (artifacts) {
            String uploadKey = "source-rights-owner-image-" + run;
            var upload = artifacts.begin(request, uploadKey, workspaceId);
            artifacts.append(identity.tenantId(), identity.principalId(), upload.uploadId(), 0, png);
            MediaArtifact created = artifacts.complete(identity.tenantId(), identity.principalId(), upload.uploadId());
            MediaArtifact exact = artifacts.artifact(identity.tenantId(),
                            new MediaArtifactVersionReference(created.artifactId(), created.versionId()))
                    .orElseThrow(() -> new IllegalStateException("SOURCE_IMAGE_EXACT_READBACK_MISSING"));
            String persistedWorkspace = artifacts.lifecycleWorkspaceId(identity.tenantId(), identity.principalId(),
                    exact.artifactId(), exact.versionId())
                    .orElseThrow(() -> new IllegalStateException("SOURCE_IMAGE_WORKSPACE_READBACK_MISSING"));
            if (!created.artifactId().equals(exact.artifactId())
                    || !created.versionId().equals(exact.versionId())
                    || !identity.tenantId().equals(exact.tenantId())
                    || !identity.principalId().equals(exact.principalId())
                    || !workspaceId.equals(persistedWorkspace)
                    || !fileName.equals(exact.fileName())
                    || !sha256.equals(exact.sha256()) || exact.sizeBytes() != png.length
                    || !"image/png".equals(exact.contentType())) {
                throw new IllegalStateException("SOURCE_IMAGE_EXACT_READBACK_MISMATCH");
            }
            System.out.println(JSON.writeValueAsString(Map.of(
                    "artifactId", exact.artifactId(), "artifactVersionId", exact.versionId(),
                    "canonicalRef", MediaArtifactVersionReference.from(exact).canonicalRef(),
                    "sha256", exact.sha256(), "contentType", exact.contentType(),
                    "workspaceId", persistedWorkspace)));
        }
    }

    /**
     * Generates the fixture's DEV master through the checked-in runtime against ephemeral Postgres/S3 stores.
     * This intentionally bypasses MediaRuntime.compose/readiness; its native policy/feed remains unavailable.
     */
    private static void runMaster(String[] args, OidcAccessTokenVerifier.Result verified) throws Exception {
        if (args.length != 2 || !args[1].matches("[a-f0-9]{32}")) {
            throw new IllegalArgumentException("MASTER_FIXTURE_RUN_ID_REQUIRED");
        }
        if (!verified.identity().idpVerified()
                || !verified.permissions().containsAll(List.of("media:artifact:create", "media:artifact:read"))) {
            throw new IllegalArgumentException("VERIFIED_DEV_ARTIFACT_OWNER_REQUIRED");
        }
        var identity = verified.identity();
        String tenant = identity.tenantId();
        String principal = identity.principalId();
        String expectedWorkspace = requiredEnvironment("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID");
        Map<String, String> environment = new HashMap<>(System.getenv());
        MediaRuntimeConfig config = MediaRuntimeConfig.fromEnvironment(environment);
        if (!config.runtimeEnabled() || !"dev".equals(config.profile()) || config.productionLike()) {
            throw new IllegalArgumentException("DEV_RUNTIME_REQUIRED");
        }

        MediaArtifactStore artifacts = exactlyOneReady(ServiceLoader.load(MediaArtifactStore.class).stream()
                .map(ServiceLoader.Provider::get).toList(), MediaArtifactStore::ready, "ARTIFACT_STORE");
        MediaJobStore jobs = exactlyOneReady(ServiceLoader.load(MediaJobStore.class).stream()
                .map(ServiceLoader.Provider::get).toList(), MediaJobStore::ready, "JOB_STORE");
        MediaStreamSessionStore streams = exactlyOneReady(ServiceLoader.load(MediaStreamSessionStore.class).stream()
                .map(ServiceLoader.Provider::get).toList(), MediaStreamSessionStore::ready, "STREAM_STORE");
        if (!artifacts.durable() || artifacts.productionEligible() || !"s3-postgresql".equals(artifacts.storeId())) {
            close(artifacts, jobs, streams);
            throw new IllegalStateException("EPHEMERAL_POSTGRES_S3_ARTIFACT_STORE_REQUIRED");
        }
        if (!"postgresql".equals(jobs.storeId()) || !"postgresql".equals(streams.storeId())) {
            close(artifacts, jobs, streams);
            throw new IllegalStateException("EPHEMERAL_POSTGRES_RUNTIME_STORES_REQUIRED");
        }

        String run = args[1];
        try (MediaRuntime runtime = new MediaRuntime(config, artifacts, jobs, streams, null,
                     MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                     List.of(), List.of(), List.of(), null, null, Clock.systemUTC(), null,
                     MediaNativeLifecycleFeedService.unavailable());
                MediaDevRequestLedger ledger = MediaDevRequestLedger.inMemory()) {
            if (runtime.nativeLifecycleFeed().ready()) {
                throw new IllegalStateException("NATIVE_POLICY_FEED_MUST_REMAIN_UNAVAILABLE");
            }
            String configuredFfmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
            Path ffmpeg = configuredFfmpeg == null || configuredFfmpeg.isBlank()
                    ? null : Path.of(configuredFfmpeg);
            // This test harness validates persistence through its exact durable store. The real authenticated
            // upload route is exercised by MediaDevMasterIT; no HTTP server is started by this core-provisioner IT.
            MediaDevProjectRenderRuntime.OutputRegistrar registrar = new MediaDevProjectRenderRuntime.OutputRegistrar() {
                @Override
                public MediaDevProjectRenderRuntime.Registered register(
                        MediaDevProjectRenderRuntime.RegistrationContext context, UploadRequest request,
                        String idempotencyKey, byte[] bytes) {
                    if (!expectedWorkspace.equals(context.workspaceId())
                            || !identity.tenantId().equals(context.tenantId())
                            || !identity.principalId().equals(context.principalId())) {
                        throw new SecurityException("source-rights fixture identity/workspace context mismatch");
                    }
                    return registerInDurableStore(runtime, artifacts, expectedWorkspace,
                            context.tenantId(), context.principalId(), request, idempotencyKey, bytes);
                }
            };
            MediaDevMasterRuntime master = new MediaDevMasterRuntime(runtime, ffmpeg,
                    com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver.unavailable(),
                    registrar,
                    ledger);
            var stemRequest = MediaDevMasterSpec.parseStemRequest(Map.of(
                    "requestId", "source-rights-stem-" + run,
                    "spec", Map.of("kind", "TONE", "durationMs", 500, "frequencyHz", 440.0)));
            MediaDevMasterRuntime.StemResult stem = master.generateStem(
                    fixtureRegistrationContext(identity.toAuthenticatedPrincipal(), expectedWorkspace, stemRequest.requestId()),
                    tenant, principal, stemRequest);
            var masterRequest = MediaDevMasterSpec.parseMaster(Map.of(
                    "requestId", "source-rights-master-" + run,
                    "stems", List.of(Map.of("artifactId", stem.artifact().artifactId(),
                            "artifactVersionId", stem.artifact().versionId(), "gainDb", 0.0,
                            "pan", 0.0, "startFrame", 0, "fadeInFrames", 0, "fadeOutFrames", 0)),
                    "durationFrames", 24_000,
                    "target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0)));
            MediaDevMasterRuntime.MasterResult result = master.master(
                    fixtureRegistrationContext(identity.toAuthenticatedPrincipal(), expectedWorkspace, masterRequest.requestId()),
                    tenant, principal, masterRequest);
            Map<String, Object> output = Map.of(
                    "scope", "DEV_ONLY",
                    "wav", Map.of("artifactId", result.wav().artifactId(),
                            "artifactVersionId", result.wav().versionId(), "sha256", result.wav().sha256()),
                    "reportArtifact", Map.of("artifactId", result.report().artifactId(),
                            "artifactVersionId", result.report().versionId(), "sha256", result.report().sha256()),
                    "report", result.document());
            System.out.println(JSON.writeValueAsString(output));
        }
    }

    private static MediaDevProjectRenderRuntime.RegistrationContext fixtureRegistrationContext(
            AuthenticatedPrincipal identity, String workspaceId, String requestId) {
        return new MediaDevProjectRenderRuntime.RegistrationContext(identity, workspaceId, requestId, operationScope -> {
            if (!MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE.equals(operationScope)
                    && !MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE.equals(operationScope)) {
                throw new SecurityException("source-rights fixture does not authorize this operation");
            }
            return new MediaDevProjectRenderRuntime.RegistrationAuthority(identity.tenantId(), identity.principalId(),
                    workspaceId, operationScope,
                    MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                    null, null, null, null);
        });
    }

    /** Persists one exact synthetic DEV output through the fixture's durable Postgres/S3 store. */
    private static MediaDevProjectRenderRuntime.Registered registerInDurableStore(
            MediaRuntime runtime, MediaArtifactStore artifacts, String expectedWorkspace,
            String tenant, String principal, UploadRequest request, String idempotencyKey, byte[] bytes) {
        if (!tenant.equals(request.tenantId()) || !principal.equals(request.principalId())
                || request.expectedSizeBytes() != bytes.length
                || !request.expectedSha256().equals(sha256Hex(bytes))) {
            throw new IllegalArgumentException("MASTER_UPLOAD_IDENTITY_OR_SIZE_MISMATCH");
        }
        var begun = artifacts.begin(request, idempotencyKey, expectedWorkspace);
        boolean replayed = begun.status() == UploadStatus.COMPLETED;
        if (begun.status() == UploadStatus.OPEN) {
            int chunkBytes = Math.max(1, runtime.config().maximumChunkBytes());
            int chunkIndex = 0;
            for (int offset = 0; offset < bytes.length; offset += chunkBytes, chunkIndex++) {
                byte[] part = java.util.Arrays.copyOfRange(bytes, offset,
                        Math.min(bytes.length, offset + chunkBytes));
                artifacts.append(tenant, principal, begun.uploadId(), chunkIndex, part);
            }
            artifacts.complete(tenant, principal, begun.uploadId());
        } else if (!replayed) {
            throw new IllegalStateException("MASTER_UPLOAD_STATUS_UNSUPPORTED");
        }
        var receipt = artifacts.findUploadReceipt(tenant, principal, idempotencyKey)
                .filter(value -> value.session().status() == UploadStatus.COMPLETED)
                .orElseThrow(() -> new IllegalStateException("MASTER_UPLOAD_RECEIPT_READBACK_UNAVAILABLE"));
        MediaArtifact created = receipt.artifact()
                .orElseThrow(() -> new IllegalStateException("MASTER_ARTIFACT_OWNER_READBACK_UNAVAILABLE"));
        MediaArtifact exact = artifacts.artifact(tenant,
                        new MediaArtifactVersionReference(created.artifactId(), created.versionId()))
                .orElseThrow(() -> new IllegalStateException("MASTER_ARTIFACT_EXACT_READBACK_MISSING"));
        String persistedWorkspace = artifacts.lifecycleWorkspaceId(tenant, principal,
                        exact.artifactId(), exact.versionId())
                .orElseThrow(() -> new IllegalStateException("MASTER_ARTIFACT_WORKSPACE_READBACK_UNAVAILABLE"));
        if (!expectedWorkspace.equals(persistedWorkspace)
                || !tenant.equals(exact.tenantId()) || !principal.equals(exact.principalId())
                || !request.fileName().equals(exact.fileName())
                || !request.contentType().equals(exact.contentType())
                || exact.sizeBytes() != bytes.length || !exact.sha256().equals(request.expectedSha256())) {
            throw new IllegalStateException("MASTER_ARTIFACT_EXACT_READBACK_MISMATCH");
        }
        return new MediaDevProjectRenderRuntime.Registered(exact, replayed);
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static String sha256Hex(byte[] value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static <T> T exactlyOneReady(List<T> candidates, java.util.function.Predicate<T> ready, String name) {
        List<T> selected = candidates.stream().filter(ready).toList();
        if (selected.size() != 1) {
            closeAll(candidates);
            throw new IllegalStateException("EXACTLY_ONE_READY_" + name + "_REQUIRED");
        }
        T chosen = selected.getFirst();
        for (T candidate : candidates) if (candidate != chosen) closeAll(List.of(candidate));
        return chosen;
    }

    private static void close(MediaArtifactStore artifacts, MediaJobStore jobs, MediaStreamSessionStore streams) {
        closeAll(List.of(streams, jobs, artifacts));
    }

    private static void closeAll(List<?> values) {
        RuntimeException failure = null;
        for (Object value : values) {
            if (!(value instanceof AutoCloseable closeable)) continue;
            try { closeable.close(); }
            catch (Exception closeFailure) {
                if (failure == null) failure = new IllegalStateException("TEST_STORE_CLOSE_FAILED", closeFailure);
                else failure.addSuppressed(closeFailure);
            }
        }
        if (failure != null) throw failure;
    }

}
