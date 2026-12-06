package com.ghatana.media.launcher;

import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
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
                runMaster(args, verified, token);
                return;
            }
            Parsed parsed = parse(args);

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
                MediaDevSourceRightsProvisioning.Result result = new MediaDevSourceRightsProvisioning(
                        artifacts, rights, Clock.systemUTC()).execute(parsed.mode(), parsed.inputs(), verified.identity());
                Map<String, Object> output = new HashMap<>();
                output.put("status", parsed.mode() == MediaDevSourceRightsProvisioning.Mode.PLAN
                        ? (result.replayed() ? "ALREADY_REGISTERED_EXACT" : "PLAN_VALID")
                        : (result.replayed() ? "APPLIED_EXACT_REPLAY" : "APPLIED"));
                output.put("source", MediaArtifactVersionReference.from(result.wav()).canonicalRef());
                output.put("sourceSha256", result.wav().sha256());
                output.put("provenance", MediaArtifactVersionReference.from(result.report()).canonicalRef());
                output.put("sourceClockEvidenceRef", result.sourceClockEvidenceRef());
                output.put("rightsRecordPersisted", result.record() != null);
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

    /**
     * Generates the fixture's DEV master through the checked-in runtime against ephemeral Postgres/S3 stores.
     * This intentionally bypasses MediaRuntime.compose/readiness; its native policy/feed remains unavailable.
     */
    private static void runMaster(String[] args, OidcAccessTokenVerifier.Result verified, String ownerBearer)
            throws Exception {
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
        String baseUrl = "http://127.0.0.1:" + requiredEnvironment("MEDIA_HTTP_PORT");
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
            // The in-process producer context is a local DEV test fixture only. Every actual output still crosses
            // the authenticated upload API below, which rechecks the current workspace authority from the OIDC token.
            MediaDevProjectRenderRuntime.OutputRegistrar registrar = new MediaDevProjectRenderRuntime.OutputRegistrar() {
                @Override
                public MediaDevProjectRenderRuntime.Registered register(String requestTenant, String requestPrincipal,
                        UploadRequest request, String idempotencyKey, byte[] bytes) {
                    throw new SecurityException("source-rights fixture requires a server-resolved workspace context");
                }

                @Override
                public MediaDevProjectRenderRuntime.Registered register(
                        MediaDevProjectRenderRuntime.RegistrationContext context, UploadRequest request,
                        String idempotencyKey, byte[] bytes) {
                    if (!expectedWorkspace.equals(context.workspaceId())) {
                        throw new SecurityException("source-rights fixture workspace context mismatch");
                    }
                    return registerThroughAuthenticatedHttp(runtime, artifacts, baseUrl, ownerBearer,
                            expectedWorkspace, context.tenantId(), context.principalId(), request, idempotencyKey, bytes);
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
            if (!MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE.equals(operationScope)) {
                throw new SecurityException("source-rights fixture does not authorize this operation");
            }
            return new MediaDevProjectRenderRuntime.RegistrationAuthority(identity.tenantId(), identity.principalId(),
                    workspaceId, operationScope,
                    MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                    null, null, null, null);
        });
    }

    /**
     * Registers DEV master outputs through the same authenticated, workspace-bound upload routes used by clients.
     * The completion response intentionally omits the immutable version ID, so the harness reads that exact owner
     * artifact back from the runtime store and checks its persisted workspace attribution before returning it.
     */
    private static MediaDevProjectRenderRuntime.Registered registerThroughAuthenticatedHttp(
            MediaRuntime runtime, MediaArtifactStore artifacts, String baseUrl, String ownerBearer,
            String expectedWorkspace, String tenant, String principal, UploadRequest request,
            String idempotencyKey, byte[] bytes) {
        if (!tenant.equals(request.tenantId()) || !principal.equals(request.principalId())
                || request.expectedSizeBytes() != bytes.length) {
            throw new IllegalArgumentException("MASTER_UPLOAD_IDENTITY_OR_SIZE_MISMATCH");
        }
        try {
            HttpClient client = HttpClient.newBuilder().build();
            Map<String, Object> body = Map.of(
                    "tenantId", request.tenantId(),
                    "principalId", request.principalId(),
                    "fileName", request.fileName(),
                    "contentType", request.contentType(),
                    "expectedSizeBytes", request.expectedSizeBytes(),
                    "expectedSha256", request.expectedSha256(),
                    "classification", request.classification(),
                    "retention", request.retention().toString(),
                    "metadata", request.metadata());
            HttpResponse<String> begun = client.send(HttpRequest.newBuilder(URI.create(baseUrl
                            + "/api/v1/artifacts/uploads"))
                    .header("X-Tenant-Id", tenant)
                    .header("Authorization", "Bearer " + ownerBearer)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            requireStatus(begun, 201, "MASTER_UPLOAD_BEGIN_FAILED");
            var beginBody = JSON.readTree(begun.body());
            String uploadId = beginBody.path("uploadId").asString();
            if (uploadId.isBlank()) throw new IllegalStateException("MASTER_UPLOAD_ID_MISSING");
            boolean replayed = UploadStatus.COMPLETED.name().equals(beginBody.path("status").asString());

            if (UploadStatus.OPEN.name().equals(beginBody.path("status").asString())) {
                int chunkBytes = Math.max(1, runtime.config().maximumChunkBytes());
                int chunkIndex = 0;
                for (int offset = 0; offset < bytes.length; offset += chunkBytes, chunkIndex++) {
                    byte[] part = java.util.Arrays.copyOfRange(bytes, offset,
                            Math.min(bytes.length, offset + chunkBytes));
                    HttpResponse<String> appended = client.send(HttpRequest.newBuilder(URI.create(baseUrl
                                    + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/" + chunkIndex))
                            .header("X-Tenant-Id", tenant)
                            .header("Authorization", "Bearer " + ownerBearer)
                            .header("Content-Type", "application/octet-stream")
                            .header("X-Chunk-SHA256", sha256Hex(part))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(part)).build(),
                            HttpResponse.BodyHandlers.ofString());
                    requireStatus(appended, 200, "MASTER_UPLOAD_CHUNK_FAILED");
                }
            } else if (!replayed) {
                throw new IllegalStateException("MASTER_UPLOAD_STATUS_UNSUPPORTED");
            }

            HttpResponse<String> completed = client.send(HttpRequest.newBuilder(URI.create(baseUrl
                            + "/api/v1/artifacts/uploads/" + uploadId + "/complete"))
                    .header("X-Tenant-Id", tenant)
                    .header("Authorization", "Bearer " + ownerBearer)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            requireStatus(completed, 201, "MASTER_UPLOAD_COMPLETE_FAILED");
            var completionBody = JSON.readTree(completed.body());
            String artifactId = completionBody.path("artifactId").asString();
            if (artifactId.isBlank()) throw new IllegalStateException("MASTER_ARTIFACT_ID_MISSING");
            var receipt = artifacts.findUploadReceipt(tenant, principal, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("MASTER_UPLOAD_RECEIPT_READBACK_UNAVAILABLE"));
            if (receipt.session().status() != UploadStatus.COMPLETED || !artifactId.equals(receipt.artifactId())) {
                throw new IllegalStateException("MASTER_UPLOAD_RECEIPT_IDENTITY_MISMATCH");
            }
            MediaArtifact artifact = receipt.artifact()
                    .orElseThrow(() -> new IllegalStateException("MASTER_ARTIFACT_OWNER_READBACK_UNAVAILABLE"));
            if (!artifact.fileName().equals(request.fileName())
                    || !artifact.contentType().equals(request.contentType())
                    || artifact.sizeBytes() != bytes.length
                    || !artifact.sha256().equals(request.expectedSha256())
                    || !artifactId.equals(completionBody.path("artifactId").asString())
                    || !artifact.sha256().equals(completionBody.path("sha256").asString())) {
                throw new IllegalStateException("MASTER_ARTIFACT_EXACT_READBACK_MISMATCH");
            }
            String persistedWorkspace = runtime.artifactWorkspaceId(
                    tenant, principal, artifact.artifactId(), artifact.versionId())
                    .orElseThrow(() -> new IllegalStateException("MASTER_ARTIFACT_WORKSPACE_READBACK_UNAVAILABLE"));
            if (!expectedWorkspace.equals(persistedWorkspace)) {
                throw new IllegalStateException("MASTER_ARTIFACT_WORKSPACE_READBACK_MISMATCH");
            }
            return new MediaDevProjectRenderRuntime.Registered(artifact, replayed);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MASTER_AUTHENTICATED_UPLOAD_INTERRUPTED", interrupted);
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            throw new IllegalStateException("MASTER_AUTHENTICATED_UPLOAD_FAILED", failure);
        }
    }

    private static void requireStatus(HttpResponse<String> response, int expected, String errorCode) {
        if (response.statusCode() != expected) {
            throw new IllegalStateException(errorCode + ":HTTP_" + response.statusCode());
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static String sha256Hex(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value));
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

    private static Parsed parse(String[] args) {
        if (args == null || args.length != 17) throw new IllegalArgumentException("EXACT_INPUTS_REQUIRED");
        MediaDevSourceRightsProvisioning.Mode mode = switch (args[0]) {
            case "plan" -> MediaDevSourceRightsProvisioning.Mode.PLAN;
            case "apply" -> MediaDevSourceRightsProvisioning.Mode.APPLY;
            default -> throw new IllegalArgumentException("MODE_REQUIRED");
        };
        Map<String, String> values = new HashMap<>();
        for (int index = 1; index < args.length; index += 2) {
            String key = args[index];
            if (values.putIfAbsent(key, args[index + 1]) != null) throw new IllegalArgumentException("DUPLICATE_INPUT");
        }
        List<String> required = List.of("--report-artifact-id", "--report-version-id", "--operation", "--purpose",
                "--region", "--provider-retention", "--expires-at", "--correlation-id");
        if (values.size() != required.size() || !values.keySet().containsAll(required)) {
            throw new IllegalArgumentException("EXACT_INPUTS_REQUIRED");
        }
        ProviderDataRetention retention = ProviderDataRetention.valueOf(values.get("--provider-retention"));
        Instant expiresAt = Instant.parse(values.get("--expires-at"));
        return new Parsed(mode, new MediaDevSourceRightsProvisioning.Inputs(
                values.get("--report-artifact-id"), values.get("--report-version-id"),
                values.get("--operation"), values.get("--purpose"), values.get("--region"),
                retention, expiresAt, values.get("--correlation-id")));
    }

    private record Parsed(MediaDevSourceRightsProvisioning.Mode mode,
            MediaDevSourceRightsProvisioning.Inputs inputs) { }
}
