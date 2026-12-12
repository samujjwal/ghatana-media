package com.ghatana.media.launcher;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import com.ghatana.launcher.routemanifest.RouteEntry;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies that executable HTTP routes, the generated route inventory, and OpenAPI describe the same API. */
class MediaHttpContractParityTest {
    private static final Set<String> HTTP_METHODS = Set.of(
            "get", "put", "post", "delete", "patch", "options", "head");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    @Test
    void runtimeManifestRouteInventoryAndOpenApiOperationsAreIdentical() throws Exception {
        JsonNode routeDocument = JSON.readTree(Files.readString(repositoryFile("config/route-manifest.json")));
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        assertThat(openApi.path("security").isArray()).isTrue();
        assertThat(openApi.path("security").size()).isGreaterThan(0);

        Map<String, JsonNode> configuredRoutes = new HashMap<>();
        for (JsonNode route : routeDocument.path("routes")) {
            configuredRoutes.put(route.path("id").asText(), route);
        }
        Set<String> runtimeRoutes = MediaRouteManifest.all().stream()
                .map(MediaHttpContractParityTest::routeId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> operationIds = new java.util.HashSet<>();

        Map<String, JsonNode> documentedOperations = new HashMap<>();
        JsonNode paths = openApi.path("paths");
        Iterator<String> pathNames = paths.propertyNames().iterator();
        while (pathNames.hasNext()) {
            String path = pathNames.next();
            JsonNode pathItem = paths.path(path);
            Iterator<String> methods = pathItem.propertyNames().iterator();
            while (methods.hasNext()) {
                String method = methods.next().toLowerCase(java.util.Locale.ROOT);
                if (!HTTP_METHODS.contains(method)) continue;
                JsonNode operation = pathItem.path(method);
                String id = method.toUpperCase(java.util.Locale.ROOT) + " " + path;
                documentedOperations.put(id, operation);
            }
        }

        assertThat(configuredRoutes.keySet()).containsExactlyInAnyOrderElementsOf(runtimeRoutes);
        assertThat(documentedOperations.keySet()).containsExactlyInAnyOrderElementsOf(runtimeRoutes);
        Map.of(
                "POST /api/v1/consents", "media:consent:create",
                "GET /api/v1/consents", "media:consent:read",
                "GET /api/v1/consents/{consentId}", "media:consent:read",
                "DELETE /api/v1/consents/{consentId}", "media:consent:revoke")
                .forEach((id, permission) -> {
                    String[] route = id.split(" ", 2);
                    assertThat(MediaRouteManifest.requiredPermission(route[0], concretePath(route[1])))
                            .as("runtime permission for %s", id).isEqualTo(permission);
                    assertThat(documentedOperations.get(id).path("x-ghatana-security")
                            .path("requiredPermissions").toString())
                            .as("OpenAPI permissions for %s must match MediaRouteManifest", id)
                            .isEqualTo("[\"" + permission + "\"]");
                });
        for (RouteEntry route : MediaRouteManifest.all()) {
            String id = routeId(route);
            JsonNode configured = configuredRoutes.get(id);
            JsonNode operation = documentedOperations.get(id);
            assertThat(configured).as("configured route %s", id).isNotNull();
            assertThat(operation).as("OpenAPI operation %s", id).isNotNull();
            assertThat(configured.path("method").asText()).isEqualTo(route.method());
            assertThat(configured.path("path").asText()).isEqualTo(route.path());
            assertThat(operation.path("operationId").asText()).isEqualTo(configured.path("operationId").asText());
            assertThat(operationIds.add(operation.path("operationId").asText()))
                    .as("operationId for %s must be unique", id)
                    .isTrue();
            assertThat(operation.path("x-ghatana-routeId").asText()).isEqualTo(id);
            assertThat(configured.path("visibility").asText())
                    .isEqualTo(route.publicAccess() ? "public" : "authenticated");
            String expectedPermission = MediaRouteManifest.requiredPermission(
                    route.method(), concretePath(route.path()));
            JsonNode documentedPermissions = operation.path("x-ghatana-security").path("requiredPermissions");
            assertThat(documentedPermissions.isArray())
                    .as("OpenAPI requiredPermissions for %s must be an array", id)
                    .isTrue();
            assertThat(documentedPermissions.toString())
                    .as("OpenAPI permissions for %s must match MediaRouteManifest; null means no static permission", id)
                    .isEqualTo(expectedPermission == null ? "[]" : "[\"" + expectedPermission + "\"]");

            if (route.publicAccess()) {
                assertThat(operation.path("security").isArray()).isTrue();
                assertThat(operation.path("security").size()).isZero();
                assertThat(operation.path("x-ghatana-security").path("requiresAuth").asBoolean()).isFalse();
            } else {
                assertThat(operation.has("security") && operation.path("security").size() == 0)
                        .as("protected route %s must not override inherited OpenAPI authentication", id)
                        .isFalse();
                if (MediaRouteManifest.isSharedAuthorityRoute(route.method(), concretePath(route.path()))) {
                    assertThat(MediaRouteManifest.requiredPermission(route.method(), concretePath(route.path())))
                            .as("Shared-authority route %s must not invent a Media permission", id)
                            .isNull();
                    assertThat(operation.path("x-ghatana-security").path("requiredPermissions").isArray())
                            .as("Shared-authority route %s declares its external authority gates", id)
                            .isTrue();
                    assertThat(operation.path("x-ghatana-security").path("requiredPermissions").size())
                            .as("Shared-authority route %s has no static Media permission", id)
                            .isZero();
                } else {
                    assertThat(MediaRouteManifest.requiredPermission(route.method(), concretePath(route.path())))
                            .as("protected route %s must have a runtime permission", id)
                            .isNotBlank();
                }
                assertThat(operation.path("x-ghatana-security").path("requiresAuth").asBoolean())
                        .as("protected route %s must declare authentication", id)
                        .isTrue();
            }
            assertThat(operation.path("responses").isObject())
                    .as("route %s must document typed outcomes", id)
                    .isTrue();
            JsonNode longRunning = operation.path("x-ghatana-long-running-operation");
            if (longRunning.isObject()) {
                String statusHeader = longRunning.path("statusHeader").asText();
                assertThat(statusHeader).isNotBlank();
                JsonNode acceptedResponse = operation.path("responses").path("202");
                assertThat(acceptedResponse.path("headers").has(statusHeader))
                        .as("long-running route %s must declare its status header", id)
                        .isTrue();
                assertThat(acceptedResponse.path("headers").has("Retry-After"))
                        .as("long-running route %s must declare a bounded polling hint", id)
                        .isTrue();
            }
            if (!route.publicAccess()) {
                assertThat(operation.path("responses").has("401"))
                        .as("protected route %s must document missing authentication", id)
                        .isTrue();
                assertThat(operation.path("responses").has("403"))
                        .as("protected route %s must document denied authentication/permission/membership", id)
                        .isTrue();
                assertThat(operation.path("responses").has("503"))
                        .as("protected route %s must document runtime/provider unavailability", id)
                        .isTrue();
            }
        }
        JsonNode jobRead = openApi.path("paths").path("/api/v1/jobs/{jobId}").path("get");
        assertThat(jobRead.path("responses").has("400"))
                .as("job reads must document malformed or unsupported query requests")
                .isTrue();
        JsonNode jobList = openApi.path("paths").path("/api/v1/jobs").path("get");
        assertThat(jobList.path("responses").has("400"))
                .as("job lists must document invalid limit requests")
                .isTrue();
        assertThat(MediaRouteManifest.requiredPermission("GET", "/api/v1/jobs"))
                .as("job list runtime scope")
                .isEqualTo("media:job:read");
        assertThat(jobList.path("x-ghatana-security").path("requiredPermissions").toString())
                .as("job list OpenAPI scope must match the executable Media route")
                .isEqualTo("[\"media:job:read\"]");
        assertThat(jobList.path("responses").has("403"))
                .as("job list must document denial when the caller lacks its read permission")
                .isTrue();
        JsonNode consentList = openApi.path("paths").path("/api/v1/consents").path("get");
        assertThat(consentList.path("responses").has("400"))
                .as("consent lists must document invalid limit requests")
                .isTrue();
        JsonNode lifecycleCheckpoint = openApi.path("paths")
                .path("/api/v1/lifecycle-events/checkpoint").path("get");
        assertThat(lifecycleCheckpoint.path("responses").has("400"))
                .as("lifecycle checkpoint reads must document unsupported query requests")
                .isTrue();
        boolean hasRequestId = false;
        for (JsonNode parameter : jobRead.path("parameters")) {
            if ("requestId".equals(parameter.path("name").asText())
                    && "query".equals(parameter.path("in").asText())) {
                hasRequestId = true;
                break;
            }
        }
        assertThat(hasRequestId).as("job reconciliation requestId query must be documented").isTrue();

        JsonNode jobSubmit = openApi.path("paths").path("/api/v1/jobs").path("post");
        assertThat(jobSubmit.path("responses").has("400"))
                .as("job submission must document invalid requests")
                .isTrue();
        assertThat(jobSubmit.path("responses").has("422"))
                .as("job submission must document unadmitted capability requests")
                .isTrue();
        boolean hasJobSubmitQuery = false;
        for (JsonNode parameter : jobSubmit.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasJobSubmitQuery = true;
                break;
            }
        }
        assertThat(hasJobSubmitQuery).as("job submission declares no query parameters").isFalse();

        JsonNode artifactRead = openApi.path("paths").path("/api/v1/artifacts/{artifactId}").path("get");
        assertThat(artifactRead.path("responses").has("400"))
                .as("artifact reads must document invalid path/query requests")
                .isTrue();
        String artifactDigestDescription = openApi.path("components").path("schemas")
                .path("MediaArtifact").path("properties").path("sha256").path("description").asText();
        assertThat(artifactDigestDescription)
                .contains("integrity verification")
                .doesNotContain("derive the immutable artifact version");
        boolean hasArtifactQuery = false;
        for (JsonNode parameter : artifactRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasArtifactQuery = true;
                break;
            }
        }
        assertThat(hasArtifactQuery).as("artifact reads declare no query parameters").isFalse();

