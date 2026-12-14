package com.ghatana.media.launcher;

import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;

/**
 * Supervises the complete J-19 invocation in a disposable Media worker JVM. The worker receives the original OIDC
 * credentials over the child's private stdin pipe, authenticates them through the normal Media security filter, and
 * independently resolves the caller's current workspace and rights. The request ID remains unchanged for durable
 * replay. The execution clock starts before child startup and delegation; the final response write to the original
 * remote caller is outside this optimizer-process budget.
 */
final class MediaDevQualityOptimizationSupervisor implements AutoCloseable {
    static final long MAX_EXECUTION_NANOS = MediaDevQualityOptimizationRuntime.MAX_SEARCH_DURATION.toNanos();
    static final String QUALITY_PATH = MediaDevQualityRoutes.OPTIMIZATIONS;
    static final String REQUEST_ID_HEADER = "X-Media-Quality-Request-ID";
    static final String WORKER_URL_PREFIX = "http://127.0.0.1:";
    private static final long STARTUP_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final long TERMINATION_RESERVE_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long WORKER_RESPONSE_RESERVE_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int MAX_WORKER_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_WORKER_HEALTH_BYTES = 64 * 1024;
    private static final int MAX_WORKER_REQUEST_BYTES = 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    record WorkerResponse(int status, byte[] body) {
        WorkerResponse {
            if (status < 100 || status > 599) throw new IllegalArgumentException("status is outside HTTP range");
            body = Objects.requireNonNull(body, "body").clone();
        }
        @Override public byte[] body() { return body.clone(); }
    }

    private final Map<String, String> environment;
    private final String javaExecutable;
    private final String classpath;
    private final HttpClient http;
    private final MediaDevQualityWorkerAdmission admission = new MediaDevQualityWorkerAdmission();
    private final Object workerStateLock = new Object();
    private volatile Worker activeWorker;
    private volatile boolean workerNeedsReap;
    private volatile boolean closed;

    MediaDevQualityOptimizationSupervisor(Map<String, String> environment) {
        this(environment, Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                System.getProperty("media.child.classpath", System.getProperty("java.class.path", "")));
    }

