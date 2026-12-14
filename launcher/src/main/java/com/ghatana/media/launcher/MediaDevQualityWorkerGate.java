package com.ghatana.media.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.Headers;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Restricts a supervised J-19 worker listener to its private loopback invocation protocol. */
final class MediaDevQualityWorkerGate implements HttpHandler {
    static final String MODE_ENV = "MEDIA_DEV_QUALITY_WORKER_MODE";
    static final String BOUND_PORT_FILE_ENV = "MEDIA_DEV_QUALITY_WORKER_BOUND_PORT_FILE";
    static final String REMAINING_NANOS_HEADER = "X-Media-Quality-Remaining-Nanos";
    static final String REMAINING_NANOS_ATTRIBUTE =
            MediaDevQualityWorkerGate.class.getName() + ".remainingNanos";
    static final Set<String> DELEGATED_CREDENTIAL_HEADERS = Set.of(
            "Authorization", "X-API-Key", "X-Tenant-Id");
    private static final int CREDENTIALS_MAGIC = 0x4d4a3139;
    private static final int MAX_CREDENTIAL_HEADERS = 3;
    private static final int MAX_CREDENTIAL_BYTES = 16 * 1024;

    record Budget(long receivedAtNanos, long remainingNanos) {
        long remainingAt(long nowNanos) {
            return Math.max(0L, remainingNanos - Math.max(0L, nowNanos - receivedAtNanos));
        }
    }

    private static final String READY_PATH = "/health/ready";
    private static final String OPTIMIZE_PATH = MediaDevQualityRoutes.OPTIMIZATIONS;
    private static final String CANCEL_SUFFIX = "/cancel";
    private static final long MAX_REMAINING_NANOS = MediaDevQualityOptimizationRuntime.MAX_SEARCH_DURATION.toNanos();
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_WORKER_MESSAGES = 64;
    private final HttpHandler delegate;
    private final String secret;
    private final Map<String, String> delegatedCredentials;
    private final boolean processWatchdogEnabled;
    private final AtomicBoolean invocationAccepted = new AtomicBoolean();
    private final AtomicReference<String> invocationRequestId = new AtomicReference<>();
    private final AtomicReference<CancellationSignal> cancellationSignal = new AtomicReference<>();
    private final Object invocationLock = new Object();
    private final Set<String> seenNonces = ConcurrentHashMap.newKeySet();
    private final AtomicInteger messageCount = new AtomicInteger();

    record Bootstrap(String secret, Map<String, String> credentials) { }

    static final String CANCELLATION_SIGNAL_ATTRIBUTE =
            MediaDevQualityWorkerGate.class.getName() + ".cancellationSignal";

    static final class CancellationSignal {
        private MediaDevQualityOptimizationRuntime.Run run;
        private boolean requestedBeforeRun;

        synchronized boolean queueIfRunNotBound() {
            if (run != null) return false;
            requestedBeforeRun = true;
            return true;
        }

        synchronized void bind(MediaDevQualityOptimizationRuntime.Run activeRun) {
            if (run != null) throw new IllegalStateException("worker cancellation signal was already bound");
            run = java.util.Objects.requireNonNull(activeRun, "activeRun");
            if (requestedBeforeRun && !run.cancel()) {
                throw new IllegalStateException("preflight cancellation could not be applied to the quality run");
            }
        }
    }

    MediaDevQualityWorkerGate(HttpHandler delegate, String key, Map<String, String> delegatedCredentials) {
        this(delegate, key, delegatedCredentials, true);
    }

    MediaDevQualityWorkerGate(HttpHandler delegate, String key, Map<String, String> delegatedCredentials,
                              boolean processWatchdogEnabled) {
        this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
        if (key == null || !key.matches("[A-Za-z0-9_-]{32,128}")) {
            throw new IllegalArgumentException("the supervised quality worker key is malformed");
        }
        this.secret = key;
        Map<String, String> credentials = Map.copyOf(java.util.Objects.requireNonNull(
                delegatedCredentials, "delegatedCredentials"));
        if (!DELEGATED_CREDENTIAL_HEADERS.containsAll(credentials.keySet())) {
            throw new IllegalArgumentException("the supervised worker received an unsupported credential header");
        }
        this.delegatedCredentials = credentials;
        this.processWatchdogEnabled = processWatchdogEnabled;
    }

