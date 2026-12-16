package com.ghatana.media.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the same process hold and queued-socket observation without running a speech model. */
@Tag("integration")
class MediaDevJ16WorkerFaultTest {
    @Test
    void detectsAnActualQueuedRequestBeforeTheHeldWorkerIsKilled() throws Exception {
        Process server = new ProcessBuilder("python3", "-u", "-c", """
                import socket
                with socket.socket() as s:
                    s.bind(('127.0.0.1', 0))
                    s.listen(1)
                    print(s.getsockname()[1], flush=True)
                    c, _ = s.accept()
                    c.recv(1024)
                """).start();
        ProcessHandle worker = server.toHandle();
        try {
            int port = Integer.parseInt(new BufferedReader(new InputStreamReader(server.getInputStream(),
                    StandardCharsets.UTF_8)).readLine());
            MediaDevJ16WorkerFault.signal(worker, "STOP");
            MediaDevJ16WorkerFault.awaitStopped(worker);
            CompletableFuture<Void> pending = CompletableFuture.runAsync(() -> {
                try (Socket socket = new Socket("127.0.0.1", port)) {
                    socket.getOutputStream().write("POST /v1/synthesize HTTP/1.0\r\n\r\nbody".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    socket.getInputStream().read();
                } catch (java.io.IOException closed) {
                    // The stopped server is killed after the queued request is observed.
                }
            });
            MediaDevJ16WorkerFault.awaitQueuedRequest(worker, pending, Duration.ofSeconds(5));
            assertThat(pending.isDone()).isFalse();
            assertThat(worker.destroyForcibly()).isTrue();
            assertThat(server.waitFor(5, TimeUnit.SECONDS)).isTrue();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            if (worker.isAlive()) worker.destroyForcibly();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void refusesAStoppedWorkerWithoutAQueuedRequest() throws Exception {
        Process server = new ProcessBuilder("python3", "-c",
                "import socket,time; s=socket.socket(); s.bind(('127.0.0.1',0)); s.listen(1); print('ready',flush=True); time.sleep(30)").start();
        ProcessHandle worker = server.toHandle();
        try {
            // Wait for the listener to exist before holding the process.
            assertThat(new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))
                    .readLine()).isEqualTo("ready");
            MediaDevJ16WorkerFault.signal(worker, "STOP");
            MediaDevJ16WorkerFault.awaitStopped(worker);
            assertThatThrownBy(() -> MediaDevJ16WorkerFault.awaitQueuedRequest(worker,
                    new CompletableFuture<>(), Duration.ofMillis(100))).isInstanceOf(java.io.IOException.class);
        } finally {
            if (worker.isAlive()) worker.destroyForcibly();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }
}
