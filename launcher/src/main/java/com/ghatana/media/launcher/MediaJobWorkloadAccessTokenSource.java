package com.ghatana.media.launcher;

import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Obtains a short-lived Keycloak service-account token without retaining its client secret in configuration. */
final class MediaJobWorkloadAccessTokenSource implements MediaJobWorkloadDelegation.WorkerTokenSource {
    static final String TOKEN_URL_ENV = "MEDIA_JOB_WORKLOAD_TOKEN_URL";
    static final String CLIENT_ID_ENV = "MEDIA_JOB_WORKLOAD_CLIENT_ID";
    static final String CLIENT_SECRET_FILE_ENV = "MEDIA_JOB_WORKLOAD_CLIENT_SECRET_FILE";
    static final String CLIENT_ID = "media-job-worker";
    static final String LIFECYCLE_SUBSCRIBER_TOKEN_URL_ENV =
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL";
    static final String LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV =
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID";
    static final String LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE_ENV =
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE";
    static final String LIFECYCLE_SUBSCRIBER_CLIENT_ID = "media-lifecycle-subscriber";

    private static final int MAX_SECRET_BYTES = 4_096;
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final int MAX_TOKEN_CHARS = 16_384;
    private static final Duration REFRESH_SKEW = Duration.ofSeconds(30);
    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper(JSON_FACTORY);
    private static final Set<PosixFilePermission> GROUP_OR_OTHER_SECRET_PERMISSIONS = EnumSet.of(
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);

    private final URI tokenUrl;
    private final Path clientSecretFile;
    private final String clientId;
    private final HttpClient http;
    private final Clock clock;
    private CachedToken cachedToken;

