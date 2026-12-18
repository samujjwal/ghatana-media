package com.ghatana.media.integration;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared Auth Gateway process and membership fixture used by real Media integration tests. */
public final class MediaSharedAuthGatewayFixture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS = 900;
    private static final int MAX_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS = 3600;
    private static final String JWT_KEY = "media-shared-it-auth-jwt-key-material-0123456789abcdef";
    private static final String PLATFORM_JWT_KEY = "media-shared-it-platform-key-material-0123456789abcdef";
    private static final String MEMBERSHIP_HISTORY = "flyway_auth_schema_history";

    private final Process process;
    private final TlsProxy tlsProxy;

    private MediaSharedAuthGatewayFixture(Process process, TlsProxy tlsProxy) {
        this.process = process;
        this.tlsProxy = tlsProxy;
    }

    /** Bounded database capacity for an explicitly selected isolated diagnostic. */
    public record DatabaseCapacity(int workers, int poolSize) {
        public DatabaseCapacity {
            if (workers < 1 || workers > 64 || poolSize < workers || poolSize > 64) {
                throw new IllegalArgumentException("AUTH_DB_CAPACITY_OUT_OF_RANGE");
            }
        }
    }

    public static void migrate(String jdbcUrl, String username, String password) {
        Flyway.configure()
                .dataSource(jdbcUrl, username, password)
                .locations("classpath:db/migration/auth-gateway")
                .table(MEMBERSHIP_HISTORY)
                .cleanDisabled(true)
                .load()
                .migrate();
    }

    public static void insertMembershipRevision(
            String jdbcUrl, String username, String password, String tenant, String principal, String workspace,
            String membershipRef, long revision, String state, Instant issuedAt, Instant expiresAt,
            Instant revokedAt, Set<String> scopes) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO auth_workspace_membership_revision
                         (tenant_id,principal_id,workspace_id,membership_revision,membership_state,
                          issued_at,expires_at,revoked_at,membership_ref)
                     VALUES (?,?,?,?::numeric,?,?,?,?,?)
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, principal);
            insert.setString(3, workspace);
            insert.setBigDecimal(4, java.math.BigDecimal.valueOf(revision));
            insert.setString(5, state);
            insert.setTimestamp(6, Timestamp.from(issuedAt));
            insert.setTimestamp(7, Timestamp.from(expiresAt));
            if (revokedAt == null) insert.setNull(8, Types.TIMESTAMP_WITH_TIMEZONE);
            else insert.setTimestamp(8, Timestamp.from(revokedAt));
            insert.setString(9, membershipRef);
            if (insert.executeUpdate() != 1) throw new IllegalStateException("MEMBERSHIP_REVISION_INSERT_FAILED");
        }
        if (scopes.isEmpty()) return;
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO auth_workspace_membership_scope
                         (tenant_id,principal_id,workspace_id,membership_revision,scope_id)
                     VALUES (?,?,?,?::numeric,?)
                     """)) {
            for (String scope : scopes) {
                insert.setString(1, tenant);
                insert.setString(2, principal);
                insert.setString(3, workspace);
                insert.setBigDecimal(4, java.math.BigDecimal.valueOf(revision));
                insert.setString(5, scope);
                insert.addBatch();
            }
            if (insert.executeBatch().length != scopes.size()) {
                throw new IllegalStateException("MEMBERSHIP_SCOPES_INSERT_FAILED");
            }
        }
    }

    public static MediaSharedAuthGatewayFixture start(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose) throws Exception {
        return start(workDirectory, jdbcUrl, username, password, port, issuer, jwksUrl, audience, purpose,
                null, DEFAULT_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS);
    }

    /** Starts an isolated diagnostic with an explicit bounded database capacity. */
    public static MediaSharedAuthGatewayFixture startWithDatabaseCapacity(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose, DatabaseCapacity capacity) throws Exception {
        return start(workDirectory, jdbcUrl, username, password, port, issuer, jwksUrl, audience, purpose,
                null, DEFAULT_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS, 1_000,
                java.util.Objects.requireNonNull(capacity, "capacity"));
    }

    /** Starts the real gateway with optional pinned worker OIDC trust for delegation-route journeys. */
    public static MediaSharedAuthGatewayFixture start(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose, String workloadSubject) throws Exception {
        return start(workDirectory, jdbcUrl, username, password, port, issuer, jwksUrl, audience, purpose,
                workloadSubject, DEFAULT_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS);
    }

    /** Starts the real gateway with a scoped maximum lifetime for isolated OIDC token-lifetime journeys. */
    public static MediaSharedAuthGatewayFixture start(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose, String workloadSubject,
            int workspaceOidcMaxLifetimeSeconds) throws Exception {
        return start(workDirectory, jdbcUrl, username, password, port, issuer, jwksUrl, audience, purpose,
                workloadSubject, workspaceOidcMaxLifetimeSeconds, 1_000);
    }

    /** Selects a bounded isolated-host rate limit for high-volume or rate-limit journeys. */
    public static MediaSharedAuthGatewayFixture start(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose, String workloadSubject,
            int workspaceOidcMaxLifetimeSeconds, int requestsPerMinute) throws Exception {
        return start(workDirectory, jdbcUrl, username, password, port, issuer, jwksUrl, audience, purpose,
                workloadSubject, workspaceOidcMaxLifetimeSeconds, requestsPerMinute, null);
    }

    private static MediaSharedAuthGatewayFixture start(
            Path workDirectory, String jdbcUrl, String username, String password, int port,
            String issuer, String jwksUrl, String audience, String purpose, String workloadSubject,
            int workspaceOidcMaxLifetimeSeconds, int requestsPerMinute, DatabaseCapacity capacity) throws Exception {
        if (workspaceOidcMaxLifetimeSeconds < 1
                || workspaceOidcMaxLifetimeSeconds > MAX_WORKSPACE_OIDC_MAX_LIFETIME_SECONDS) {
            throw new IllegalArgumentException("WORKSPACE_OIDC_MAX_LIFETIME_SECONDS_OUT_OF_RANGE");
        }
        if (requestsPerMinute < 1 || requestsPerMinute > 100_000) {
            throw new IllegalArgumentException("RATE_LIMIT_REQUESTS_PER_MINUTE_OUT_OF_RANGE");
        }
        Files.createDirectories(workDirectory);
        TlsProxy proxy = null;
        Process process = null;
        try {
            Map<String, String> environment = new HashMap<>();
            environment.put("DEPLOYMENT_ENV", "test");
            environment.put("USE_JDBC_CREDENTIALS", "true");
            environment.put("AUTH_DB_URL", jdbcUrl);
            environment.put("AUTH_DB_USER", username);
            environment.put("AUTH_DB_PASSWORD", password);
            if (capacity != null) {
                environment.put("AUTH_DB_WORKERS", Integer.toString(capacity.workers()));
                environment.put("AUTH_DB_POOL_MAX_SIZE", Integer.toString(capacity.poolSize()));
                environment.put("AUTH_DB_POOL_MIN_IDLE", Integer.toString(Math.min(2, capacity.poolSize())));
            }
            environment.put("JWT_KEY_RING", "key-1=" + JWT_KEY);
            environment.put("JWT_ACTIVE_KEY_ID", "key-1");
            environment.put("PLATFORM_JWT_KEY_RING", "key-1=" + PLATFORM_JWT_KEY);
            environment.put("PLATFORM_JWT_ACTIVE_KEY_ID", "key-1");
            environment.put("JWT_AUDIENCE", "shared-services");
            environment.put("JWT_PURPOSE", "service-auth");
            // These isolated integration journeys exercise many fresh, scope-specific membership checks. Keep the
            // gateway's real limiter enabled while setting a test-host budget high enough not to throttle the journey
            // itself; dedicated Auth Gateway tests cover the production default and 429 behavior.
            environment.put("RATE_LIMIT_REQUESTS_PER_MINUTE", Integer.toString(requestsPerMinute));
            environment.put("RATE_LIMIT_BURST_SIZE", Integer.toString(requestsPerMinute));
            environment.put("AUTH_CORS_ALLOW_CREDENTIALS", "false");
            environment.put("AUTH_SHUTDOWN_DRAIN_MS", "1000");
            environment.put("TRACING_ENABLED", "false");
            environment.put("PORT", Integer.toString(port));
            environment.put("WORKSPACE_AUTH_POLICY", "OIDC_RS256");
            environment.put("WORKSPACE_OIDC_ISSUER", issuer);
            environment.put("WORKSPACE_OIDC_JWKS_URL", jwksUrl);
            environment.put("WORKSPACE_OIDC_AUDIENCE", audience);
            environment.put("WORKSPACE_OIDC_PURPOSE", purpose);
            environment.put("WORKSPACE_OIDC_MAX_LIFETIME_SECONDS",
                    Integer.toString(workspaceOidcMaxLifetimeSeconds));
            environment.put("WORKSPACE_OIDC_CLOCK_SKEW_SECONDS", "0");
            if (workloadSubject != null && !workloadSubject.isBlank()) {
                environment.put("WORKLOAD_OIDC_ISSUER", issuer);
                environment.put("WORKLOAD_OIDC_JWKS_URL", jwksUrl);
                environment.put("WORKLOAD_OIDC_SUBJECT", workloadSubject);
                environment.put("WORKLOAD_OIDC_AUDIENCE", "ghatana-media-workloads");
                environment.put("WORKLOAD_OIDC_PURPOSE", "media-job-worker");
                environment.put("WORKLOAD_OIDC_CLIENT_ID", "media-job-worker");
            }

            String classpath = System.getProperty("media.child.classpath", "");
            if (classpath.isBlank()) throw new IllegalStateException("AUTH_GATEWAY_RUNTIME_CLASSPATH_REQUIRED");
            Path log = workDirectory.resolve("auth-gateway.log");
            ProcessBuilder builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, "com.ghatana.services.auth.AuthGatewayLauncher");
            builder.environment().putAll(environment);
            builder.redirectErrorStream(true);
            builder.redirectOutput(log.toFile());
            process = builder.start();
            awaitReady(process, "http://127.0.0.1:" + port + "/ready", log);
            proxy = new TlsProxy(workDirectory.resolve("tls"), port);
            proxy.start();
            return new MediaSharedAuthGatewayFixture(process, proxy);
        } catch (Exception failure) {
            if (proxy != null) proxy.close();
            if (process != null) stop(process);
            throw failure;
        }
    }

    public String baseUrl() { return tlsProxy.baseUrl(); }

    public String javaToolOptions() { return tlsProxy.javaToolOptions(); }

    /** Copies only the public test CA certificates into a combined child trust store. */
    public void addTrustedCertificates(java.security.KeyStore destination) throws Exception {
        tlsProxy.addTrustedCertificates(destination);
    }

    /** Writes private JVM TLS options for a child launcher without exposing them through JAVA_TOOL_OPTIONS. */
    public Path writeJavaOptionsArgFile(Path destination) throws IOException {
        return tlsProxy.writeJavaOptionsArgFile(destination);
    }

    /** Installs this fixture's private CA as the process default for clients created inside the returned scope. */
    public AutoCloseable installClientTrustForCurrentProcess() throws Exception {
        return tlsProxy.installClientTrustForCurrentProcess();
    }

    public int membershipResolveCount() { return tlsProxy.membershipResolveCount(); }

    /** HTTP status counts only, without bearer or workspace identifiers. */
    public String membershipStatusCounts() { return tlsProxy.membershipStatusCounts(); }

    /** Status counts only, without continuation identifiers or credentials. */
    public String continuationStatusCounts() { return tlsProxy.continuationStatusCounts(); }

    public int membershipResolutionCount(String requestedScope, String decision, String revision) {
        return tlsProxy.membershipResolutionCount(requestedScope, decision, revision);
    }

    public int workloadDelegationResolveCount() { return tlsProxy.workloadDelegationResolveCount(); }

    public int workloadDelegationDeniedResolveCount() { return tlsProxy.workloadDelegationDeniedResolveCount(); }

    public HttpResponse<String> resolveMembership(String token, String tenant, String workspace, String scope)
            throws Exception {
        return tlsProxy.resolveMembership(token, tenant, workspace, scope);
    }

    @Override public void close() throws Exception {
        tlsProxy.close();
        stop(process);
    }

    private static void awaitReady(Process process, String url, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI ready = URI.create(url);
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new AssertionError("Auth Gateway exited: " + process.exitValue() + "\n" + Files.readString(log));
            }
            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(ready).timeout(Duration.ofSeconds(3)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("Auth Gateway did not become ready at " + ready + "\n" + Files.readString(log));
    }

    private static void stop(Process process) throws InterruptedException {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("Auth Gateway process did not stop");
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    private static final class TlsProxy implements AutoCloseable {
        private final Path keyStorePath;
        private final Path trustStorePath;
        private final String password = UUID.randomUUID().toString().replace("-", "") + "Kc9!";
        private final String backend;
        private final HttpClient backendClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final HttpClient client;
        private final HttpsServer server;
        // HttpServer's default executor serializes requests, distorting concurrent gateway diagnostics.
        private final java.util.concurrent.ExecutorService proxyWorkers =
                java.util.concurrent.Executors.newFixedThreadPool(64);
        private final AtomicInteger membershipResolves = new AtomicInteger();
        private final Map<Integer, AtomicInteger> membershipStatuses = new ConcurrentHashMap<>();
        private final AtomicInteger workloadDelegationResolves = new AtomicInteger();
        private final AtomicInteger workloadDelegationDeniedResolves = new AtomicInteger();
        private final Map<MembershipResolutionKey, AtomicInteger> membershipResolutions = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> continuationStatuses = new ConcurrentHashMap<>();

        private TlsProxy(Path directory, int backendPort) throws Exception {
            Files.createDirectories(directory);
            backend = "http://127.0.0.1:" + backendPort;
            keyStorePath = directory.resolve("auth-gateway-proxy.p12");
            trustStorePath = directory.resolve("auth-gateway-proxy-trust.p12");
            Path certificate = directory.resolve("auth-gateway-proxy.cer");
            runKeytool("-genkeypair", "-noprompt", "-alias", "auth-gateway-proxy", "-keyalg", "RSA",
                    "-keysize", "2048", "-validity", "2", "-dname", "CN=127.0.0.1",
                    "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", keyStorePath.toString(),
                    "-storepass", password, "-keypass", password);
            runKeytool("-exportcert", "-rfc", "-alias", "auth-gateway-proxy", "-keystore", keyStorePath.toString(),
                    "-storepass", password, "-file", certificate.toString());
            runKeytool("-importcert", "-noprompt", "-trustcacerts", "-alias", "auth-gateway-proxy",
                    "-file", certificate.toString(), "-keystore", trustStorePath.toString(),
                    "-storetype", "PKCS12", "-storepass", password);

            KeyStore credentials = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(keyStorePath)) { credentials.load(input, password.toCharArray()); }
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(credentials, password.toCharArray());
            SSLContext serverTls = SSLContext.getInstance("TLS");
            serverTls.init(keyManagers.getKeyManagers(), null, new SecureRandom());
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
            server.setExecutor(proxyWorkers);
            server.createContext("/", this::forward);

            KeyStore trust = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(trustStorePath)) { trust.load(input, password.toCharArray()); }
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(trust);
            SSLContext clientTls = SSLContext.getInstance("TLS");
            clientTls.init(null, trustManagers.getTrustManagers(), new SecureRandom());
            client = HttpClient.newBuilder().sslContext(clientTls).connectTimeout(Duration.ofSeconds(3)).build();
        }

        private void start() { server.start(); }
        private String baseUrl() { return "https://127.0.0.1:" + server.getAddress().getPort(); }

        private void addTrustedCertificates(java.security.KeyStore destination) throws Exception {
            var source = java.security.KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(trustStorePath)) { source.load(input, password.toCharArray()); }
            for (String alias : java.util.Collections.list(source.aliases())) {
                var certificate = source.getCertificate(alias);
                if (certificate != null) destination.setCertificateEntry("auth-gateway-" + alias, certificate);
            }
        }

        private String javaToolOptions() {
            return "-Djavax.net.ssl.trustStore=" + trustStorePath
                    + " -Djavax.net.ssl.trustStoreType=PKCS12"
                    + " -Djavax.net.ssl.trustStorePassword=" + password;
        }

        private Path writeJavaOptionsArgFile(Path destination) throws IOException {
            Path normalized = destination.toAbsolutePath().normalize();
            if (normalized.getParent() == null || !Files.isDirectory(normalized.getParent())) {
                throw new IOException("JVM option file parent directory is unavailable");
            }
            Files.createFile(normalized, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
            String options = String.join(System.lineSeparator(), List.of(
                    quoteArgFileValue("-Djavax.net.ssl.trustStore=" + trustStorePath),
                    quoteArgFileValue("-Djavax.net.ssl.trustStoreType=PKCS12"),
                    quoteArgFileValue("-Djavax.net.ssl.trustStorePassword=" + password)))
                    + System.lineSeparator();
            Files.writeString(normalized, options, java.nio.charset.StandardCharsets.UTF_8);
            return normalized;
        }

        private static String quoteArgFileValue(String value) throws IOException {
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                throw new IOException("JVM option contains a line break");
            }
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }

        private AutoCloseable installClientTrustForCurrentProcess() throws Exception {
            SSLContext previous = SSLContext.getDefault();
            KeyStore trust = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(trustStorePath)) {
                trust.load(input, password.toCharArray());
            }
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(trust);
            SSLContext clientTls = SSLContext.getInstance("TLS");
            clientTls.init(null, trustManagers.getTrustManagers(), new SecureRandom());
            SSLContext.setDefault(clientTls);
            return () -> SSLContext.setDefault(previous);
        }

        private int membershipResolveCount() { return membershipResolves.get(); }

        private String membershipStatusCounts() {
            var counts = new java.util.TreeMap<Integer, Integer>();
            membershipStatuses.forEach((status, count) -> counts.put(status, count.get()));
            return counts.toString();
        }

        private String continuationStatusCounts() { return new java.util.TreeMap<>(continuationStatuses).toString(); }

        private int membershipResolutionCount(String requestedScope, String decision, String revision) {
            AtomicInteger count = membershipResolutions.get(new MembershipResolutionKey(requestedScope, decision, revision));
            return count == null ? 0 : count.get();
        }

        private int workloadDelegationResolveCount() { return workloadDelegationResolves.get(); }

        private int workloadDelegationDeniedResolveCount() { return workloadDelegationDeniedResolves.get(); }

        private HttpResponse<String> resolveMembership(String token, String tenant, String workspace, String scope)
                throws Exception {
            String body = JSON.writeValueAsString(Map.of("workspaceId", workspace, "requestedScopes", List.of(scope)));
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/auth/membership/resolve"))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenant)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, java.nio.charset.StandardCharsets.UTF_8)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private void forward(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
            try {
                URI target = URI.create(backend + exchange.getRequestURI());
                HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(10));
                exchange.getRequestHeaders().forEach((name, values) -> {
                    if (!Set.of("connection", "content-length", "host", "transfer-encoding")
                            .contains(name.toLowerCase(java.util.Locale.ROOT))) {
                        values.forEach(value -> request.header(name, value));
                    }
                });
                byte[] body = exchange.getRequestBody().readAllBytes();
                final List<String> requestedScopes = new java.util.ArrayList<>();
                if ("/api/v1/auth/membership/resolve".equals(exchange.getRequestURI().getPath())) {
                    membershipResolves.incrementAndGet();
                    try {
                        JsonNode scopes = JSON.readTree(body).path("requestedScopes");
                        if (scopes.isArray()) {
                            scopes.forEach(scope -> { if (scope.isTextual()) requestedScopes.add(scope.asString()); });
                        }
                    } catch (RuntimeException ignored) { }
                }
                String path = exchange.getRequestURI().getPath();
                boolean workloadDelegationResolve = "POST".equals(exchange.getRequestMethod())
                        && path.startsWith("/api/v1/auth/workload-delegations/")
                        && path.endsWith("/resolve");
                if (workloadDelegationResolve) {
                    workloadDelegationResolves.incrementAndGet();
                }
                request.method(exchange.getRequestMethod(), body.length == 0
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
                HttpResponse<byte[]> response = backendClient.send(
                        request.build(), HttpResponse.BodyHandlers.ofByteArray());
                if ("/api/v1/auth/membership/resolve".equals(path)) {
                    membershipStatuses.computeIfAbsent(response.statusCode(), ignored -> new AtomicInteger())
                            .incrementAndGet();
                }
                if (path.startsWith("/api/v1/auth/continuations")) {
                    String stage = "POST".equals(exchange.getRequestMethod())
                            ? (path.endsWith("/complete") ? "complete" : "create") : "read";
                    continuationStatuses.computeIfAbsent(stage + ":" + response.statusCode(),
                            ignored -> new AtomicInteger()).incrementAndGet();
                }
                if (workloadDelegationResolve && (response.statusCode() == 401 || response.statusCode() == 403
                        || "DENIED".equals(JSON.readTree(response.body()).path("decision").asString()))) {
                    workloadDelegationDeniedResolves.incrementAndGet();
                }
                if (!requestedScopes.isEmpty()) {
                    try {
                        JsonNode membership = JSON.readTree(response.body());
                        if (membership != null) {
                            String decision = membership.path("decision").asString();
                            String revision = membership.path("membershipRevision").asString();
                            requestedScopes.forEach(scope -> membershipResolutions.computeIfAbsent(
                                    new MembershipResolutionKey(scope, decision, revision),
                                    ignored -> new AtomicInteger()).incrementAndGet());
                        }
                    } catch (RuntimeException ignored) { }
                }
                response.headers().map().forEach((name, values) -> {
                    if (!Set.of("connection", "content-length", "transfer-encoding")
                            .contains(name.toLowerCase(java.util.Locale.ROOT))) {
                        exchange.getResponseHeaders().put(name, values);
                    }
                });
                byte[] responseBody = response.body();
                exchange.sendResponseHeaders(response.statusCode(), responseBody.length == 0 ? -1 : responseBody.length);
                if (responseBody.length > 0) exchange.getResponseBody().write(responseBody);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.sendResponseHeaders(502, -1);
            } catch (RuntimeException unavailable) {
                exchange.sendResponseHeaders(502, -1);
            } finally {
                exchange.close();
            }
        }

        private static void runKeytool(String... arguments) throws Exception {
            java.util.List<String> command = new java.util.ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
            command.addAll(java.util.List.of(arguments));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] output = process.getInputStream().readAllBytes();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("keytool timed out");
            }
            if (process.exitValue() != 0) {
                throw new AssertionError("keytool failed: " + new String(output, java.nio.charset.StandardCharsets.UTF_8));
            }
        }

        private record MembershipResolutionKey(String requestedScope, String decision, String revision) { }

        @Override public void close() {
            server.stop(0);
            proxyWorkers.shutdownNow();
            deleteTree(keyStorePath.getParent());
        }
    }
}
