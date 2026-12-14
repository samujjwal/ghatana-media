package com.ghatana.media.launcher;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaDevQualityWorkerGateTest {
    private static final String KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    @Test
    void bootstrapCarriesCredentialsOnlyThroughThePrivateInputPipe() throws Exception {
        Map<String, String> credentials = Map.of(
                "Authorization", "Bearer caller-token",
                "X-Tenant-Id", "tenant-a");
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();

        MediaDevQualityWorkerGate.writeBootstrap(encoded, KEY, credentials);
        MediaDevQualityWorkerGate.Bootstrap decoded = MediaDevQualityWorkerGate.readBootstrap(
                new ByteArrayInputStream(encoded.toByteArray()));

        assertThat(decoded.secret()).isEqualTo(KEY);
        assertThat(decoded.credentials()).isEqualTo(credentials);
    }

    @Test
    void bootstrapRejectsTrailingInputAndUnapprovedHeaders() throws Exception {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        MediaDevQualityWorkerGate.writeBootstrap(encoded, KEY, Map.of("Authorization", "Bearer token"));
        encoded.write(1);

        assertThatThrownBy(() -> MediaDevQualityWorkerGate.readBootstrap(
                new ByteArrayInputStream(encoded.toByteArray())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("trailing bytes");
        assertThatThrownBy(() -> MediaDevQualityWorkerGate.writeBootstrap(encoded, KEY,
                Map.of("X-Principal-Id", "forged")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("credential set");
    }

    @Test
    void gateAuthenticatesItsKeyAndInjectsTheDelegatedIdentityInsteadOfCallerHeaders() throws Exception {
        AtomicReference<HttpExchange> forwarded = new AtomicReference<>();
        HttpHandler delegate = exchange -> {
            forwarded.set(exchange);
            if (MediaDevQualityRoutes.OPTIMIZATIONS.equals(exchange.getRequestURI().getRawPath())) {
                Object cancellation = exchange.getAttribute(
                        MediaDevQualityWorkerGate.CANCELLATION_SIGNAL_ATTRIBUTE);
                ((MediaDevQualityWorkerGate.CancellationSignal) cancellation).bind(
                        new MediaDevQualityOptimizationRuntime.Run(java.time.Duration.ofMinutes(1)));
            }
            exchange.sendResponseHeaders(200, -1);
        };
        MediaDevQualityWorkerGate gate = new MediaDevQualityWorkerGate(delegate, KEY,
                Map.of("Authorization", "Bearer actual-caller", "X-Tenant-Id", "tenant-a"), false);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        HttpExchange exchange = signedExchange("POST", MediaDevQualityRoutes.OPTIMIZATIONS,
                "run-1", "1000000000", null, body);

        gate.handle(exchange);

        assertThat(forwarded.get().getRequestHeaders().getFirst("Authorization"))
                .isEqualTo("Bearer actual-caller");
        assertThat(forwarded.get().getRequestHeaders().getFirst("X-Tenant-Id")).isEqualTo("tenant-a");
        assertThat(forwarded.get().getRequestHeaders().getFirst(
                MediaDevQualityOptimizationSupervisor.REQUEST_ID_HEADER)).isNull();
        assertThat(forwarded.get().getRequestHeaders().getFirst(
                MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER)).isNull();
        verify(exchange).setAttribute(org.mockito.ArgumentMatchers.eq(
                MediaDevQualityWorkerGate.REMAINING_NANOS_ATTRIBUTE),
                org.mockito.ArgumentMatchers.any(MediaDevQualityWorkerGate.Budget.class));
    }

    @Test
    void gateHidesRequestsWithoutThePerProcessKey() throws Exception {
        HttpExchange exchange = exchange("POST", MediaDevQualityRoutes.OPTIMIZATIONS,
                Map.of(MediaDevQualityWorkerGate.REMAINING_NANOS_HEADER, "1000000000"));
        HttpHandler delegate = mock(HttpHandler.class);

        new MediaDevQualityWorkerGate(delegate, KEY, Map.of()).handle(exchange);

        verify(exchange).sendResponseHeaders(404, -1);
        verify(exchange).close();
        verify(delegate, org.mockito.Mockito.never()).handle(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void gateRejectsBudgetsOutsideTheOptimizerBound() throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        HttpExchange exchange = signedExchange("POST", MediaDevQualityRoutes.OPTIMIZATIONS,
                "run-1", "300000000001", null, body);
        HttpHandler delegate = mock(HttpHandler.class);

        new MediaDevQualityWorkerGate(delegate, KEY, Map.of()).handle(exchange);

        verify(exchange).sendResponseHeaders(400, -1);
        verify(delegate, org.mockito.Mockito.never()).handle(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void gateAllowsOnlyTheAcceptedInvocationToReceiveAuthenticatedCancellation() throws Exception {
        AtomicReference<HttpExchange> forwarded = new AtomicReference<>();
        HttpHandler delegate = exchange -> {
            forwarded.set(exchange);
            if (MediaDevQualityRoutes.OPTIMIZATIONS.equals(exchange.getRequestURI().getRawPath())) {
                Object cancellation = exchange.getAttribute(
                        MediaDevQualityWorkerGate.CANCELLATION_SIGNAL_ATTRIBUTE);
                ((MediaDevQualityWorkerGate.CancellationSignal) cancellation).bind(
                        new MediaDevQualityOptimizationRuntime.Run(java.time.Duration.ofMinutes(1)));
            }
            exchange.sendResponseHeaders(200, -1);
        };
        MediaDevQualityWorkerGate gate = new MediaDevQualityWorkerGate(delegate, KEY,
                Map.of("Authorization", "Bearer original-token", "X-Tenant-Id", "tenant-a"), false);

        String cancelPath = MediaDevQualityRoutes.OPTIMIZATIONS + "/run-1/cancel";
        HttpExchange beforeStart = signedCancelExchange("run-1", cancelPath,
                Map.of("Authorization", "Bearer refreshed-token", "X-Tenant-Id", "tenant-a"));
        gate.handle(beforeStart);
        verify(beforeStart).sendResponseHeaders(404, -1);

        byte[] optimizeBody = "{}".getBytes(StandardCharsets.UTF_8);
        HttpExchange optimize = signedExchange("POST", MediaDevQualityRoutes.OPTIMIZATIONS,
                "run-1", "1000000000", null, optimizeBody);
        gate.handle(optimize);

        HttpExchange wrongRequest = signedCancelExchange("run-2",
                MediaDevQualityRoutes.OPTIMIZATIONS + "/run-2/cancel",
                Map.of("Authorization", "Bearer refreshed-token", "X-Tenant-Id", "tenant-a"));
        gate.handle(wrongRequest);
        verify(wrongRequest).sendResponseHeaders(404, -1);

        HttpExchange cancel = signedCancelExchange("run-1", cancelPath,
                Map.of("Authorization", "Bearer refreshed-token", "X-Tenant-Id", "tenant-a"));
        gate.handle(cancel);

        assertThat(forwarded.get().getRequestURI().getRawPath())
                .isEqualTo(MediaDevQualityRoutes.OPTIMIZATIONS + "/run-1/cancel");
        assertThat(forwarded.get().getRequestHeaders().getFirst("Authorization"))
                .isEqualTo("Bearer refreshed-token");
        assertThat(forwarded.get().getRequestHeaders().getFirst("X-Tenant-Id"))
                .isEqualTo("tenant-a");
        assertThat(forwarded.get().getRequestHeaders().getFirst(
                MediaDevQualityWorkerProtocol.ENCRYPTED_CREDENTIALS_HEADER)).isNull();
    }

    @Test
    void gateQueuesCancellationAcceptedBeforeRuntimePreflightRegistersItsRun() throws Exception {
        AtomicReference<HttpExchange> optimizeForwarded = new AtomicReference<>();
        java.util.concurrent.CountDownLatch optimizeEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finishOptimize = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<Throwable> optimizeFailure = new AtomicReference<>();
        HttpHandler delegate = exchange -> {
            if (MediaDevQualityRoutes.OPTIMIZATIONS.equals(exchange.getRequestURI().getRawPath())) {
                optimizeForwarded.set(exchange);
                optimizeEntered.countDown();
                try {
                    if (!finishOptimize.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IOException("test did not release the worker preflight");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("test worker was interrupted", interrupted);
                }
            }
            exchange.sendResponseHeaders(200, -1);
        };
        MediaDevQualityWorkerGate gate = new MediaDevQualityWorkerGate(delegate, KEY, Map.of(), false);
        HttpExchange optimize = signedExchange("POST", MediaDevQualityRoutes.OPTIMIZATIONS,
                "run-pending", "1000000000", null, "{}".getBytes(StandardCharsets.UTF_8));
        Thread optimizeThread = new Thread(() -> {
            try { gate.handle(optimize); }
            catch (Throwable failure) { optimizeFailure.set(failure); }
        });
        optimizeThread.start();
        assertThat(optimizeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        String cancelPath = MediaDevQualityRoutes.OPTIMIZATIONS + "/run-pending/cancel";
        HttpExchange cancel = signedCancelExchange("run-pending", cancelPath,
                Map.of("Authorization", "Bearer refreshed-token"));
        gate.handle(cancel);

        byte[] cancelBody = ((ByteArrayOutputStream) cancel.getResponseBody()).toByteArray();
        String cancelNonce = cancel.getRequestHeaders().getFirst(MediaDevQualityWorkerProtocol.NONCE_HEADER);
        String cancelMac = cancel.getResponseHeaders().getFirst(MediaDevQualityWorkerProtocol.RESPONSE_MAC_HEADER);
        assertThat(MediaDevQualityWorkerProtocol.verifyResponse(KEY, "POST", cancelPath, "run-pending",
                cancelNonce, 200, cancelBody, cancelMac)).isTrue();
        assertThat(new String(cancelBody, StandardCharsets.UTF_8)).contains("\"cancelRequested\":true");

        MediaDevQualityWorkerGate.CancellationSignal signal = (MediaDevQualityWorkerGate.CancellationSignal)
                optimizeForwarded.get().getAttribute(MediaDevQualityWorkerGate.CANCELLATION_SIGNAL_ATTRIBUTE);
        MediaDevQualityOptimizationRuntime.Run run =
                new MediaDevQualityOptimizationRuntime.Run(java.time.Duration.ofMinutes(1));
        signal.bind(run);
        assertThat(run.cancelled()).isTrue();

        finishOptimize.countDown();
        optimizeThread.join(5_000);
        assertThat(optimizeThread.isAlive()).isFalse();
        assertThat(optimizeFailure.get()).isNull();
    }

    @Test
    void delegatedBudgetShrinksFromWorkerAdmissionTime() {
        MediaDevQualityWorkerGate.Budget budget = new MediaDevQualityWorkerGate.Budget(1_000L, 5_000L);

        assertThat(budget.remainingAt(3_000L)).isEqualTo(3_000L);
        assertThat(budget.remainingAt(8_000L)).isZero();
    }

    private static HttpExchange exchange(String method, String path, Map<String, String> headers) {
        HttpExchange exchange = mock(HttpExchange.class);
        Headers requestHeaders = new Headers();
        Headers responseHeaders = new Headers();
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        Map<String, Object> attributes = new HashMap<>();
        headers.forEach(requestHeaders::set);
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getAttribute(anyString())).thenAnswer(invocation -> attributes.get(invocation.getArgument(0)));
        doAnswer(invocation -> {
            attributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(exchange).setAttribute(anyString(), any());
        return exchange;
    }

    private static HttpExchange signedExchange(String method, String path, String requestId,
                                               String remaining, String encryptedCredentials, byte[] body) {
        return signedExchange(method, path, requestId, remaining, encryptedCredentials, body,
                MediaDevQualityWorkerProtocol.nonce());
    }

    private static HttpExchange signedExchange(String method, String path, String requestId,
                                               String remaining, String encryptedCredentials, byte[] body,
                                               String nonce) {
        Map<String, String> headers = new java.util.LinkedHashMap<>();
        headers.put(MediaDevQualityWorkerProtocol.NONCE_HEADER, nonce);
        if (requestId != null) headers.put(MediaDevQualityOptimizationSupervisor.REQUEST_ID_HEADER, requestId);
        if (remaining != null) headers.put(MediaDevQualityWorkerGate.REMAINING_NANOS_HEADER, remaining);
        if (encryptedCredentials != null) {
            headers.put(MediaDevQualityWorkerProtocol.ENCRYPTED_CREDENTIALS_HEADER, encryptedCredentials);
        }
        headers.put(MediaDevQualityWorkerProtocol.REQUEST_MAC_HEADER, MediaDevQualityWorkerProtocol.requestMac(
                KEY, method, path, requestId, remaining, nonce, body, encryptedCredentials));
        HttpExchange exchange = exchange(method, path, headers);
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body));
        return exchange;
    }

    private static HttpExchange signedCancelExchange(String requestId, String path,
                                                     Map<String, String> credentials) {
        String nonce = MediaDevQualityWorkerProtocol.nonce();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String encrypted = MediaDevQualityWorkerProtocol.encryptCredentials(KEY, "POST", path,
                requestId, nonce, credentials);
        return signedExchange("POST", path, requestId, null, encrypted, body, nonce);
    }
}