    static boolean enabled(Map<String, String> environment) {
        return Boolean.parseBoolean(environment.getOrDefault(MODE_ENV, "false"));
    }

    /** Reads the per-invocation key and approved credentials from the parent's private stdin pipe. */
    static Bootstrap readBootstrap(InputStream input) {
        java.util.Objects.requireNonNull(input, "input");
        try {
            DataInputStream data = new DataInputStream(input);
            if (data.readInt() != CREDENTIALS_MAGIC) {
                throw new IllegalStateException("the supervised quality worker credential frame is invalid");
            }
            String secret = readUtf8(data);
            if (!secret.matches("[A-Za-z0-9_-]{32,128}")) {
                throw new IllegalStateException("the supervised quality worker key is malformed");
            }
            int count = data.readInt();
            if (count < 0 || count > MAX_CREDENTIAL_HEADERS) {
                throw new IllegalStateException("the supervised quality worker credential count is invalid");
            }
            Map<String, String> credentials = new LinkedHashMap<>();
            for (int index = 0; index < count; index++) {
                String name = readUtf8(data);
                String value = readUtf8(data);
                if (!DELEGATED_CREDENTIAL_HEADERS.contains(name) || value.isBlank()
                        || credentials.putIfAbsent(name, value) != null) {
                    throw new IllegalStateException("the supervised quality worker credential frame is invalid");
                }
            }
            if (data.read() != -1) throw new IllegalStateException("the supervised worker bootstrap has trailing bytes");
            return new Bootstrap(secret, Map.copyOf(credentials));
        } catch (IOException failure) {
            throw new IllegalStateException("the supervised quality worker credential pipe is unavailable", failure);
        }
    }

    static void writeBootstrap(OutputStream output, String secret, Map<String, String> credentials) throws IOException {
        java.util.Objects.requireNonNull(output, "output");
        if (secret == null || !secret.matches("[A-Za-z0-9_-]{32,128}")) {
            throw new IllegalArgumentException("the supervised quality worker key is malformed");
        }
        Map<String, String> safe = Map.copyOf(java.util.Objects.requireNonNull(credentials, "credentials"));
        if (!DELEGATED_CREDENTIAL_HEADERS.containsAll(safe.keySet()) || safe.size() > MAX_CREDENTIAL_HEADERS) {
            throw new IllegalArgumentException("the supervised quality worker credential set is invalid");
        }
        DataOutputStream data = new DataOutputStream(output);
        data.writeInt(CREDENTIALS_MAGIC);
        writeUtf8(data, secret);
        data.writeInt(safe.size());
        for (String name : DELEGATED_CREDENTIAL_HEADERS) {
            String value = safe.get(name);
            if (value != null) {
                writeUtf8(data, name);
                writeUtf8(data, value);
            }
        }
        data.flush();
    }

