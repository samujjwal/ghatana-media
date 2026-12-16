package com.ghatana.media.integration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ghatana.media.integration.MediaDevLiveFixtures.JSON;
import static com.ghatana.media.integration.MediaDevLiveFixtures.deleteTree;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs the deployed private receiver against disposable storage, with a transport-only lost ACK fault. */
final class PrivateAckReceiverFixture implements AutoCloseable {
    private static final Set<String> HOP_HEADERS = Set.of("connection", "content-length", "host", "transfer-encoding",
            "upgrade", "expect", "keep-alive");
    private final Path root;
    private final Path directory;
    private final Path credentialFile;
    private final Path signingFile;
    private final Path scripts;
    private final int receiverPort;
    private final HttpServer proxy;
    private final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicBoolean loseNextAck = new AtomicBoolean();
    private final AtomicInteger puts = new AtomicInteger();
    private Process receiver;

    PrivateAckReceiverFixture(String identity) throws Exception {
        this.identity = identity;
        Path repo = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (repo != null && !Files.isRegularFile(repo.resolve("deploy/local-dev/private-ack-receiver.py"))) {
            repo = repo.getParent();
        }
        if (repo == null) throw new IllegalStateException("Cannot locate the private receiver source");
        scripts = repo.resolve("deploy/local-dev");
        root = Files.createTempDirectory("media-private-ack-");
        directory = Files.createDirectory(root.resolve("data"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        credentialFile = privateFile(root.resolve("credential"), UUID.randomUUID().toString());
        signingFile = privateFile(root.resolve("signing-key"), UUID.randomUUID().toString());
        try (var socket = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
            receiverPort = socket.getLocalPort();
        }
        startReceiver();
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.setExecutor(executor);
        proxy.createContext("/", this::forward);
        proxy.start();
    }

    private final String identity;

    private static Path privateFile(Path path, String value) throws IOException {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(path, value);
        return path;
    }

    String credential() throws IOException { return Files.readString(credentialFile); }
    String signingKey() throws IOException { return Files.readString(signingFile); }
    String url() { return "http://127.0.0.1:" + proxy.getAddress().getPort(); }
    int putRequests() { return puts.get(); }
    void loseNextAcknowledgement() { loseNextAck.set(true); }

    private void startReceiver() throws Exception {
        receiver = new ProcessBuilder("python3", scripts.resolve("private-ack-receiver.py").toString(),
                "--directory", directory.toString(), "--identity", identity,
                "--credential-file", credentialFile.toString(), "--signing-key-file", signingFile.toString(),
                "--port", Integer.toString(receiverPort))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline && receiver.isAlive()) {
            try {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + receiverPort + "/v1/objects/" + "0".repeat(64)))
                        .timeout(Duration.ofSeconds(1)).GET().build();
                if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 401) return;
            } catch (IOException unavailable) { }
            Thread.sleep(50);
        }
        throw new AssertionError("Private receiver did not become ready");
    }

    void restart() throws Exception {
        receiver.destroyForcibly();
        assertThat(receiver.waitFor(10, TimeUnit.SECONDS)).isTrue();
        startReceiver();
    }

    private void forward(HttpExchange exchange) throws IOException {
        boolean put = exchange.getRequestMethod().equals("PUT");
        if (put) puts.incrementAndGet();
        byte[] body = exchange.getRequestBody().readAllBytes();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + receiverPort + exchange.getRequestURI()))
                .timeout(Duration.ofSeconds(10))
                .method(exchange.getRequestMethod(), put ? HttpRequest.BodyPublishers.ofByteArray(body)
                        : HttpRequest.BodyPublishers.noBody());
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (!HOP_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) values.forEach(v -> request.header(name, v));
        });
        try {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (put && response.statusCode() == 200 && loseNextAck.compareAndSet(true, false)) {
                // The receiver committed. Withhold the response until the caller's deadline expires.
                Thread.sleep(4000);
                exchange.close();
                return;
            }
            response.headers().map().forEach((name, values) -> {
                if (!HOP_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                    values.forEach(v -> exchange.getResponseHeaders().add(name, v));
                }
            });
            byte[] payload = response.body();
            exchange.sendResponseHeaders(response.statusCode(), payload.length == 0 ? -1 : payload.length);
            if (payload.length != 0) exchange.getResponseBody().write(payload);
            exchange.close();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            exchange.close();
        } catch (IOException unavailable) {
            exchange.close();
        }
    }

    JsonNode verify(JsonNode binding) throws Exception {
        var process = new ProcessBuilder("python3", "-c", """
                import json, pathlib, sys
                scripts, directory, credential, signing, identity, port, raw = sys.argv[1:]
                sys.path.insert(0, scripts)
                import verify_private_delivery as verify
                def status(key):
                    return verify.read_signed_status('http://127.0.0.1:' + port, key,
                        pathlib.Path(credential).read_text(), pathlib.Path(signing).read_bytes())
                print(json.dumps(verify.verify(json.loads(raw), identity, pathlib.Path(directory) / 'objects.sqlite', status)))
                """, scripts.toString(), directory.toString(), credentialFile.toString(), signingFile.toString(),
                identity, Integer.toString(receiverPort), JSON.writeValueAsString(binding)).redirectErrorStream(true).start();
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as("independent receiver verification: " + output).isZero();
        return JSON.readTree(output);
    }

    @Override public void close() {
        proxy.stop(0);
        executor.shutdownNow();
        if (receiver != null) {
            receiver.destroyForcibly();
            try { receiver.waitFor(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        deleteTree(root);
    }
}
