package com.ghatana.media.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the same process hold and queued-socket observation without running a speech model. */
@Tag("integration")
class MediaDevJ16WorkerFaultTest {
    private static final java.util.concurrent.Executor VIRTUAL_THREADS = command -> Thread.ofVirtual().start(command);

    @Test
    void parsesOnlyOneCompleteWorkerIdentity() throws Exception {
        String name = "media-j16-fault-test-" + UUID.randomUUID();
        assertThat(MediaDevJ16WorkerFault.ContainerWorker.parse(name, "worker", "")).isNull();
        assertThat(MediaDevJ16WorkerFault.ContainerWorker.parse(name, "worker", "123:456"))
                .isEqualTo(new MediaDevJ16WorkerFault.ContainerWorker(name, "worker", 123, "456"));
        for (String malformed : new String[]{"Picked up JAVA_TOOL_OPTIONS", "123", "123:", "0:456", "2147483648:456",
                "123:456:789", "123:456\n124:457"}) {
            assertThatThrownBy(() -> MediaDevJ16WorkerFault.ContainerWorker.parse(name, "worker", malformed))
                    .isInstanceOf(java.io.IOException.class);
        }
    }

    /** Runs without a model and exercises the actual unprivileged OCI signal boundary. */
    @Test
    @EnabledIfEnvironmentVariable(named = "MEDIA_DEV_J16_RECORDER_IMAGE", matches = "sha256:[a-f0-9]{64}")
    void containerWorkerCanBeHeldAndKilledAfterDispatch() throws Exception {
        String name = "media-j16-fault-test-" + UUID.randomUUID();
        Path classes = Path.of(OciSocketServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String uid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid").toString();
        String gid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:gid").toString();
        Process launcher = new ProcessBuilder("docker", "run", "--rm", "--pull=never", "--name", name,
                "--network", "none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--env", "JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8",
                "--user", uid + ":" + gid, "--mount", "type=bind,src=" + classes + ",dst=" + classes + ",readonly",
                "--entrypoint", "/bin/sh", System.getenv("MEDIA_DEV_J16_RECORDER_IMAGE"), "-c",
                // A child mirrors the real worker; namespace init has special signal rules.
                "/opt/java/openjdk/bin/java -Djava.net.preferIPv4Stack=true -cp \"$1\" \"$2\" kokoro_\"\"worker.py & wait; sleep 2",
                "sh", classes.toString(), OciSocketServer.class.getName())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var reader = new BufferedReader(new InputStreamReader(launcher.getInputStream(), StandardCharsets.UTF_8));
            int port = Integer.parseInt(CompletableFuture.supplyAsync(() -> {
                try { return reader.readLine(); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
            }, VIRTUAL_THREADS).get(30, TimeUnit.SECONDS));
            var worker = MediaDevJ16WorkerFault.ContainerWorker.find(name, "kokoro_worker.py");
            assertThat(worker).isNotNull();
            worker.signal("STOP");
            worker.awaitStopped();
            var pending = CompletableFuture.runAsync(() -> {
                try {
                    Process client = new ProcessBuilder("docker", "exec", name, "/opt/java/openjdk/bin/java", "-cp",
                            classes.toString(), OciSocketClient.class.getName(), Integer.toString(port)).start();
                    if (!client.waitFor(15, TimeUnit.SECONDS) || client.exitValue() != 0) {
                        throw new IllegalStateException("OCI socket client failed");
                    }
                } catch (Exception failure) { throw new IllegalStateException(failure); }
            }, VIRTUAL_THREADS);
            worker.awaitQueued(pending, Duration.ofSeconds(5));
            assertThat(pending.isDone()).isFalse();
            worker.signal("KILL");
            assertThat(launcher.waitFor(10, TimeUnit.SECONDS)).isTrue();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            Process cleanup = new ProcessBuilder("docker", "rm", "-f", name).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            cleanup.waitFor(10, TimeUnit.SECONDS);
            if (launcher.isAlive()) launcher.destroyForcibly();
        }
    }

    public static final class OciSocketServer {
        public static void main(String[] args) throws Exception {
            try (ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                System.out.println(server.getLocalPort());
                System.out.flush();
                try (Socket socket = server.accept()) { socket.getInputStream().read(); }
            }
        }
    }

    public static final class OciSocketClient {
        public static void main(String[] args) throws Exception {
            try (Socket socket = new Socket("127.0.0.1", Integer.parseInt(args[0]))) {
                socket.getOutputStream().write("POST /v1/synthesize HTTP/1.0\r\n\r\nbody".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                try { socket.getInputStream().read(); } catch (java.io.IOException closed) { }
            }
        }
    }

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
            }, VIRTUAL_THREADS);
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