    private static String readUtf8(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 1 || length > MAX_CREDENTIAL_BYTES) {
            throw new IllegalStateException("the supervised quality worker credential value is invalid");
        }
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new IOException("credential pipe ended early");
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalStateException("the supervised quality worker credential is not UTF-8", invalid);
        }
    }

    private static void writeUtf8(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > MAX_CREDENTIAL_BYTES) {
            throw new IllegalArgumentException("a delegated credential exceeds the worker pipe limit");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (exchange.getRequestURI().getRawQuery() != null) {
            hideWorker(exchange);
            return;
        }
        byte[] body = readRequestBody(exchange);
        if (body == null) return;
        String nonce = exchange.getRequestHeaders().getFirst(MediaDevQualityWorkerProtocol.NONCE_HEADER);
        String requestId = exchange.getRequestHeaders().getFirst(
                MediaDevQualityOptimizationSupervisor.REQUEST_ID_HEADER);
        String remaining = exchange.getRequestHeaders().getFirst(REMAINING_NANOS_HEADER);
        String encryptedCredentials = exchange.getRequestHeaders().getFirst(
                MediaDevQualityWorkerProtocol.ENCRYPTED_CREDENTIALS_HEADER);
        if (!MediaDevQualityWorkerProtocol.verifyRequest(secret, method, path, requestId, remaining, nonce,
                body, encryptedCredentials,
                exchange.getRequestHeaders().getFirst(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER))
                || !acceptNonce(nonce)) {
            hideWorker(exchange);
            return;
        }

        if (READY_PATH.equals(path) && "GET".equals(method) && body.length == 0
                && requestId == null && remaining == null && encryptedCredentials == null) {
            dispatchSigned(exchange, method, path, requestId, nonce, body, delegatedCredentials);
            return;
        }
        if (OPTIMIZE_PATH.equals(path) && "POST".equals(method)) {
            handleOptimize(exchange, method, path, nonce, requestId, remaining, encryptedCredentials, body);
            return;
        }
        String cancelRequestId = cancellationRequestId(path);
        if ("POST".equals(method) && cancelRequestId != null && cancelRequestId.equals(requestId)
                && remaining == null && encryptedCredentials != null
                && java.util.Arrays.equals(body, "{}".getBytes(StandardCharsets.UTF_8))) {
            boolean matchesInvocation;
            boolean queued = false;
            synchronized (invocationLock) {
                matchesInvocation = invocationAccepted.get() && cancelRequestId.equals(invocationRequestId.get());
                CancellationSignal signal = cancellationSignal.get();
                if (matchesInvocation && signal != null) queued = signal.queueIfRunNotBound();
            }
            if (queued) {
                byte[] accepted = ("{\"requestId\":\"" + requestId
                        + "\",\"cancelRequested\":true,\"scope\":\"DEV_ONLY\"}")
                        .getBytes(StandardCharsets.UTF_8);
                writeSignedResponse(exchange, method, path, requestId, nonce, 200, accepted);
                return;
            }
            if (!matchesInvocation) {
                hideWorker(exchange);
                return;
            }
            Map<String, String> credentials;
            try {
                credentials = MediaDevQualityWorkerProtocol.decryptCredentials(secret, method, path,
                        requestId, nonce, encryptedCredentials);
            } catch (IllegalArgumentException invalidCredentials) {
                hideWorker(exchange);
                return;
            }
            dispatchSigned(exchange, method, path, requestId, nonce, body, credentials);
            return;
        }
        hideWorker(exchange);
    }

    private void handleOptimize(HttpExchange exchange, String method, String path, String nonce,
                                String requestId, String remaining, String encryptedCredentials, byte[] body)
            throws IOException {
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            hideWorker(exchange);
            return;
        }
        long remainingNanos = parseRemainingNanos(remaining);
        if (remainingNanos <= 0 || remainingNanos > MAX_REMAINING_NANOS || encryptedCredentials != null) {
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
            return;
        }
        CancellationSignal signal = new CancellationSignal();
        synchronized (invocationLock) {
            if (invocationAccepted.get()) {
                hideWorker(exchange);
                return;
            }
            invocationRequestId.set(requestId);
            cancellationSignal.set(signal);
            invocationAccepted.set(true);
        }
        if (processWatchdogEnabled) armProcessWatchdog(remainingNanos);
        exchange.setAttribute(REMAINING_NANOS_ATTRIBUTE, new Budget(System.nanoTime(), remainingNanos));
        exchange.setAttribute(CANCELLATION_SIGNAL_ATTRIBUTE, signal);
        dispatchSigned(exchange, method, path, requestId, nonce, body, delegatedCredentials);
    }

    private void dispatchSigned(HttpExchange exchange, String method, String path, String requestId, String nonce,
                                byte[] body, Map<String, String> credentials) throws IOException {
        SignedResponseExchange signed = new SignedResponseExchange(exchange, secret, method, path, requestId, nonce);
        try {
            delegate.handle(new CredentialExchange(signed, credentials, body));
            signed.commit();
        } catch (IOException | RuntimeException failure) {
            signed.abort();
            throw failure;
        }
    }

    private void writeSignedResponse(HttpExchange exchange, String method, String path, String requestId,
                                     String nonce, int status, byte[] body) throws IOException {
        SignedResponseExchange signed = new SignedResponseExchange(exchange, secret, method, path, requestId, nonce);
        try {
            signed.sendResponseHeaders(status, body.length);
            signed.getResponseBody().write(body);
            signed.commit();
        } catch (IOException | RuntimeException failure) {
            signed.abort();
            throw failure;
        }
    }

    private boolean acceptNonce(String nonce) {
        if (nonce == null || messageCount.incrementAndGet() > MAX_WORKER_MESSAGES) return false;
        return seenNonces.add(nonce);
    }

    private static byte[] readRequestBody(HttpExchange exchange) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        try (InputStream input = exchange.getRequestBody()) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read > MAX_REQUEST_BYTES - body.size()) {
                    exchange.sendResponseHeaders(413, -1);
                    exchange.close();
                    return null;
                }
                body.write(buffer, 0, read);
            }
        }
        return body.toByteArray();
    }

    private static String cancellationRequestId(String path) {
        String prefix = OPTIMIZE_PATH + "/";
        if (!path.startsWith(prefix) || !path.endsWith(CANCEL_SUFFIX)) return null;
        String requestId = path.substring(prefix.length(), path.length() - CANCEL_SUFFIX.length());
        return requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}") ? requestId : null;
    }

    private static long parseRemainingNanos(String raw) {
        if (raw == null || !raw.matches("[1-9][0-9]{0,11}")) return -1;
        try { return Long.parseLong(raw); }
        catch (NumberFormatException invalid) { return -1; }
    }

    private static void hideWorker(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(404, -1);
        exchange.close();
    }

    private static void armProcessWatchdog(long remainingNanos) {
        ProcessHandle process = ProcessHandle.current();
        Thread.ofPlatform().daemon().name("media-j19-worker-watchdog").start(() -> {
            try { TimeUnit.NANOSECONDS.sleep(remainingNanos); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            try (var descendants = process.descendants()) {
                descendants.forEach(handle -> {
                    try { if (handle.isAlive()) handle.destroyForcibly(); }
                    catch (RuntimeException ignored) { }
                });
            } catch (RuntimeException ignored) {
                // The parent supervisor remains the primary process-tree watchdog.
            }
            try { if (process.isAlive()) process.destroyForcibly(); }
            catch (RuntimeException ignored) { }
        });
    }

    private static final class CredentialExchange extends HttpExchange {
        private final HttpExchange delegate;
        private final Headers requestHeaders;

        private CredentialExchange(HttpExchange delegate, Map<String, String> credentials, byte[] body) {
            this.delegate = delegate;
            this.requestHeaders = new Headers();
            this.requestHeaders.putAll(delegate.getRequestHeaders());
            for (String name : DELEGATED_CREDENTIAL_HEADERS) this.requestHeaders.remove(name);
            requestHeaders.remove(MediaDevQualityOptimizationSupervisor.REQUEST_ID_HEADER);
            requestHeaders.remove(REMAINING_NANOS_HEADER);
            requestHeaders.remove(MediaDevQualityWorkerProtocol.NONCE_HEADER);
            requestHeaders.remove(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER);
            requestHeaders.remove(MediaDevQualityWorkerProtocol.RESPONSE_MAC_HEADER);
            requestHeaders.remove(MediaDevQualityWorkerProtocol.ENCRYPTED_CREDENTIALS_HEADER);
            credentials.forEach(requestHeaders::set);
            this.requestBody = body.clone();
        }

        private final byte[] requestBody;

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return delegate.getResponseHeaders(); }
        @Override public URI getRequestURI() { return delegate.getRequestURI(); }
        @Override public String getRequestMethod() { return delegate.getRequestMethod(); }
        @Override public com.sun.net.httpserver.HttpContext getHttpContext() { return delegate.getHttpContext(); }
        @Override public void close() { delegate.close(); }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(requestBody); }
        @Override public OutputStream getResponseBody() { return delegate.getResponseBody(); }
        @Override public void sendResponseHeaders(int code, long length) throws IOException {
            delegate.sendResponseHeaders(code, length);
        }
        @Override public InetSocketAddress getRemoteAddress() { return delegate.getRemoteAddress(); }
        @Override public int getResponseCode() { return delegate.getResponseCode(); }
        @Override public InetSocketAddress getLocalAddress() { return delegate.getLocalAddress(); }
        @Override public String getProtocol() { return delegate.getProtocol(); }
        @Override public Object getAttribute(String name) { return delegate.getAttribute(name); }
        @Override public void setAttribute(String name, Object value) { delegate.setAttribute(name, value); }
        @Override public void setStreams(InputStream input, OutputStream output) { delegate.setStreams(input, output); }
        @Override public com.sun.net.httpserver.HttpPrincipal getPrincipal() { return delegate.getPrincipal(); }
    }

    private static final class SignedResponseExchange extends HttpExchange {
        private final HttpExchange delegate;
        private final String secret;
        private final String method;
        private final String path;
        private final String requestId;
        private final String nonce;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final OutputStream boundedBody = new OutputStream() {
            @Override public void write(int value) throws IOException {
                ensureCapacity(1);
                body.write(value);
            }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                ensureCapacity(length);
                body.write(bytes, offset, length);
            }
            @Override public void close() { }
            private void ensureCapacity(int additional) throws IOException {
                if (additional < 0 || additional > MAX_RESPONSE_BYTES - body.size()) {
                    throw new IOException("worker response exceeds its bounded size");
                }
            }
        };
        private int status = -1;
        private long declaredLength = -1;

        private SignedResponseExchange(HttpExchange delegate, String secret, String method, String path,
                                       String requestId, String nonce) {
            this.delegate = delegate;
            this.secret = secret;
            this.method = method;
            this.path = path;
            this.requestId = requestId;
            this.nonce = nonce;
        }

        private void commit() throws IOException {
            if (status < 100 || status > 599) throw new IOException("worker handler produced no HTTP response");
            byte[] responseBody = body.toByteArray();
            getResponseHeaders().set(MediaDevQualityWorkerProtocol.RESPONSE_MAC_HEADER,
                    MediaDevQualityWorkerProtocol.responseMac(secret, method, path, requestId, nonce, status,
                            responseBody));
            delegate.sendResponseHeaders(status,
                    declaredLength < 0 || responseBody.length == 0 ? -1 : responseBody.length);
            try (OutputStream output = delegate.getResponseBody()) {
                if (responseBody.length > 0) output.write(responseBody);
            } finally {
                delegate.close();
            }
        }

        private void abort() { delegate.close(); }

        @Override public Headers getRequestHeaders() { return delegate.getRequestHeaders(); }
        @Override public Headers getResponseHeaders() { return delegate.getResponseHeaders(); }
        @Override public URI getRequestURI() { return delegate.getRequestURI(); }
        @Override public String getRequestMethod() { return delegate.getRequestMethod(); }
        @Override public com.sun.net.httpserver.HttpContext getHttpContext() { return delegate.getHttpContext(); }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return delegate.getRequestBody(); }
        @Override public OutputStream getResponseBody() { return boundedBody; }
        @Override public void sendResponseHeaders(int code, long length) throws IOException {
            if (status != -1) throw new IOException("worker handler attempted to send multiple responses");
            status = code;
            declaredLength = length;
        }
        @Override public InetSocketAddress getRemoteAddress() { return delegate.getRemoteAddress(); }
        @Override public int getResponseCode() { return status == -1 ? delegate.getResponseCode() : status; }
        @Override public InetSocketAddress getLocalAddress() { return delegate.getLocalAddress(); }
        @Override public String getProtocol() { return delegate.getProtocol(); }
        @Override public Object getAttribute(String name) { return delegate.getAttribute(name); }
        @Override public void setAttribute(String name, Object value) { delegate.setAttribute(name, value); }
        @Override public void setStreams(InputStream input, OutputStream output) {
            delegate.setStreams(input, output);
        }
        @Override public com.sun.net.httpserver.HttpPrincipal getPrincipal() { return delegate.getPrincipal(); }
    }
}
