package com.ghatana.media.launcher;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Test-only TLS termination for an actual isolated S3-compatible server. */
final class LocalTlsS3Proxy implements AutoCloseable {
    static final String PASSWORD = "test-only-tls-password";
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final Set<String> HOP_HEADERS = Set.of(
            "connection", "content-length", "host", "transfer-encoding", "expect", "upgrade");
    private final HttpsServer server;
    private final HttpClient backend = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI upstream;
    private final Path trustStore;

    LocalTlsS3Proxy(Path directory, URI upstream) throws Exception {
        this.upstream = upstream;
        Path keys = directory.resolve("s3-tls-keys.p12");
        Path cert = directory.resolve("s3-tls.cer");
        trustStore = directory.resolve("s3-tls-trust.p12");
        keytool("-genkeypair", "-noprompt", "-alias", "s3", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "2", "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", keys.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
        keytool("-exportcert", "-alias", "s3", "-keystore", keys.toString(), "-storepass", PASSWORD,
                "-file", cert.toString());
        keytool("-importcert", "-noprompt", "-alias", "s3", "-file", cert.toString(), "-keystore",
                trustStore.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD);
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keys)) { keyStore.load(in, PASSWORD.toCharArray()); }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keyStore, PASSWORD.toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, new SecureRandom());
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/", this::forward);
        server.start();
    }

    String endpoint() { return "https://127.0.0.1:" + server.getAddress().getPort(); }
    Path trustStore() { return trustStore; }

    private void forward(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        try {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            HttpRequest.Builder request = HttpRequest.newBuilder(
                    URI.create(upstream.toString() + exchange.getRequestURI())).timeout(Duration.ofSeconds(15));
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (!HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    values.forEach(value -> request.header(name, value));
                }
            });
            request.method(exchange.getRequestMethod(), body.length == 0
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            var response = backend.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            response.headers().map().forEach((name, values) -> {
                if (!HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    exchange.getResponseHeaders().put(name, values);
                }
            });
            boolean noBody = exchange.getRequestMethod().equals("HEAD")
                    || response.statusCode() == 204 || response.statusCode() == 304 || response.body().length == 0;
            if (exchange.getRequestMethod().equals("HEAD")) {
                response.headers().firstValue("content-length")
                        .ifPresent(value -> exchange.getResponseHeaders().set("Content-Length", value));
            }
            exchange.sendResponseHeaders(response.statusCode(), noBody ? -1 : response.body().length);
            if (!noBody) exchange.getResponseBody().write(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.sendResponseHeaders(503, -1);
        } catch (RuntimeException e) {
            exchange.sendResponseHeaders(502, -1);
        } finally {
            exchange.close();
        }
    }

    private static void keytool(String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(java.util.List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Test TLS key generation timed out");
        }
        if (process.exitValue() != 0) throw new IOException("Test TLS key generation failed");
    }

    @Override public void close() { server.stop(0); }
}
