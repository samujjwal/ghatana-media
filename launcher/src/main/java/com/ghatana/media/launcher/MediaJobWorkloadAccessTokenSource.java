package com.ghatana.media.launcher;

import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ghatana.media.runtime.MediaOperationDeadline;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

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
    static final String LICENSE_REGISTRAR_TOKEN_URL_ENV = "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL";
    static final String LICENSE_REGISTRAR_CLIENT_ID_ENV = "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID";
    static final String LICENSE_REGISTRAR_CLIENT_SECRET_FILE_ENV = "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE";
    static final String LICENSE_REGISTRAR_CLIENT_ID = "media-license-source-registrar";
    static final String PRODUCT_LICENSE_REGISTRAR_TOKEN_URL_ENV = "MEDIA_LICENSE_REGISTRAR_TOKEN_URL";
    static final String PRODUCT_LICENSE_REGISTRAR_CLIENT_ID_ENV = "MEDIA_LICENSE_REGISTRAR_CLIENT_ID";
    static final String PRODUCT_LICENSE_REGISTRAR_CLIENT_SECRET_FILE_ENV =
            "MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE";
    static final String PRODUCT_LICENSE_REGISTRAR_CLIENT_ID = "media-license-registrar";
    static final String DOCUMENT_INTELLIGENCE_TOKEN_URL_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_TOKEN_URL";
    static final String DOCUMENT_INTELLIGENCE_CLIENT_ID_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_ID";
    static final String DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE_ENV =
            "MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE";
    static final String DOCUMENT_INTELLIGENCE_CLIENT_ID = "media-document-intelligence";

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

    static Optional<MediaJobWorkloadAccessTokenSource> licenseRegistrarFromEnvironment(
            Map<String, String> environment) {
        return fromEnvironment(environment, LICENSE_REGISTRAR_TOKEN_URL_ENV,
                LICENSE_REGISTRAR_CLIENT_ID_ENV, LICENSE_REGISTRAR_CLIENT_SECRET_FILE_ENV,
                LICENSE_REGISTRAR_CLIENT_ID);
    }

    static Optional<MediaJobWorkloadAccessTokenSource> productLicenseRegistrarFromEnvironment(
            Map<String, String> environment) {
        return fromEnvironment(environment, PRODUCT_LICENSE_REGISTRAR_TOKEN_URL_ENV,
                PRODUCT_LICENSE_REGISTRAR_CLIENT_ID_ENV, PRODUCT_LICENSE_REGISTRAR_CLIENT_SECRET_FILE_ENV,
                PRODUCT_LICENSE_REGISTRAR_CLIENT_ID);
    }

    /** Dedicated least-privilege caller for the Document Intelligence catalog/parse API. */
    static Optional<MediaJobWorkloadAccessTokenSource> documentIntelligenceFromEnvironment(
            Map<String, String> environment) {
        return fromEnvironment(environment, DOCUMENT_INTELLIGENCE_TOKEN_URL_ENV,
                DOCUMENT_INTELLIGENCE_CLIENT_ID_ENV, DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE_ENV,
                DOCUMENT_INTELLIGENCE_CLIENT_ID);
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
        return currentToken(null);
    }

    synchronized String currentToken(MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        Instant now = clock.instant();
        if (cachedToken != null && cachedToken.expiresAt().isAfter(now.plus(REFRESH_SKEW))) {
            return cachedToken.value();
        }
        String secret = readClientSecret(deadline);
        if (deadline != null) deadline.requireRemainingNanos();
        String form = "grant_type=client_credentials&client_id=" + encode(clientId)
                + "&client_secret=" + encode(secret);
        HttpRequest.Builder builder = HttpRequest.newBuilder(tokenUrl)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded");
        Duration timeout = Duration.ofSeconds(5);
        boolean timeoutBoundByOperationDeadline = false;
        if (deadline != null) {
            long remainingNanos = deadline.remainingNanos();
            if (remainingNanos <= 0) throw new MediaOperationDeadline.DeadlineExceededException();
            Duration remaining = Duration.ofNanos(remainingNanos);
            if (remaining.compareTo(timeout) < 0) {
                timeout = remaining;
                timeoutBoundByOperationDeadline = true;
            }
        }
        HttpRequest request = builder.timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
        try {
            HttpResponse<byte[]> response = http.send(request,
                    ignored -> new BoundedBodySubscriber(MAX_RESPONSE_BYTES));
            if (response.statusCode() != 200) throw unavailable();
            CachedToken issued = parseTokenResponse(response.body(), now);
            if (deadline != null) deadline.requireRemainingNanos();
            cachedToken = issued;
            return issued.value();
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (timeoutBoundByOperationDeadline && failure instanceof HttpTimeoutException) {
                throw new MediaOperationDeadline.DeadlineExceededException();
            }
            if (deadline != null) deadline.requireRemainingNanos();
            throw unavailable();
        }
    }

    private String readClientSecret() { return readClientSecret(null); }

    private String readClientSecret(MediaOperationDeadline deadline) {
        try {
            if (deadline != null) deadline.requireRemainingNanos();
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
            if (deadline != null) deadline.requireRemainingNanos();
            return secret;
        } catch (IOException | RuntimeException failure) {
            if (deadline != null) deadline.requireRemainingNanos();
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

    /** Body completion is part of HttpRequest.timeout; the subscriber also enforces a strict byte ceiling. */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream collected = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private BoundedBodySubscriber(int maxBytes) { this.maxBytes = maxBytes; }

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription value) {
            if (subscription != null) {
                value.cancel();
                return;
            }
            subscription = value;
            value.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            try {
                for (ByteBuffer buffer : buffers) {
                    int length = buffer.remaining();
                    if (length > maxBytes - collected.size()) {
                        fail(new IOException("workload token response exceeds its byte ceiling"));
                        return;
                    }
                    byte[] chunk = new byte[length];
                    buffer.get(chunk);
                    collected.write(chunk, 0, chunk.length);
                }
                subscription.request(1);
            } catch (RuntimeException invalid) {
                fail(new IOException("workload token response body could not be read", invalid));
            }
        }

        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }

        @Override public void onComplete() { body.complete(collected.toByteArray()); }

        private void fail(IOException failure) {
            if (subscription != null) subscription.cancel();
            body.completeExceptionally(failure);
        }
    }
}
