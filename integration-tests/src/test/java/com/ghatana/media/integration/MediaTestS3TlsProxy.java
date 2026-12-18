package com.ghatana.media.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** Test-only TLS termination for the isolated LocalStack S3 endpoint. */
final class MediaTestS3TlsProxy implements AutoCloseable {
    static final String PASSWORD = "changeit";
    private final Path keyStore;
    private final Path trustStore;
    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final URI upstream;

    MediaTestS3TlsProxy(Path directory, URI upstream, MediaDevIssuerHeadlessAuthFixture auth) throws Exception {
        if (!"http".equals(upstream.getScheme()) || upstream.getHost() == null || upstream.getPort() < 1) {
            throw new IllegalArgumentException("LocalStack S3 must have a local HTTP endpoint");
        }
        this.upstream = upstream;
        keyStore = directory.resolve("s3-test-tls.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "s3proxy", "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-keystore", keyStore.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD,
                "-keypass", PASSWORD, "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!keytool.waitFor(30, TimeUnit.SECONDS)) {
            keytool.destroyForcibly();
            throw new IOException("Test TLS key generation timed out");
        }
        if (keytool.exitValue() != 0) throw new IOException("Test TLS key generation failed");
        KeyStore store = KeyStore.getInstance(keyStore.toFile(), PASSWORD.toCharArray());
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, PASSWORD.toCharArray());
        trust.setCertificateEntry("s3-test-proxy", store.getCertificate("s3proxy"));
        auth.addGatewayTrust(trust);
        trustStore = directory.resolve("child-combined-trust.p12");
        try (var out = Files.newOutputStream(trustStore)) { trust.store(out, PASSWORD.toCharArray()); }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        listener = tls.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        workers.submit(this::accept);
    }

    Path trustStore() { return trustStore; }
    String endpoint() { return "https://127.0.0.1:" + listener.getLocalPort(); }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                sockets.add(client);
                workers.submit(() -> relay(client));
            } catch (IOException failure) {
                if (!listener.isClosed()) throw new IllegalStateException("Test TLS accept failed", failure);
            }
        }
    }

    private void relay(Socket client) {
        Socket server = new Socket();
        sockets.add(server);
        try (client; server) {
            client.setSoTimeout(15_000);
            ((SSLSocket) client).startHandshake();
            client.setSoTimeout(0);
            server.connect(new InetSocketAddress(upstream.getHost(), upstream.getPort()), 5_000);
            // Forward the original HTTP stream unchanged, including signed headers, chunked
            // bodies and keep-alive requests. Each direction streams with bounded buffers.
            workers.submit(() -> copy(server, client));
            copy(client, server);
        } catch (IOException ignored) {
            // The SDK may close an idle connection or stop during a request.
        } finally {
            sockets.remove(client);
            sockets.remove(server);
        }
    }

    private void copy(Socket source, Socket destination) {
        try {
            source.getInputStream().transferTo(destination.getOutputStream());
        } catch (IOException ignored) {
            // Closing either side terminates the other direction as well.
        } finally {
            closeSocket(source);
            closeSocket(destination);
        }
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public void close() throws Exception {
        listener.close();
        sockets.forEach(MediaTestS3TlsProxy::closeSocket);
        workers.shutdownNow();
        if (!workers.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new IOException("Test TLS proxy did not stop");
        }
        Files.deleteIfExists(keyStore);
        Files.deleteIfExists(trustStore);
    }
}
