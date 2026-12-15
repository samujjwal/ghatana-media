package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevCreativeOutputRoutes.Responder;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Canonical OIDC-only product route for revoking an exact auto-registered public-license grant. */
final class MediaProductVerifiedLicenseRoutes {
    static final String REVOKE_PERMISSION = "media:source-rights:license-revoke";
    static final String PRODUCT_REGISTRAR_CLIENT_ID = "media-license-registrar";
    private static final Pattern REVOKE = Pattern.compile(
            "^/api/v1/rights/verified-license-registrations/([A-Za-z0-9][A-Za-z0-9._:-]{0,127})/revoke$");
    private static final Set<String> REVOKE_FIELDS = Set.of(
            "catalogEntryId", "artifactId", "artifactVersionId", "reason");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    private final MediaRuntime runtime;

    MediaProductVerifiedLicenseRoutes(MediaRuntime runtime) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
    }

    static boolean handles(String path) { return REVOKE.matcher(path).matches(); }

    void handle(HttpExchange exchange, String path, String method, int maxBody, Responder responder)
            throws IOException {
        if (!"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "POST");
            responder.error(exchange, 405, "METHOD_NOT_ALLOWED", "Only POST is supported", Map.of());
            return;
        }
        VerifiedIdentity identity = MediaSecurityFilter.verifiedIdentity(exchange);
        MediaSecurityFilter.VerifiedOidcBearer bearer = MediaSecurityFilter.verifiedOidcBearer(exchange);
        if (identity == null || bearer == null || !identity.idpVerified()
                || !PRODUCT_REGISTRAR_CLIENT_ID.equals(bearer.authorizedParty())) {
            responder.error(exchange, 403, "PRODUCT_LICENSE_REVOKER_REQUIRED",
                    "The configured OIDC product license registrar is required", Map.of());
            return;
        }

        try {
            MediaHttpHandler.requireJsonRequest(exchange);
            Map<String, Object> body = JSON.readValue(
                    MediaHttpHandler.boundedBody(exchange, maxBody, false), new TypeReference<>() { });
            if (body == null || !REVOKE_FIELDS.equals(body.keySet())) {
                throw new IllegalArgumentException("license revocation fields do not match their declared shape");
            }
            String catalogEntryId = exactText(body.get("catalogEntryId"), "catalogEntryId", 128);
            String artifactId = exactText(body.get("artifactId"), "artifactId", 128);
            String artifactVersionId = exactText(body.get("artifactVersionId"), "artifactVersionId", 128);
            String reason = exactText(body.get("reason"), "reason", 2000);
            Matcher pathMatcher = REVOKE.matcher(path);
            if (!pathMatcher.matches()) throw new IllegalArgumentException("invalid attestation route identifier");
            String attestationId = pathMatcher.group(1);
            var result = runtime.revokeProductVerifiedLicense(identity, attestationId,
                    catalogEntryId, artifactId, artifactVersionId, reason);
            AttestationRecord record = result.record();
            var attestation = record.attestation();
            var revocation = record.revocation();
            responder.json(exchange, 200, Map.of(
                    "attestationId", attestation.attestationId(),
                    "artifactId", attestation.artifactId(),
                    "artifactVersionId", attestation.artifactVersion(),
                    "contentSha256", attestation.contentSha256(),
                    "origin", attestation.origin().name(),
                    "status", "REVOKED",
                    "revokedByPrincipalId", revocation.revokedByPrincipalId(),
                    "revokedAt", revocation.revokedAt().toString(),
                    "reason", revocation.reason(),
                    "replayed", result.replayed()));
        } catch (MediaVerifiedLicenseIngestion.RevocationException failure) {
            switch (failure.code()) {
                case UNAUTHORIZED_REGISTRAR -> responder.error(exchange, 403,
                        "PRODUCT_LICENSE_REVOKER_REQUIRED", "The configured OIDC product license registrar is required", Map.of());
                case LICENSE_RECORD_NOT_FOUND -> responder.error(exchange, 404,
                        "LICENSE_REGISTRATION_NOT_FOUND", "No exact product license registration was found", Map.of());
                case LICENSE_SCOPE_MISMATCH -> responder.error(exchange, 409,
                        "LICENSE_REVOCATION_SCOPE_MISMATCH", "The attestation does not match the exact catalog artifact version", Map.of());
                case REVOCATION_CONFLICT -> responder.error(exchange, 409,
                        "LICENSE_REVOCATION_CONFLICT", "The exact license registration was revoked by another decision", Map.of());
                case REVOCATION_INVALID -> responder.error(exchange, 400,
                        "INVALID_LICENSE_REVOCATION", "The license revocation request is malformed", Map.of());
                case RIGHTS_AUTHORITY_UNAVAILABLE -> responder.error(exchange, 503,
                        "LICENSE_RIGHTS_AUTHORITY_UNAVAILABLE", "The durable license rights state could not be confirmed", Map.of());
            }
        } catch (tools.jackson.core.JacksonException malformed) {
            responder.error(exchange, 400, "INVALID_LICENSE_REVOCATION",
                    "The license revocation request is malformed", Map.of());
        } catch (IllegalArgumentException invalid) {
            responder.error(exchange, 400, "INVALID_LICENSE_REVOCATION",
                    "The license revocation request is malformed", Map.of());
        }
    }

    private static String exactText(Object value, String field, int maxLength) {
        if (!(value instanceof String text) || text.isBlank() || !text.equals(text.strip())
                || text.length() > maxLength || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be an exact bounded string");
        }
        return text;
    }
}