        JsonNode uploadRead = openApi.path("paths").path("/api/v1/artifacts/uploads/{uploadId}").path("get");
        assertThat(uploadRead.path("responses").has("400"))
                .as("upload reads must document invalid path/query requests")
                .isTrue();
        boolean hasUploadQuery = false;
        for (JsonNode parameter : uploadRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasUploadQuery = true;
                break;
            }
        }
        assertThat(hasUploadQuery).as("upload reads declare no query parameters").isFalse();

        JsonNode uploadBegin = openApi.path("paths").path("/api/v1/artifacts/uploads").path("post");
        assertThat(uploadBegin.path("responses").has("400"))
                .as("upload creation must document invalid requests")
                .isTrue();
        boolean hasUploadBeginQuery = false;
        for (JsonNode parameter : uploadBegin.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasUploadBeginQuery = true;
                break;
            }
        }
        assertThat(hasUploadBeginQuery).as("upload creation declares no query parameters").isFalse();

        JsonNode uploadChunk = openApi.path("paths")
                .path("/api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}").path("put");
        assertThat(uploadChunk.path("responses").has("404"))
                .as("upload chunk writes must document missing uploads")
                .isTrue();
        boolean hasUploadChunkQuery = false;
        for (JsonNode parameter : uploadChunk.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasUploadChunkQuery = true;
                break;
            }
        }
        assertThat(hasUploadChunkQuery).as("upload chunk writes declare no query parameters").isFalse();

        JsonNode uploadComplete = openApi.path("paths")
                .path("/api/v1/artifacts/uploads/{uploadId}/complete").path("post");
        assertThat(uploadComplete.path("responses").has("404"))
                .as("upload completion must document missing uploads")
                .isTrue();
        assertThat(uploadComplete.path("responses").has("400"))
                .as("upload completion must document invalid path/query requests")
                .isTrue();
        boolean hasUploadCompleteQuery = false;
        for (JsonNode parameter : uploadComplete.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasUploadCompleteQuery = true;
                break;
            }
        }
        assertThat(hasUploadCompleteQuery).as("upload completion declares no query parameters").isFalse();

        JsonNode consentRead = openApi.path("paths").path("/api/v1/consents/{consentId}").path("get");
        assertThat(consentRead.path("responses").has("400"))
                .as("consent reads must document invalid path/query requests")
                .isTrue();
        boolean hasConsentQuery = false;
        for (JsonNode parameter : consentRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasConsentQuery = true;
                break;
            }
        }
        assertThat(hasConsentQuery).as("consent reads declare no query parameters").isFalse();

        JsonNode consentRevoke = openApi.path("paths").path("/api/v1/consents/{consentId}").path("delete");
        assertThat(consentRevoke.path("responses").has("400"))
                .as("consent revoke must document invalid path/query requests")
                .isTrue();
        assertThat(consentRevoke.path("responses").has("422"))
                .as("consent revoke must document missing request identity before effect")
                .isTrue();
        assertThat(consentRevoke.path("responses").path("422").path("description").asText())
                .contains("CONSENT_REQUEST_ID_REQUIRED");
        assertThat(consentRevoke.path("responses").has("200"))
                .as("consent revoke returns its exact durable owner result")
                .isTrue();
        assertThat(consentRevoke.path("requestBody").path("required").asBoolean()).isFalse();
        boolean hasIfMatchHeader = false;
        boolean hasIdempotencyKeyHeader = false;
        for (JsonNode parameter : consentRevoke.path("parameters")) {
            String parameterName = parameter.path("name").asText();
            if (parameterName.isBlank() && parameter.hasNonNull("$ref")) {
                String reference = parameter.path("$ref").asText();
                if (reference.startsWith("#/")) parameterName = openApi.at(reference.substring(1)).path("name").asText();
            }
            hasIfMatchHeader |= "If-Match".equals(parameterName);
            hasIdempotencyKeyHeader |= "Idempotency-Key".equals(parameterName);
        }
        assertThat(hasIfMatchHeader && hasIdempotencyKeyHeader)
                .as("consent revoke declares both exact-version and replay-identity headers")
                .isTrue();
        boolean hasConsentRevokeQuery = false;
        for (JsonNode parameter : consentRevoke.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasConsentRevokeQuery = true;
                break;
            }
        }
        assertThat(hasConsentRevokeQuery).as("consent revoke declares no query parameters").isFalse();

        JsonNode captionVersionRead = openApi.path("paths")
                .path("/api/v1/caption-versions/{captionVersionId}").path("get");
        assertThat(captionVersionRead.path("responses").has("400"))
                .as("caption-version reads must document invalid path/query requests")
                .isTrue();
        boolean hasCaptionVersionQuery = false;
        for (JsonNode parameter : captionVersionRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasCaptionVersionQuery = true;
                break;
            }
        }
        assertThat(hasCaptionVersionQuery).as("caption-version reads declare no query parameters").isFalse();

        JsonNode captionVersionRegistration = openApi.path("paths")
                .path("/api/v1/caption-versions").path("post");
        assertThat(captionVersionRegistration.path("responses").has("400"))
                .as("caption-version registration must document invalid requests")
                .isTrue();
        boolean hasCaptionVersionRegistrationQuery = false;
        for (JsonNode parameter : captionVersionRegistration.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasCaptionVersionRegistrationQuery = true;
                break;
            }
        }
        assertThat(hasCaptionVersionRegistrationQuery)
                .as("caption-version registration declares no query parameters")
                .isFalse();

        JsonNode streamRead = openApi.path("paths").path("/api/v1/streams/{sessionId}").path("get");
        assertThat(streamRead.path("responses").has("400"))
                .as("stream reads must document invalid path/query requests")
                .isTrue();
        boolean hasStreamQuery = false;
        for (JsonNode parameter : streamRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasStreamQuery = true;
                break;
            }
        }
        assertThat(hasStreamQuery).as("stream reads declare no query parameters").isFalse();

        JsonNode streamConnect = openApi.path("paths").path("/api/v1/streams/{sessionId}/connect").path("post");
        assertThat(streamConnect.path("responses").has("400"))
                .as("stream connects must document invalid query requests")
                .isTrue();
        assertThat(streamConnect.path("responses").has("404"))
                .as("stream connects must document missing or inaccessible sessions")
                .isTrue();
        boolean hasStreamConnectQuery = false;
        for (JsonNode parameter : streamConnect.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasStreamConnectQuery = true;
                break;
            }
        }
        assertThat(hasStreamConnectQuery).as("stream connects declare no query parameters").isFalse();

        JsonNode streamFrame = openApi.path("paths")
                .path("/api/v1/streams/{sessionId}/frames/{sequence}").path("post");
        assertThat(streamFrame.path("responses").has("400"))
                .as("stream frames must document invalid query requests")
                .isTrue();
        assertThat(streamFrame.path("responses").has("404"))
                .as("stream frames must document missing or inaccessible sessions")
                .isTrue();
        boolean hasStreamFrameQuery = false;
        for (JsonNode parameter : streamFrame.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasStreamFrameQuery = true;
                break;
            }
        }
        assertThat(hasStreamFrameQuery).as("stream frames declare no query parameters").isFalse();

        JsonNode streamClose = openApi.path("paths").path("/api/v1/streams/{sessionId}/close").path("post");
        assertThat(streamClose.path("responses").has("400"))
                .as("stream closes must document invalid query requests")
                .isTrue();
        assertThat(streamClose.path("responses").has("404"))
                .as("stream closes must document missing or inaccessible sessions")
                .isTrue();
        boolean hasStreamCloseQuery = false;
        for (JsonNode parameter : streamClose.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasStreamCloseQuery = true;
                break;
            }
        }
        assertThat(hasStreamCloseQuery).as("stream closes declare no query parameters").isFalse();

        JsonNode providersRead = openApi.path("paths").path("/api/v1/providers").path("get");
        assertThat(providersRead.path("responses").has("400"))
                .as("provider catalog reads must document invalid requests")
                .isTrue();
        boolean hasProvidersQuery = false;
        for (JsonNode parameter : providersRead.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasProvidersQuery = true;
                break;
            }
        }
        assertThat(hasProvidersQuery).as("provider catalog reads declare no query parameters").isFalse();

        JsonNode jobListSchema = openApi.path("paths").path("/api/v1/jobs").path("get")
                .path("responses").path("200").path("content").path("application/json").path("schema");
        assertThat(jobListSchema.path("required").toString())
                .as("job list must require its stored rows and snapshot metadata")
                .contains("jobs", "observedAt", "readVersion");
        assertThat(jobListSchema.path("properties").has("readVersion")).isTrue();
        assertThat(jobListSchema.path("properties").has("observedAt")).isTrue();
    }

    @Test
    void canonicalJobSubmitAndInspectDocumentTheirRuntimeScopesAndTypedOutcomes() throws Exception {
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        JsonNode submit = openApi.path("paths").path("/api/v2/jobs").path("post");
        JsonNode inspect = openApi.path("paths").path("/api/v2/jobs/{jobId}").path("get");

        assertThat(MediaRouteManifest.requiredPermission("POST", "/api/v2/jobs"))
                .isEqualTo("media:job:create");
        assertThat(submit.path("x-ghatana-security").path("requiredPermissions").toString())
                .as("canonical submit must document the runtime job-create permission")
                .isEqualTo("[\"media:job:create\"]");
        assertThat(submit.path("requestBody").path("content").path("application/json")
                .path("schema").path("$ref").asText())
                .endsWith("#/components/schemas/MediaCanonicalJobSubmitRequest");
        assertThat(submit.path("responses").path("202").path("content").path("application/json")
                .path("schema").path("$ref").asText())
                .endsWith("#/components/schemas/MediaCanonicalJobSubmitResponse");
        for (String status : Set.of("400", "401", "403", "409", "422", "503")) {
            assertThat(submit.path("responses").has(status))
                    .as("canonical submit documents %s refusal/outcome", status)
                    .isTrue();
        }

        assertThat(MediaRouteManifest.requiredPermission("GET", "/api/v2/jobs/job-example"))
                .isEqualTo("media:job:read");
        assertThat(inspect.path("x-ghatana-security").path("requiredPermissions").toString())
                .as("canonical inspect must document the runtime job-read permission")
                .isEqualTo("[\"media:job:read\"]");
        assertThat(inspect.path("responses").has("403"))
                .as("canonical inspect must document denied permission")
                .isTrue();

        assertThat(inspect.path("parameters").size()).isEqualTo(1);
        assertThat(inspect.path("responses").path("200").path("content").path("application/json")
                .path("schema").path("$ref").asText())
                .endsWith("#/components/schemas/MediaCanonicalInspectJobResponse");
        assertThat(inspect.path("responses").path("404").path("content").path("application/json")
                .path("schema").path("$ref").asText())
                .endsWith("#/components/schemas/MediaCanonicalInspectJobNotFound");
        for (String status : Set.of("400", "401", "403", "404", "503")) {
            assertThat(inspect.path("responses").has(status))
                    .as("canonical inspect documents %s refusal/outcome", status)
                    .isTrue();
        }
    }

    @Test
    void consentGrantDeclaresReplayIdentityAndNoQueryParameters() throws Exception {
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        JsonNode consentGrant = openApi.path("paths").path("/api/v1/consents").path("post");
        assertThat(consentGrant.path("responses").has("422"))
                .as("the v1 consent grant must document a missing request identity")
                .isTrue();
        assertThat(consentGrant.path("responses").path("422").path("description").asText())
                .contains("CONSENT_REQUEST_ID_REQUIRED");
        assertThat(consentGrant.path("responses").has("201"))
                .as("consent grant returns a durable authority-bound result")
                .isTrue();
        assertThat(consentGrant.path("x-ghatana-idempotency").path("required").asBoolean()).isTrue();
        boolean hasQuery = false;
        for (JsonNode parameter : consentGrant.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasQuery = true;
                break;
            }
        }
        assertThat(hasQuery).as("consent grants declare no query parameters").isFalse();
    }

    @Test
    void streamOpenDeclaresNoQueryParameters() throws Exception {
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        JsonNode streamOpen = openApi.path("paths").path("/api/v1/streams").path("post");
        boolean hasQuery = false;
        for (JsonNode parameter : streamOpen.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasQuery = true;
                break;
            }
        }
        assertThat(hasQuery).as("stream creation declares no query parameters").isFalse();
    }

    @Test
    void jobCancellationDeclaresNoQueryParameters() throws Exception {
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        JsonNode jobCancellation = openApi.path("paths").path("/api/v1/jobs/{jobId}/cancel").path("post");
        assertThat(jobCancellation.path("responses").has("400"))
                .as("job cancellation must document invalid path/query requests")
                .isTrue();
        boolean hasQuery = false;
        for (JsonNode parameter : jobCancellation.path("parameters")) {
            if ("query".equals(parameter.path("in").asText())) {
                hasQuery = true;
                break;
            }
        }
        assertThat(hasQuery).as("job cancellation declares no query parameters").isFalse();
    }

    @Test
    void streamOpenDoesNotClaimReplaySafeIdempotency() throws Exception {
        JsonNode openApi = YAML.readTree(Files.readString(repositoryFile("contracts/openapi/media.yaml")));
        assertUnsupportedIdempotency(openApi, "/api/v1/streams", "post");
    }

    private static void assertUnsupportedIdempotency(JsonNode openApi, String path, String method) {
        JsonNode declaration = openApi.path("paths").path(path).path(method).path("x-ghatana-idempotency");
        assertThat(declaration.path("required").asBoolean())
                .as("%s %s must not claim replay-safe idempotency", method.toUpperCase(), path)
                .isFalse();
        assertThat(declaration.path("reason").asText())
                .as("%s %s must explain its replay boundary", method.toUpperCase(), path)
                .isNotBlank();
        assertThat(declaration.has("scopeTemplate")).isFalse();
        assertThat(declaration.has("payloadHashRequired")).isFalse();
    }

    private static String routeId(RouteEntry route) {
        return route.method() + " " + route.path();
    }

    private static Path repositoryFile(String relativePath) {
        Path fromRepositoryRoot = Path.of(relativePath);
        if (Files.exists(fromRepositoryRoot)) return fromRepositoryRoot;
        Path fromLauncherProject = Path.of("..", relativePath);
        if (Files.exists(fromLauncherProject)) return fromLauncherProject;
        throw new AssertionError("Repository contract file does not exist: " + relativePath);
    }

    private static String concretePath(String template) {
        return template
                .replace("{consentId}", "consent-a")
                .replace("{uploadId}", "upload-a")
                .replace("{chunkIndex}", "0")
                .replace("{artifactId}", "artifact-a")
                .replace("{jobId}", "job-a")
                .replace("{sessionId}", "session-a")
                .replace("{sequence}", "0")
                .replace("{captionVersionId}", "caption-a");
    }
}
