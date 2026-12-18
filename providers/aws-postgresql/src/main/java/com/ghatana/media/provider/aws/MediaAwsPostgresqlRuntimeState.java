package com.ghatana.media.provider.aws;

import com.ghatana.launcher.config.RuntimeSecretReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.ghatana.media.runtime.MediaDeploymentProfiles;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaConnectionPoolMetrics;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.PGConnection;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/** Shared lifecycle for Media PostgreSQL metadata and S3 object storage. */
final class MediaAwsPostgresqlRuntimeState implements ProjectTimelinePersistenceState {
    // Resolve every required table, column and SELECT privilege without fetching tenant rows.
    private static final String SCHEMA_PROBE = """
            SELECT u.tenant_id, a.tenant_id, j.tenant_id, s.tenant_id
            FROM media_upload_sessions u, media_artifacts a, media_processing_jobs j, media_stream_sessions s
            WHERE 1=0
            """;
    private static final String SOURCE_AUTHORIZATION_PROBE = SCHEMA_PROBE + """
            UNION ALL
            SELECT r.tenant_id, d.tenant_id, c.tenant_id, NULL
            FROM media_source_records r, media_source_rights_decisions d, media_consents c
            WHERE 1=0
            """;
    private static final int MAX_PARALLEL_COMMIT_CANCEL_REQUESTS = 4;
    private static final Object LOCK = new Object();
    private static MediaAwsPostgresqlRuntimeState shared;
    private static int references;
    private static boolean testOverrideInstalled;