    private MediaJobWorkloadAccessTokenSource(
            URI tokenUrl, Path clientSecretFile, String clientId, HttpClient http, Clock clock) {
        this.tokenUrl = Objects.requireNonNull(tokenUrl, "tokenUrl");
        this.clientSecretFile = Objects.requireNonNull(clientSecretFile, "clientSecretFile");
        this.clientId = Objects.requireNonNull(clientId, "clientId");
        this.http = Objects.requireNonNull(http, "http");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    static Optional<MediaJobWorkloadAccessTokenSource> fromEnvironment(Map<String, String> environment) {
        return fromEnvironment(environment, TOKEN_URL_ENV, CLIENT_ID_ENV, CLIENT_SECRET_FILE_ENV, CLIENT_ID);
    }

    static Optional<MediaJobWorkloadAccessTokenSource> lifecycleSubscriberFromEnvironment(
            Map<String, String> environment) {
        return fromEnvironment(environment, LIFECYCLE_SUBSCRIBER_TOKEN_URL_ENV,
                LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV, LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE_ENV,
                LIFECYCLE_SUBSCRIBER_CLIENT_ID);
    }

    private static Optional<MediaJobWorkloadAccessTokenSource> fromEnvironment(
            Map<String, String> environment, String tokenUrlEnv, String clientIdEnv,
            String clientSecretFileEnv, String requiredClientId) {
        Objects.requireNonNull(environment, "environment");
        String rawUrl = environment.get(tokenUrlEnv);
        String rawClientId = environment.get(clientIdEnv);
        String rawSecretPath = environment.get(clientSecretFileEnv);
        if (rawUrl == null && rawClientId == null && rawSecretPath == null) return Optional.empty();
        if (rawClientId == null || !requiredClientId.equals(rawClientId)) {
            throw new IllegalArgumentException(clientIdEnv + " must be " + requiredClientId);
        }
        if (rawUrl == null || rawUrl.isBlank() || !rawUrl.equals(rawUrl.strip())) {
            throw new IllegalArgumentException(tokenUrlEnv + " must name the token endpoint");
        }
        if (rawSecretPath == null || rawSecretPath.isBlank() || !rawSecretPath.equals(rawSecretPath.strip())) {
            throw new IllegalArgumentException(clientSecretFileEnv + " must name a private secret file");
        }
        final URI tokenUrl;
        final Path secretPath;
        try {
            tokenUrl = validateTokenUrl(rawUrl);
            secretPath = Path.of(rawSecretPath).toAbsolutePath().normalize();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Media workload token configuration is invalid");
        }
        return Optional.of(new MediaJobWorkloadAccessTokenSource(tokenUrl, secretPath,
                requiredClientId, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC()));
    }

    static MediaJobWorkloadAccessTokenSource forTest(
            URI tokenUrl, Path secretFile, HttpClient http, Clock clock) {
        return new MediaJobWorkloadAccessTokenSource(
                validateTokenUrl(tokenUrl.toString()), secretFile, CLIENT_ID, http, clock);
    }

    static MediaJobWorkloadAccessTokenSource lifecycleSubscriberForTest(
            URI tokenUrl, Path secretFile, HttpClient http, Clock clock) {
        return new MediaJobWorkloadAccessTokenSource(validateTokenUrl(tokenUrl.toString()), secretFile,
                LIFECYCLE_SUBSCRIBER_CLIENT_ID, http, clock);
    }

    @Override
    public synchronized boolean ready() {
        try {
            readClientSecret();
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Returns a cached short-lived token or obtains one from the dedicated service-account client. */
    @Override
    public synchronized String currentToken() {
        Instant now = clock.instant();
        if (cachedToken != null && cachedToken.expiresAt().isAfter(now.plus(REFRESH_SKEW))) {
            return cachedToken.value();
        }
        String secret = readClientSecret();
        String form = "grant_type=client_credentials&client_id=" + encode(clientId)
                + "&client_secret=" + encode(secret);
        HttpRequest request = HttpRequest.newBuilder(tokenUrl)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) throw unavailable();
                byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES || body.read() != -1) throw unavailable();
                CachedToken issued = parseTokenResponse(bytes, now);
                cachedToken = issued;
                return issued.value();
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private String readClientSecret() {
        try {
            if (Files.isSymbolicLink(clientSecretFile) || !Files.isRegularFile(clientSecretFile)
                    || !Files.isReadable(clientSecretFile)
                    || Files.size(clientSecretFile) > MAX_SECRET_BYTES) {
                throw unavailable();
            }
            try {
                Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(clientSecretFile);
                if (permissions.stream().anyMatch(GROUP_OR_OTHER_SECRET_PERMISSIONS::contains)) throw unavailable();
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX hosts still require a private regular file; the platform ACL remains authoritative.
            }
            byte[] bytes = Files.readAllBytes(clientSecretFile);
            if (bytes.length == 0 || bytes.length > MAX_SECRET_BYTES) throw unavailable();
            String secret = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            if (secret.endsWith("\r\n")) secret = secret.substring(0, secret.length() - 2);
            else if (secret.endsWith("\n") || secret.endsWith("\r")) secret = secret.substring(0, secret.length() - 1);
            if (secret.isBlank() || secret.length() > MAX_SECRET_BYTES
                    || secret.chars().anyMatch(Character::isISOControl)) throw unavailable();
            return secret;
        } catch (IOException | RuntimeException failure) {
            throw unavailable();
        }
    }

    private static CachedToken parseTokenResponse(byte[] json, Instant now) {
        if (json == null || json.length == 0 || json.length > MAX_RESPONSE_BYTES) throw unavailable();
        try (JsonParser parser = JSON_FACTORY.createParser(json)) {
            JsonNode root = JSON_MAPPER.readTree(parser);
            if (root == null || !root.isObject() || parser.nextToken() != null) throw unavailable();
            JsonNode tokenNode = root.get("access_token");
            JsonNode typeNode = root.get("token_type");
            JsonNode lifetimeNode = root.get("expires_in");
            if (tokenNode == null || !tokenNode.isTextual() || typeNode == null || !typeNode.isTextual()
                    || !"Bearer".equalsIgnoreCase(typeNode.textValue()) || lifetimeNode == null
                    || !lifetimeNode.isIntegralNumber() || !lifetimeNode.canConvertToLong()) throw unavailable();
            String token = tokenNode.textValue();
            long lifetime = lifetimeNode.longValue();
            if (token == null || token.isBlank() || token.length() > MAX_TOKEN_CHARS
                    || token.chars().anyMatch(Character::isWhitespace)
                    || lifetime < 1 || lifetime > 86_400) throw unavailable();
            return new CachedToken(token, now.plusSeconds(lifetime));
        } catch (RuntimeException malformed) {
            throw unavailable();
        }
    }

    private static URI validateTokenUrl(String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) throw new IllegalArgumentException();
        URI uri = URI.create(value);
        boolean secure = "https".equalsIgnoreCase(uri.getScheme());
        boolean loopbackHttp = "http".equalsIgnoreCase(uri.getScheme())
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost())
                || "[::1]".equals(uri.getHost()));
        if ((!secure && !loopbackHttp) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) throw new IllegalArgumentException();
        return uri;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Media workload service-account credentials are unavailable");
    }

    @Override public String toString() {
        return "MediaJobWorkloadAccessTokenSource[configured=true, clientId=" + clientId + "]";
    }

    private record CachedToken(String value, Instant expiresAt) { }
}