    MediaDevQualityOptimizationSupervisor(Map<String, String> environment, String javaExecutable, String classpath) {
        this.environment = Map.copyOf(Objects.requireNonNull(environment, "environment"));
        this.javaExecutable = Objects.requireNonNull(javaExecutable, "javaExecutable");
        if (classpath == null || classpath.isBlank()) {
            throw new IllegalArgumentException("a Media worker classpath is required for supervised quality optimization");
        }
        this.classpath = classpath;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    WorkerResponse execute(HttpExchange callerExchange, byte[] requestBody, String tenantId, String principalId,
                           String requestId) {
        long startedNanos = System.nanoTime();
        long deadlineNanos = startedNanos + MAX_EXECUTION_NANOS;
        Objects.requireNonNull(callerExchange, "callerExchange");
        Objects.requireNonNull(requestBody, "requestBody");
        if (requestBody.length > MAX_WORKER_REQUEST_BYTES) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(413,
                    "QUALITY_REQUEST_TOO_LARGE", "the validated optimization request exceeds the worker limit");
        }
        Map<String, String> delegatedCredentials = delegatedCredentials(callerExchange);
        if (closed) throw workerUnavailable("the supervised quality worker is shutting down");
        if (!admission.tryAcquire()) {
            if (workerNeedsReap && reapPreviousWorker() && admission.tryAcquire()) {
                // A prior child may have outlived its request. Reap it before admitting a retry.
            } else {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_OPTIMIZATION_IN_PROGRESS",
                        "this runtime already has its single bounded optimizer slot in use; retry after it finishes",
                        Map.of("maxConcurrentSearches", 1,
                                "workerTerminationConfirmed", !workerNeedsReap,
                                "retrySameRequestId", true));
            }
        }
        Worker active = null;
        boolean requestMayHaveReachedWorker = false;
        try {
            active = startWorker(deadlineNanos, delegatedCredentials, tenantId, principalId, requestId);
            long remainingNanos = deadlineNanos - System.nanoTime();
            long childBudgetNanos = remainingNanos - TERMINATION_RESERVE_NANOS - WORKER_RESPONSE_RESERVE_NANOS;
            if (childBudgetNanos <= 0) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(408,
                        "QUALITY_SEARCH_DEADLINE_EXCEEDED",
                        "the supervised worker did not become ready within the optimization budget",
                        Map.of("maxSearchDurationMillis", TimeUnit.NANOSECONDS.toMillis(MAX_EXECUTION_NANOS),
                                "outcome", "NOT_STARTED"));
            }
            String remaining = Long.toString(childBudgetNanos);
            byte[] workerBody = requestBody.clone();
            String nonce = MediaDevQualityWorkerProtocol.nonce();
            HttpRequest.Builder workerRequest = HttpRequest.newBuilder(URI.create(active.baseUrl() + QUALITY_PATH))
                    .timeout(Duration.ofNanos(Math.max(1, childBudgetNanos)))
                    .header("Content-Type", "application/json")
                    .header(MediaDevQualityWorkerProtocol.NONCE_HEADER, nonce)
                    .header(MediaDevQualityWorkerGate.REMAINING_NANOS_HEADER, remaining)
                    .header(REQUEST_ID_HEADER, requestId)
                    .header(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER,
                            MediaDevQualityWorkerProtocol.requestMac(active.secret(), "POST", QUALITY_PATH,
                                    requestId, remaining, nonce, workerBody, null))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(workerBody));
            copyCorrelationHeader(callerExchange, workerRequest, "X-Request-ID");
            copyCorrelationHeader(callerExchange, workerRequest, "X-Correlation-ID");
            HttpRequest request = workerRequest.build();
            requestMayHaveReachedWorker = true;
            long responseBudget = deadlineNanos - System.nanoTime() - TERMINATION_RESERVE_NANOS;
            HttpResponse<byte[]> response = sendBounded(request, MAX_WORKER_RESPONSE_BYTES, responseBudget);
            requireAuthenticatedResponse(active, "POST", QUALITY_PATH, requestId, nonce, response);
            if (System.nanoTime() >= deadlineNanos - TERMINATION_RESERVE_NANOS) {
                throw new IOException("the supervised worker response exceeded the J-19 budget");
            }
            boolean stopped = terminateWorker(active, terminationDeadline(deadlineNanos));
            recordTermination(active, stopped);
            if (!stopped) {
                throw outcomeUnknown("the optimizer returned but its worker did not terminate", false);
            }
            return new WorkerResponse(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            boolean stopped = active == null || terminateWorker(active, terminationDeadline(deadlineNanos));
            if (active != null) recordTermination(active, stopped);
            Thread.currentThread().interrupt();
            if (!requestMayHaveReachedWorker) throw workerUnavailable("the supervised quality worker was interrupted before dispatch");
            throw outcomeUnknown("the supervised quality worker was interrupted", stopped);
        } catch (TimeoutException failure) {
            if (active != null && requestMayHaveReachedWorker) {
                boolean stopped = terminateWorker(active, terminationDeadline(deadlineNanos));
                recordTermination(active, stopped);
                throw outcomeUnknown("the supervised quality worker missed the 300 second execution budget", stopped);
            }
            boolean stopped = active == null || terminateWorker(active, terminationDeadline(deadlineNanos));
            if (active != null) recordTermination(active, stopped);
            throw workerUnavailable("the supervised quality worker timed out before dispatch");
        } catch (IOException failure) {
            boolean stopped = active == null || terminateWorker(active, terminationDeadline(deadlineNanos));
            if (active != null) recordTermination(active, stopped);
            if (!requestMayHaveReachedWorker) throw workerUnavailable("the supervised quality worker could not start");
            throw outcomeUnknown("the supervised quality worker failed after dispatch", stopped);
        } catch (RuntimeException failure) {
            boolean stopped = active == null || terminateWorker(active, terminationDeadline(deadlineNanos));
            if (active != null) recordTermination(active, stopped);
            if (requestMayHaveReachedWorker) {
                throw outcomeUnknown("the supervised quality worker failed after dispatch", stopped);
            }
            throw failure;
        } finally {
            admission.finish(!workerNeedsReap);
        }
    }

    /** Forwards cancellation only to the live child invocation that matches this authenticated owner and request. */
    WorkerResponse cancel(HttpExchange callerExchange, String tenantId, String principalId, String requestId) {
        Objects.requireNonNull(callerExchange, "callerExchange");
        Worker worker;
        synchronized (workerStateLock) {
            worker = activeWorker;
            if (closed || worker == null || !worker.matches(tenantId, principalId, requestId)
                    || worker.port() < 1 || !worker.process().isAlive()) return null;
        }

        Map<String, String> credentials = delegatedCredentials(callerExchange);
        if (credentials.isEmpty()) {
            throw cancellationOutcomeUnknown("the authenticated caller credential was unavailable for delegation");
        }
        String path = QUALITY_PATH + "/" + requestId + "/cancel";
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String nonce = MediaDevQualityWorkerProtocol.nonce();
        String encryptedCredentials = MediaDevQualityWorkerProtocol.encryptCredentials(worker.secret(), "POST",
                path, requestId, nonce, credentials);
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(worker.baseUrl() + path))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header(MediaDevQualityWorkerProtocol.NONCE_HEADER, nonce)
                .header(REQUEST_ID_HEADER, requestId)
                .header(MediaDevQualityWorkerProtocol.ENCRYPTED_CREDENTIALS_HEADER, encryptedCredentials)
                .header(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER,
                        MediaDevQualityWorkerProtocol.requestMac(worker.secret(), "POST", path,
                                requestId, null, nonce, body, encryptedCredentials))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        copyCorrelationHeader(callerExchange, request, "X-Request-ID");
        copyCorrelationHeader(callerExchange, request, "X-Correlation-ID");
        try {
            HttpResponse<byte[]> response = sendBounded(request.build(), MAX_WORKER_RESPONSE_BYTES,
                    TimeUnit.SECONDS.toNanos(3));
            requireAuthenticatedResponse(worker, "POST", path, requestId, nonce, response);
            return new WorkerResponse(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw cancellationOutcomeUnknown("the supervised quality cancellation was interrupted");
        } catch (IOException | TimeoutException failure) {
            throw cancellationOutcomeUnknown("the supervised quality cancellation could not be confirmed");
        }
    }

    private static MediaDevQualityOptimizationRuntime.QualityRefusedException cancellationOutcomeUnknown(
            String message) {
        return new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                "QUALITY_CANCELLATION_OUTCOME_UNKNOWN", message
                + "; inspect or retry the same requestId to reconcile the search", Map.of(
                "outcome", "UNKNOWN", "retrySameRequestId", true));
    }

    private static void requireAuthenticatedResponse(Worker worker, String method, String path, String requestId,
                                                     String nonce, HttpResponse<byte[]> response) throws IOException {
        if (!MediaDevQualityWorkerProtocol.verifyResponse(worker.secret(), method, path, requestId, nonce,
                response.statusCode(), response.body(), response.headers().firstValue(
                        MediaDevQualityWorkerProtocol.RESPONSE_MAC_HEADER).orElse(null))) {
            throw new IOException("the supervised worker response could not be authenticated");
        }
    }

    private Worker startWorker(long operationDeadlineNanos, Map<String, String> delegatedCredentials,
                               String tenantId, String principalId, String requestId) {
        if (closed) throw workerUnavailable("the supervised quality worker is shutting down");
        Process process = null;
        String secret = randomSecret();
        Path workerDirectory = null;
        long deadlineNanos = Math.min(operationDeadlineNanos,
                System.nanoTime() + STARTUP_LIMIT_NANOS);
        try {
            workerDirectory = createPrivateWorkerDirectory();
            Path boundPortFile = workerDirectory.resolve("bound-port");
            ProcessBuilder builder = new ProcessBuilder(javaExecutable, "-cp", classpath,
                    "com.ghatana.media.launcher.MediaLauncher");
            builder.environment().putAll(environment);
            builder.environment().put(MediaDevQualityWorkerGate.MODE_ENV, "true");
            builder.environment().put(MediaDevQualityWorkerGate.BOUND_PORT_FILE_ENV, boundPortFile.toString());
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            Worker started = new Worker(process, secret, -1, tenantId, principalId, requestId, workerDirectory);
            synchronized (workerStateLock) {
                if (!closed) activeWorker = started;
            }
            if (closed) {
                boolean stopped = terminateWorker(started, terminationDeadline(deadlineNanos));
                if (stopped) started.cleanupPrivateDirectory();
                else recordTermination(started, false);
                throw workerUnavailable("the supervised quality worker is shutting down");
            }
            try (DataOutputStream input = new DataOutputStream(process.getOutputStream())) {
                MediaDevQualityWorkerGate.writeBootstrap(input, secret, delegatedCredentials);
            }
            awaitReady(started, deadlineNanos);
            if (!process.isAlive()) throw new IOException("the worker exited during readiness");
            return started;
        } catch (IOException | InterruptedException | UnsupportedOperationException | TimeoutException failure) {
            if (process != null) {
                Worker partial = new Worker(process, secret, -1, tenantId, principalId, requestId, workerDirectory);
                boolean stopped = terminateWorker(partial, terminationDeadline(deadlineNanos));
                recordTermination(partial, stopped);
            } else {
                deleteWorkerDirectory(workerDirectory);
            }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw workerUnavailable("the supervised quality worker failed to become ready");
        } catch (RuntimeException failure) {
            if (process != null) {
                Worker partial = new Worker(process, secret, -1, tenantId, principalId, requestId, workerDirectory);
                boolean stopped = terminateWorker(partial, terminationDeadline(deadlineNanos));
                recordTermination(partial, stopped);
            } else {
                deleteWorkerDirectory(workerDirectory);
            }
            throw failure;
        }
    }

    private void awaitReady(Worker candidate, long deadlineNanos) throws IOException, InterruptedException,
            TimeoutException {
        candidate.setPort(awaitBoundPort(candidate, deadlineNanos));
        String path = "/health/ready";
        while (System.nanoTime() < deadlineNanos) {
            if (!candidate.process().isAlive()) throw new IOException("the supervised quality worker exited before readiness");
            long remaining = deadlineNanos - System.nanoTime();
            String nonce = MediaDevQualityWorkerProtocol.nonce();
            HttpRequest probe = HttpRequest.newBuilder(URI.create(candidate.baseUrl() + path))
                    .timeout(Duration.ofNanos(Math.min(remaining, TimeUnit.SECONDS.toNanos(2))))
                    .header(MediaDevQualityWorkerProtocol.NONCE_HEADER, nonce)
                    .header(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER,
                            MediaDevQualityWorkerProtocol.requestMac(candidate.secret(), "GET", path,
                                    null, null, nonce, new byte[0], null))
                    .GET().build();
            try {
                long probeBudget = deadlineNanos - System.nanoTime();
                HttpResponse<byte[]> response = sendBounded(probe, MAX_WORKER_HEALTH_BYTES, probeBudget);
                if (MediaDevQualityWorkerProtocol.verifyResponse(candidate.secret(), "GET", path, null, nonce,
                        response.statusCode(), response.body(), response.headers().firstValue(
                                MediaDevQualityWorkerProtocol.RESPONSE_MAC_HEADER).orElse(null))
                        && response.statusCode() == 200 && readinessReady(response.body())) return;
            } catch (IOException | TimeoutException unavailableYet) {
                // Retry only authenticated readiness; the key never travels over the listener.
            }
            if (Thread.interrupted()) throw new InterruptedException("worker readiness was interrupted");
            try { Thread.sleep(50); }
            catch (InterruptedException interrupted) { throw interrupted; }
        }
        throw new IOException("the supervised quality worker did not become ready before its deadline");
    }

    private static int awaitBoundPort(Worker candidate, long deadlineNanos)
            throws IOException, InterruptedException, TimeoutException {
        Path portFile = candidate.portFile();
        while (System.nanoTime() < deadlineNanos) {
            if (!candidate.process().isAlive()) {
                throw new IOException("the supervised quality worker exited before publishing its listener");
            }
            if (Files.exists(portFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(portFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.size(portFile) > 5) {
                    throw new IOException("the supervised quality worker listener record is invalid");
                }
                String raw = Files.readString(portFile, StandardCharsets.US_ASCII);
                if (!raw.matches("[1-9][0-9]{0,4}")) {
                    throw new IOException("the supervised quality worker listener record is invalid");
                }
                int port = Integer.parseInt(raw);
                if (port > 65_535) throw new IOException("the supervised quality worker listener port is invalid");
                Files.deleteIfExists(portFile);
                return port;
            }
            if (Thread.interrupted()) throw new InterruptedException("worker listener discovery was interrupted");
            Thread.sleep(10);
        }
        throw new TimeoutException("the supervised quality worker did not publish its listener before deadline");
    }

    private static Path createPrivateWorkerDirectory() throws IOException {
        Path directory;
        try {
            directory = Files.createTempDirectory("media-j19-worker-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException unsupported) {
            directory = Files.createTempDirectory("media-j19-worker-");
            if (!directory.toFile().setReadable(false, false)
                    || !directory.toFile().setWritable(false, false)
                    || !directory.toFile().setExecutable(false, false)
                    || !directory.toFile().setReadable(true, true)
                    || !directory.toFile().setWritable(true, true)
                    || !directory.toFile().setExecutable(true, true)) {
                Files.deleteIfExists(directory);
                throw new IOException("the worker listener directory could not be restricted to its owner");
            }
        }
        return directory;
    }

    private static void deleteWorkerDirectory(Path directory) {
        if (directory == null) return;
        try {
            Files.deleteIfExists(directory.resolve("bound-port"));
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // The worker can only leave its private listener marker here; cleanup is best-effort after reap.
        }
    }

    private static boolean readinessReady(byte[] bytes) {
        String body = new String(bytes, StandardCharsets.UTF_8);
        return body.contains("\"status\":\"READY\"") && body.contains("\"coreExecutionReady\":true");
    }

    private HttpResponse<byte[]> sendBounded(HttpRequest request, int maxBytes, long timeoutNanos)
            throws IOException, InterruptedException, TimeoutException {
        if (timeoutNanos <= 0) throw new TimeoutException("the supervised worker deadline elapsed");
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request, info ->
                new BoundedBodySubscriber(maxBytes));
        try {
            return pending.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("the supervised worker returned an invalid response", cause);
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw timeout;
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            throw interrupted;
        }
    }

    private static Map<String, String> delegatedCredentials(HttpExchange exchange) {
        Map<String, String> credentials = new LinkedHashMap<>();
        MediaSecurityFilter.VerifiedOidcBearer verifiedBearer = MediaSecurityFilter.verifiedOidcBearer(exchange);
        if (verifiedBearer != null) {
            // MediaSecurityFilter removes the bearer from mutable request headers after verification.
            // Forward only the request-scoped, signature-verified capability so the isolated worker can
            // independently reauthenticate and resolve current membership and rights.
            credentials.put("Authorization", "Bearer " + verifiedBearer.token());
        } else if (MediaSecurityFilter.authenticatedPrincipal(exchange) != null) {
            // Non-OIDC authenticated modes retain the header only after the parent filter admitted them.
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization != null) credentials.put("Authorization", authorization);
        }
        for (String name : List.of("X-API-Key", "X-Tenant-Id")) {
            String value = exchange.getRequestHeaders().getFirst(name);
            if (value != null && MediaSecurityFilter.authenticatedPrincipal(exchange) != null) {
                credentials.put(name, value);
            }
        }
        return Map.copyOf(credentials);
    }

    private static void copyCorrelationHeader(HttpExchange exchange, HttpRequest.Builder target, String header) {
        String value = exchange.getRequestHeaders().getFirst(header);
        if (value != null && value.matches("[A-Za-z0-9._:-]{1,128}")) target.header(header, value);
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private boolean terminateWorker(Worker candidate, long deadlineNanos) {
        boolean stopped = terminateTree(candidate, deadlineNanos);
        return stopped;
    }

    private static boolean terminateTree(Worker worker, long deadlineNanos) {
        Process process = worker.process();
        Map<Long, ProcessHandle> observed = worker.observed();
        ProcessHandle root = process.toHandle();
        boolean processTreeInspectionComplete = true;
        while (System.nanoTime() < deadlineNanos) {
            try (var descendants = root.descendants()) {
                descendants.forEach(handle -> observed.put(handle.pid(), handle));
            } catch (RuntimeException inaccessible) {
                processTreeInspectionComplete = false;
            }
            for (ProcessHandle child : observed.values()) {
                try { if (child.isAlive()) child.destroyForcibly(); }
                catch (RuntimeException ignored) { }
            }
            try { if (root.isAlive()) root.destroyForcibly(); }
            catch (RuntimeException ignored) { }
            try { if (process.isAlive()) process.destroyForcibly(); }
            catch (RuntimeException ignored) { }

            boolean alive = process.isAlive() || root.isAlive()
                    || observed.values().stream().anyMatch(ProcessHandle::isAlive);
            if (!alive && processTreeInspectionComplete) return true;
            try { Thread.sleep(Math.min(25, Math.max(1,
                    TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())))); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return processTreeInspectionComplete && !process.isAlive() && !root.isAlive()
                && observed.values().stream().noneMatch(ProcessHandle::isAlive);
    }

    private static long terminationDeadline(long operationDeadlineNanos) {
        return Math.min(operationDeadlineNanos, System.nanoTime() + TERMINATION_RESERVE_NANOS);
    }

    private boolean reapPreviousWorker() {
        synchronized (workerStateLock) {
            if (!admission.workerMayOutliveInvocation()) return true;
            Worker previous = activeWorker;
            boolean stopped = previous == null
                    || terminateWorker(previous, System.nanoTime() + TERMINATION_RESERVE_NANOS);
            if (stopped) {
                activeWorker = null;
                workerNeedsReap = false;
                admission.markReaped();
                if (previous != null) previous.cleanupPrivateDirectory();
            }
            return stopped;
        }
    }

    private void recordTermination(Worker candidate, boolean stopped) {
        if (stopped) candidate.cleanupPrivateDirectory();
        synchronized (workerStateLock) {
            boolean sameProcess = activeWorker == null || activeWorker.process() == candidate.process();
            if (!sameProcess) return;
            if (stopped) {
                if (activeWorker != null && activeWorker.process() == candidate.process()) activeWorker = null;
                workerNeedsReap = false;
            } else {
                activeWorker = candidate;
                workerNeedsReap = true;
            }
        }
    }

    private static MediaDevQualityOptimizationRuntime.QualityRefusedException workerUnavailable(String message) {
        return new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                "QUALITY_OPTIMIZATION_WORKER_UNAVAILABLE", message,
                Map.of("outcome", "NOT_STARTED", "retrySameRequestId", true));
    }

    private static MediaDevQualityOptimizationRuntime.QualityRefusedException outcomeUnknown(String message,
                                                                                              boolean stopped) {
        return new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                "QUALITY_SEARCH_OUTCOME_UNKNOWN", message + "; retry the same requestId to reconcile durable outputs",
                Map.of("outcome", "UNKNOWN", "retrySameRequestId", true,
                        "workerTerminationConfirmed", stopped,
                        "maxSearchDurationMillis", TimeUnit.NANOSECONDS.toMillis(MAX_EXECUTION_NANOS)));
    }

    @Override
    public void close() {
        Worker active;
        synchronized (workerStateLock) {
            closed = true;
            admission.close();
            active = activeWorker;
        }
        if (active != null) {
            recordTermination(active, terminateWorker(active,
                    terminationDeadline(System.nanoTime() + TERMINATION_RESERVE_NANOS)));
        }
    }

    private static final class Worker {
        private final Process process;
        private final String secret;
        private volatile int port;
        private final String tenantId;
        private final String principalId;
        private final String requestId;
        private final Path workerDirectory;
        private final java.util.concurrent.atomic.AtomicBoolean directoryCleaned =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final Map<Long, ProcessHandle> observed = new ConcurrentHashMap<>();

        private Worker(Process process, String secret, int port, String tenantId, String principalId,
                       String requestId, Path workerDirectory) {
            this.process = process;
            this.secret = secret;
            this.port = port;
            this.tenantId = tenantId;
            this.principalId = principalId;
            this.requestId = requestId;
            this.workerDirectory = workerDirectory;
        }

        Process process() { return process; }
        String secret() { return secret; }
        int port() { return port; }
        void setPort(int value) { this.port = value; }
        Map<Long, ProcessHandle> observed() { return observed; }
        Path portFile() { return workerDirectory.resolve("bound-port"); }
        void cleanupPrivateDirectory() {
            if (directoryCleaned.compareAndSet(false, true)) deleteWorkerDirectory(workerDirectory);
        }
        boolean matches(String tenant, String principal, String request) {
            return tenantId.equals(tenant) && principalId.equals(principal) && requestId.equals(request);
        }
        String baseUrl() { return WORKER_URL_PREFIX + port; }
    }

    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximumBytes;
        private final ByteArrayOutputStream body;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int received;

        BoundedBodySubscriber(int maximumBytes) {
            this.maximumBytes = maximumBytes;
            this.body = new ByteArrayOutputStream(Math.min(maximumBytes, 8192));
        }

        @Override public CompletionStage<byte[]> getBody() { return result; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            try {
                for (ByteBuffer buffer : buffers) {
                    int count = buffer.remaining();
                    if (count > maximumBytes - received) {
                        subscription.cancel();
                        result.completeExceptionally(new IOException("worker response exceeded its bounded size"));
                        return;
                    }
                    byte[] chunk = new byte[count];
                    buffer.get(chunk);
                    body.write(chunk, 0, chunk.length);
                    received += count;
                }
                subscription.request(1);
            } catch (RuntimeException failure) {
                subscription.cancel();
                result.completeExceptionally(failure);
            }
        }

        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(body.toByteArray()); }
    }
}