    private final Map<String, String> environment;
    private final ObjectMapper mapper = JsonMapper.builder().addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();
    private final HikariDataSource dataSource;
    private final PostgresqlPoolMetricsTracker poolMetrics = new PostgresqlPoolMetricsTracker();
    private final Semaphore streamCommitPermits;
    private final S3Client s3;
    private final BucketReadinessProbe bucketReadiness = new BucketReadinessProbe(this::verifyBucket);
    private final String bucket;
    private final String prefix;
    private final boolean configured;
    private final boolean productionEligible;
    private volatile MediaLifecycleIdentifierRedactor lifecycleIdentifierRedactor;
    private final boolean sharedLifecycle;
    private final UnaryOperator<Connection> connectionDecorator;
    private final ScheduledThreadPoolExecutor commitCancelTimer = new ScheduledThreadPoolExecutor(
            1, runnable -> daemonThread(runnable, "media-postgresql-commit-deadline"));
    private final ThreadPoolExecutor commitCancelWorkers = new ThreadPoolExecutor(
            MAX_PARALLEL_COMMIT_CANCEL_REQUESTS, MAX_PARALLEL_COMMIT_CANCEL_REQUESTS,
            0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(MAX_PARALLEL_COMMIT_CANCEL_REQUESTS),
            runnable -> daemonThread(runnable, "media-postgresql-cancel-io"));
    private final Semaphore commitCancelPermits = new Semaphore(MAX_PARALLEL_COMMIT_CANCEL_REQUESTS);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private MediaAwsPostgresqlRuntimeState(
            Map<String, String> environment, boolean sharedLifecycle, UnaryOperator<S3Client> s3Decorator,
            UnaryOperator<Connection> connectionDecorator) {
        this.environment = Map.copyOf(environment);
        this.sharedLifecycle = sharedLifecycle;
        this.connectionDecorator = connectionDecorator;
        commitCancelTimer.setRemoveOnCancelPolicy(true);
        String jdbcUrl = environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").trim();
        String bucketValue = environment.getOrDefault("MEDIA_S3_BUCKET", "").trim();
        if (jdbcUrl.isBlank() || bucketValue.isBlank()) {
            dataSource = null;
            streamCommitPermits = null;
            s3 = null;
            bucket = "";
            prefix = "";
            configured = false;
            productionEligible = false;
            return;
        }
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "local"));
        boolean productionLike = productionLike(profile);
        if (productionLike && !jdbcUrl.toLowerCase(java.util.Locale.ROOT).startsWith("jdbc:postgresql:")) {
            throw new IllegalStateException("Production Media state requires PostgreSQL");
        }
        String username = environment.getOrDefault("MEDIA_POSTGRES_USER", "").trim();
        String password = RuntimeSecretReference.resolveOptionalEnvironment(
                environment,
                environment.getOrDefault("MEDIA_POSTGRES_PASSWORD_REFERENCE", ""),
                "Media PostgreSQL password",
                productionLike);
        if (productionLike && username.isBlank()) {
            throw new IllegalStateException("MEDIA_POSTGRES_USER is required for production-like profiles");
        }

        HikariConfig pool = new HikariConfig();
        pool.setJdbcUrl(jdbcUrl);
        if (!username.isBlank()) pool.setUsername(username);
        if (!password.isBlank()) pool.setPassword(password);
        String driver = environment.getOrDefault("MEDIA_POSTGRES_DRIVER", "").trim();
        if (!driver.isBlank()) pool.setDriverClassName(driver);
        pool.setMaximumPoolSize(integer(environment, "MEDIA_POSTGRES_POOL_SIZE", 16, 1, 128));
        pool.setMinimumIdle(1);
        pool.setConnectionTimeout(integer(
                environment, "MEDIA_POSTGRES_CONNECTION_TIMEOUT_MS", 10_000, 100, 120_000));
        pool.setPoolName("media-runtime-postgresql");
        pool.setMetricsTrackerFactory(poolMetrics);
        // Keep the bounded cancel workers from remaining stuck on one cancel socket for the pgjdbc default 10s.
        pool.addDataSourceProperty("cancelSignalTimeout", "1");
        pool.setAutoCommit(true);
        dataSource = new HikariDataSource(pool);
        streamCommitPermits = new Semaphore(Math.max(1, pool.getMaximumPoolSize() / 2), true);

        bucket = bucketValue;
        prefix = normalizePrefix(environment.getOrDefault("MEDIA_S3_PREFIX", "media-runtime"));
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(environment.getOrDefault("MEDIA_S3_REGION", "us-east-1").trim()))
                .requestChecksumCalculation(requestChecksumCalculation(environment))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(bool(environment, "MEDIA_S3_PATH_STYLE", false))
                        .build());
        String endpoint = environment.getOrDefault("MEDIA_S3_ENDPOINT", "").trim();
        if (!endpoint.isBlank()) {
            URI endpointUri = absoluteHttpUri(endpoint, "MEDIA_S3_ENDPOINT");
            if (productionLike && !"https".equalsIgnoreCase(endpointUri.getScheme())) {
                throw new IllegalStateException("Production Media S3 endpoint override requires HTTPS");
            }
            builder.endpointOverride(endpointUri);
        }
        configureStaticCredentials(builder, environment);
        S3Client builtClient = builder.build();
        s3 = s3Decorator == null ? builtClient : s3Decorator.apply(builtClient);

        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations(MediaRuntimeMigrations.locationsFor(jdbcUrl))
                    .validateMigrationNaming(true)
                    .load()
                    .migrate();
            configured = true;
            productionEligible = jdbcUrl.toLowerCase(java.util.Locale.ROOT).startsWith("jdbc:postgresql:")
                    && !username.isBlank() && !password.isBlank()
                    && (endpoint.isBlank() || endpoint.toLowerCase(java.util.Locale.ROOT).startsWith("https://"));
            verifyReady();
        } catch (RuntimeException failure) {
            try { s3.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            dataSource.close();
            throw failure;
        }
    }

    static MediaAwsPostgresqlRuntimeState acquire() {
        synchronized (LOCK) {
            // Explicit test fixtures install an isolated environment before constructing legacy no-arg
            // stores. Those stores must share that fixture instead of comparing it with the host process env.
            if (testOverrideInstalled && shared != null && !shared.closed.get()) {
                references++;
                return shared;
            }
        }
        return acquire(System.getenv());
    }

    /** Bind only to an existing pool without acquiring a provider lifecycle reference. */
    static MediaConnectionPoolMetrics.Binding bindExistingPoolMetrics(MediaConnectionPoolMetrics.Observer observer) {
        synchronized (LOCK) {
            if (shared == null || shared.closed.get() || shared.dataSource == null) {
                return MediaConnectionPoolMetrics.Binding.NONE;
            }
            return shared.poolMetrics.bind(observer);
        }
    }

    static MediaAwsPostgresqlRuntimeState acquire(Map<String, String> environment) {
        Map<String, String> requested = Map.copyOf(environment);
        synchronized (LOCK) {
            if (shared == null || shared.closed.get()) {
                shared = new MediaAwsPostgresqlRuntimeState(requested, true, null, null);
            } else if (!shared.environment.equals(requested)) {
                throw new IllegalStateException(
                        "Media provider runtime state is already active with a different environment");
            }
            references++;
            return shared;
        }
    }

    private static RequestChecksumCalculation requestChecksumCalculation(
            Map<String, String> environment) {
        String configured = environment.getOrDefault(
                "MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_SUPPORTED").trim();
        try {
            return RequestChecksumCalculation.valueOf(configured.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException(
                    "MEDIA_S3_REQUEST_CHECKSUM_CALCULATION must be WHEN_SUPPORTED or WHEN_REQUIRED",
                    failure);
        }
    }

    static AutoCloseable installForTesting(Map<String, String> environment) {
        return installForTesting(environment, null);
    }

    /** Test-only S3 client decoration for deterministic provider fault injection. */
    static AutoCloseable installForTesting(
            Map<String, String> environment, UnaryOperator<S3Client> s3Decorator) {
        return installForTesting(environment, s3Decorator, null);
    }

    /** Test-only JDBC connection decoration for deterministic commit-boundary faults. */
    static AutoCloseable installForTesting(
            Map<String, String> environment,
            UnaryOperator<S3Client> s3Decorator,
            UnaryOperator<Connection> connectionDecorator) {
        synchronized (LOCK) {
            if (shared != null || references != 0) {
                throw new IllegalStateException("Media provider shared lifecycle is already active");
            }
            shared = new MediaAwsPostgresqlRuntimeState(
                    Map.copyOf(environment), true, s3Decorator, connectionDecorator);
            testOverrideInstalled = true;
            return () -> {
                synchronized (LOCK) {
                    if (references != 0) {
                        throw new IllegalStateException(
                                "Media provider test lifecycle still has " + references + " reference(s)");
                    }
                    try {
                        if (shared != null) {
                            shared.close();
                            shared = null;
                        }
                    } finally {
                        testOverrideInstalled = false;
                    }
                }
            };
        }
    }

    static MediaAwsPostgresqlRuntimeState create(Map<String, String> environment) {
        return new MediaAwsPostgresqlRuntimeState(Map.copyOf(environment), false, null, null);
    }

    @Override public void release() {
        if (!sharedLifecycle) {
            close();
            return;
        }
        synchronized (LOCK) {
            if (references > 0) references--;
            if (references == 0 && shared == this) {
                close();
                shared = null;
            }
        }
    }

    boolean configured() { return configured && !closed.get(); }
    boolean postgresqlConfigured() {
        return configured() && environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").trim()
                .toLowerCase(java.util.Locale.ROOT).startsWith("jdbc:postgresql:");
    }
    String recorderCreditTimelineSchema() {
        String artifactDatabase = environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").trim();
        String timelineDatabase = environment.getOrDefault("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", "").trim();
        String schema = environment.getOrDefault("MEDIA_PROJECT_TIMELINE_SCHEMA", "");
        if (!"dev".equals(environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT", environment.get("MEDIA_PROFILE")))
                || !"true".equals(environment.get("MEDIA_DEV_IDENTITY_ENABLED"))
                || !"true".equals(environment.get("MEDIA_PROJECT_TIMELINE_DEV_ENABLED"))
                || !artifactDatabase.startsWith("jdbc:postgresql://") || !artifactDatabase.equals(timelineDatabase)
                || !schema.matches("media_dev_[a-z0-9_]{1,48}")) {
            throw new SecurityException("Recorder credit registration requires the exact co-located DEV timeline owner");
        }
        return schema;
    }

    boolean productionEligible() { return configured() && productionEligible; }
    @Override public ObjectMapper mapper() { return mapper; }

    String resolveRequiredSecret(String reference, String description) {
        ensureConfigured();
        if (reference == null || reference.isBlank()) {
            throw new IllegalStateException(description + " reference is not configured");
        }
        return RuntimeSecretReference.resolveOptionalEnvironment(environment, reference, description, true);
    }

    /** Optional for source writers; native read APIs remain unavailable until this key is configured. */
    MediaLifecycleIdentifierRedactor lifecycleIdentifierRedactor() {
        MediaLifecycleIdentifierRedactor current = lifecycleIdentifierRedactor;
        if (current != null) return current;
        String reference = environment.getOrDefault("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "").trim();
        if (reference.isBlank()) return null;
        try {
            String secret = RuntimeSecretReference.resolveOptionalEnvironment(
                    environment, reference, "Media lifecycle redaction key", true);
            current = new HmacMediaLifecycleIdentifierRedactor(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            lifecycleIdentifierRedactor = current;
            return current;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
    S3Client s3() { ensureConfigured(); return s3; }
    String bucket() { ensureConfigured(); return bucket; }
    String key(String relative) { ensureConfigured(); return prefix + "/" + relative; }

    // Peer authorization can read the same store via a separate gRPC worker. Bound the
    // number of transactions holding a connection while waiting for that independent read.
    <T> T withStreamCommitPermit(java.util.function.Supplier<T> commit) {
        ensureConfigured();
        try {
            if (!streamCommitPermits.tryAcquire(dataSource.getConnectionTimeout(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Stream acknowledgement capacity exhausted");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stream acknowledgement interrupted", interrupted);
        }
        try {
            return commit.get();
        } finally {
            streamCommitPermits.release();
        }
    }

    @Override public Connection connection() {
        return connection(null);
    }

    Connection connection(MediaOperationDeadline deadline) {
        ensureConfigured();
        Connection connection = null;
        try {
            connection = checkoutConnection(dataSource, deadline);
            Connection decorated = connection;
            if (connectionDecorator != null) decorated = connectionDecorator.apply(connection);
            if (deadline == null) return decorated == connection ? connection : pooledHandleProxy(decorated, connection);
            deadline.requireRemainingNanos();
            int previousNetworkTimeout = decorated.getNetworkTimeout();
            int networkTimeout = Math.toIntExact(Math.min(Integer.MAX_VALUE, remainingMillis(deadline)));
            decorated.setNetworkTimeout(Runnable::run, networkTimeout);
            return deadlineConnectionProxy(decorated, connection, previousNetworkTimeout, deadline);
        } catch (Exception failure) {
            if (connection != null) {
                try { connection.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Media PostgreSQL state is unavailable", failure);
        }
    }

    /** Hikari has one pool-wide checkout timeout; refuse when it cannot fit the operation's remaining budget. */
    static Connection checkoutConnection(HikariDataSource dataSource, MediaOperationDeadline deadline)
            throws SQLException {
        if (deadline == null) return dataSource.getConnection();
        long remainingMillis = remainingMillis(deadline);
        if (remainingMillis < dataSource.getConnectionTimeout()) {
            throw new MediaOperationDeadline.DeadlineExceededException();
        }
        return dataSource.getConnection();
    }

    private static long remainingMillis(MediaOperationDeadline deadline) {
        long remaining = deadline.requireRemainingNanos();
        long millis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining);
        if (millis <= 0) throw new MediaOperationDeadline.DeadlineExceededException();
        return millis;
    }

    private static Connection pooledHandleProxy(Connection decorated, Connection pooled) {
        if (decorated == pooled) return pooled;
        return (Connection) Proxy.newProxyInstance(MediaAwsPostgresqlRuntimeState.class.getClassLoader(),
                new Class<?>[] {Connection.class, PooledConnectionHandle.class}, (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == PooledConnectionHandle.class) return pooled;
                    try {
                        return method.invoke(decorated, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private Connection deadlineConnectionProxy(Connection target, Connection pooled, int previousNetworkTimeout,
                                               MediaOperationDeadline deadline) {
        DeadlineConnectionGuard guard = new DeadlineConnectionGuard(target, pooled, previousNetworkTimeout, deadline);
        return (Connection) Proxy.newProxyInstance(MediaAwsPostgresqlRuntimeState.class.getClassLoader(),
                new Class<?>[] {Connection.class, PooledConnectionHandle.class}, (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == PooledConnectionHandle.class) return pooled;
                    if (method.getName().equals("close") && method.getParameterCount() == 0) {
                        guard.close();
                        return null;
                    }
                    guard.refreshNetworkTimeout();
                    try {
                        Object result = method.invoke(target, arguments);
                        if (result instanceof Statement statement) return guard.wrapStatement(statement);
                        if (method.getName().equals("commit") || method.getName().equals("rollback")) {
                            deadline.requireRemainingNanos();
                        }
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private final class DeadlineConnectionGuard {
        private final Connection target;
        private final Connection pooled;
        private final int previousNetworkTimeout;
        private final MediaOperationDeadline deadline;
        private String priorStatementTimeout;
        private boolean sessionTimeoutChanged;
        private boolean evict;

        DeadlineConnectionGuard(Connection target, Connection pooled, int previousNetworkTimeout,
                                MediaOperationDeadline deadline) {
            this.target = target;
            this.pooled = pooled;
            this.previousNetworkTimeout = previousNetworkTimeout;
            this.deadline = deadline;
        }

        void refreshNetworkTimeout() throws SQLException {
            int millis = Math.toIntExact(Math.min(Integer.MAX_VALUE, remainingMillis(deadline)));
            target.setNetworkTimeout(Runnable::run, millis);
        }

        Statement wrapStatement(Statement statement) {
            Class<?>[] interfaces = statement instanceof PreparedStatement
                    ? new Class<?>[] {PreparedStatement.class} : new Class<?>[] {Statement.class};
            return (Statement) Proxy.newProxyInstance(MediaAwsPostgresqlRuntimeState.class.getClassLoader(), interfaces,
                    (proxy, method, arguments) -> {
                        if (!method.getName().startsWith("execute")) {
                            try { return method.invoke(statement, arguments); }
                            catch (InvocationTargetException failure) { throw failure.getCause(); }
                        }
                        boolean autoCommit = target.getAutoCommit();
                        setStatementTimeout(autoCommit);
                        try {
                            refreshNetworkTimeout();
                            Object result = method.invoke(statement, arguments);
                            deadline.requireRemainingNanos();
                            if (result instanceof ResultSet rows) return wrapResultSet(rows);
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (autoCommit) restoreSessionStatementTimeout();
                        }
                    });
        }

        private ResultSet wrapResultSet(ResultSet rows) {
            return (ResultSet) Proxy.newProxyInstance(MediaAwsPostgresqlRuntimeState.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("next") || method.getName().equals("getBytes")
                                || method.getName().equals("getString") || method.getName().equals("getLong")
                                || method.getName().equals("getInt") || method.getName().equals("getTimestamp")) {
                            refreshNetworkTimeout();
                        }
                        try {
                            Object result = method.invoke(rows, arguments);
                            if (method.getName().equals("next") || method.getName().startsWith("get")) {
                                deadline.requireRemainingNanos();
                            }
                            return result;
                        }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }

        private void setStatementTimeout(boolean autoCommit) throws SQLException {
            long millis = remainingMillis(deadline);
            refreshNetworkTimeout();
            if (autoCommit && priorStatementTimeout == null) {
                try (Statement show = target.createStatement(); ResultSet value = show.executeQuery("SHOW statement_timeout")) {
                    if (!value.next()) throw new SQLException("PostgreSQL statement_timeout was unavailable");
                    priorStatementTimeout = value.getString(1);
                }
            }
            String scope = autoCommit ? "SET statement_timeout = '" : "SET LOCAL statement_timeout = '";
            try (Statement set = target.createStatement()) {
                set.execute(scope + millis + "ms'");
            }
            if (autoCommit) sessionTimeoutChanged = true;
        }

        private void restoreSessionStatementTimeout() {
            if (!sessionTimeoutChanged) return;
            try {
                if (deadline.remainingNanos() <= 0) {
                    evict = true;
                    return;
                }
                refreshNetworkTimeout();
                try (Statement restore = target.createStatement()) {
                    restore.execute("SET statement_timeout = '" + priorStatementTimeout + "'");
                }
                sessionTimeoutChanged = false;
            } catch (Exception restoreFailure) {
                evict = true;
            }
        }

        void close() throws SQLException {
            restoreSessionStatementTimeout();
            if (evict || deadline.remainingNanos() <= 0) {
                evictConnection(pooled);
            } else {
                try { target.setNetworkTimeout(Runnable::run, previousNetworkTimeout); }
                catch (SQLException restoreFailure) { evictConnection(pooled); }
            }
            target.close();
        }
    }

    void evictConnection(Connection connection) {
        ensureConfigured();
        Connection pooledConnection = connection instanceof PooledConnectionHandle handle
                ? handle.pooledConnection() : connection;
        dataSource.evictConnection(pooledConnection);
    }

    CommitCancelTask scheduleCommitCancel(Connection connection, long delayNanos) {
        try {
            PGConnection pgConnection = connection.unwrap(PGConnection.class);
            return new CommitCancelTask(pgConnection, Math.max(0, delayNanos));
        } catch (SQLException | RuntimeException unavailable) {
            return null;
        }
    }

    final class CommitCancelTask {
        private final Object lock = new Object();
        private final ScheduledFuture<?> timer;
        private boolean finished;
        private boolean requested;

        private CommitCancelTask(PGConnection pgConnection, long delayNanos) {
            timer = commitCancelTimer.schedule(() -> {
                synchronized (lock) {
                    if (finished || !commitCancelPermits.tryAcquire()) return;
                    requested = true;
                    try {
                        commitCancelWorkers.execute(() -> {
                            try {
                                pgConnection.cancelQuery();
                            } catch (SQLException | RuntimeException ignored) {
                                // Best effort only. COMMIT result and durable readback decide finality.
                            } finally {
                                commitCancelPermits.release();
                            }
                        });
                    } catch (RuntimeException rejected) {
                        requested = false;
                        commitCancelPermits.release();
                    }
                }
            }, delayNanos, TimeUnit.NANOSECONDS);
        }

        boolean requested() {
            synchronized (lock) { return requested; }
        }

        void finish(Connection connection) {
            boolean evict;
            synchronized (lock) {
                finished = true;
                timer.cancel(false);
                evict = requested;
            }
            // Even after a successful COMMIT ack, a cancel request can be in flight. Do not return
            // that physical session to the pool where the request might hit a later borrower.
            if (evict) evictConnection(connection);
        }
    }

    private interface PooledConnectionHandle {
        Connection pooledConnection();
    }

    boolean ready() {
        return readyWithSchema(SCHEMA_PROBE);
    }

    /** Check all core and source permissions on one checkout, then probe the bucket as usual. */
    boolean sourceAuthorizationReady() {
        return readyWithSchema(SOURCE_AUTHORIZATION_PROBE);
    }

    private boolean readyWithSchema(String query) {
        if (!configured()) return false;
        try { verifySchemaAndBucket(query); return true; }
        catch (RuntimeException failure) { return false; }
    }

    boolean ready(MediaOperationDeadline deadline) {
        if (!configured()) return false;
        deadline.requireRemainingNanos();
        try {
            verifyReady(deadline);
            deadline.requireRemainingNanos();
            return true;
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (RuntimeException failure) {
            deadline.requireRemainingNanos();
            return false;
        }
    }

    /** Probe the V070 audit table without checking unrelated Media tables or S3. */
    boolean policyAuditReady() {
        if (!configured()) return false;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement migration = connection.prepareStatement(
                    "SELECT 1 FROM flyway_schema_history "
                            + "WHERE version IN ('70', '070') "
                            + "AND script='V070__media_policy_decision_audit.sql' AND success=TRUE");
             var migrationResult = migration.executeQuery()) {
            if (!migrationResult.next()) return false;
            try (PreparedStatement audit = connection.prepareStatement(
                    "SELECT decision_id FROM media_policy_decision_audit WHERE 1=0");
                 var result = audit.executeQuery()) {
                return true;
            }
        } catch (SQLException | RuntimeException unavailable) {
            return false;
        }
    }

    void verifyReady() {
        verifySchemaAndBucket(SCHEMA_PROBE);
    }

    private void verifySchemaAndBucket(String query) {
        ensureConfigured();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement probe = connection.prepareStatement(query);
             var rows = probe.executeQuery()) {
            // Return the connection before waiting on S3.
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException("Media PostgreSQL schema is not ready", failure);
        }
        bucketReadiness.verify();
        ensureConfigured();
    }

    private void verifyBucket() {
        ensureConfigured();
        s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
    }

    void verifyReady(MediaOperationDeadline deadline) {
        ensureConfigured();
        deadline.requireRemainingNanos();
        try (Connection connection = connection(deadline);
             PreparedStatement probe = connection.prepareStatement(SCHEMA_PROBE);
             var rows = probe.executeQuery()) {
            deadline.requireRemainingNanos();
        } catch (java.sql.SQLException failure) {
            deadline.requireRemainingNanos();
            throw new IllegalStateException("Media PostgreSQL schema is not ready", failure);
        }
        deadline.requireRemainingNanos();
        try {
            s3.headBucket(S3PostgresqlMediaArtifactStore.withDeadlineForScanner(
                    HeadBucketRequest.builder().bucket(bucket).build(), deadline));
        } catch (RuntimeException failure) {
            deadline.requireRemainingNanos();
            throw new IllegalStateException("Media S3 bucket is not ready", failure);
        }
        deadline.requireRemainingNanos();
    }

    private void ensureConfigured() {
        if (!configured()) throw new IllegalStateException("Media AWS/PostgreSQL providers are not configured");
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        commitCancelTimer.shutdownNow();
        commitCancelWorkers.shutdownNow();
        RuntimeException failure = null;
        if (s3 != null) {
            try { s3.close(); } catch (RuntimeException closeFailure) { failure = closeFailure; }
        }
        if (dataSource != null) dataSource.close();
        if (failure != null) throw failure;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void configureStaticCredentials(
            S3ClientBuilder builder, Map<String, String> environment) {
        String accessReference = environment.getOrDefault("MEDIA_S3_ACCESS_KEY_REFERENCE", "").trim();
        String secretReference = environment.getOrDefault("MEDIA_S3_SECRET_KEY_REFERENCE", "").trim();
        if (accessReference.isBlank() && secretReference.isBlank()) return;
        if (accessReference.isBlank() || secretReference.isBlank()) {
            throw new IllegalStateException(
                    "MEDIA_S3_ACCESS_KEY_REFERENCE and MEDIA_S3_SECRET_KEY_REFERENCE must be configured together");
        }
        String accessKey = RuntimeSecretReference.resolveOptionalEnvironment(
                environment, accessReference, "Media S3 access key", true);
        String secretKey = RuntimeSecretReference.resolveOptionalEnvironment(
                environment, secretReference, "Media S3 secret key", true);
        builder.credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(accessKey, secretKey)));
    }

    private static String normalizePrefix(String value) {
        String normalized = value == null ? "media-runtime" : value.trim();
        normalized = normalized.replaceAll("^/+|/+$", "");
        if (normalized.isBlank() || normalized.contains("..")) {
            throw new IllegalArgumentException("MEDIA_S3_PREFIX is invalid");
        }
        return normalized;
    }

    private static URI absoluteHttpUri(String value, String field) {
        URI uri = URI.create(value.trim());
        if (uri.getScheme() == null || uri.getHost() == null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException(field + " must be an absolute HTTP(S) URI");
        }
        return uri;
    }

    private static int integer(
            Map<String, String> environment, String key, int fallback, int minimum, int maximum) {
        try {
            int value = Integer.parseInt(environment.getOrDefault(key, Integer.toString(fallback)).trim());
            if (value < minimum || value > maximum) {
                throw new IllegalArgumentException(key + " must be between " + minimum + " and " + maximum);
            }
            return value;
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(key + " must be an integer", failure);
        }
    }

    private static boolean bool(Map<String, String> environment, String key, boolean fallback) {
        String value = environment.get(key);
        if (value == null || value.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }

    private static boolean productionLike(String profile) {
        return MediaDeploymentProfiles.productionLike(profile);
    }
}
