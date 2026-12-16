package com.ghatana.audio.video.vision.video;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Map;
import jdk.net.ExtendedSocketOptions;

/** DEV-only, same-user, one-request-per-connection adapter to the isolated OCI frame extractor. */
public final class DevFrameExtractionHost {
    private static final int MAGIC = 0x4d464531;
    private static final int MAX_SOURCE = 64 << 20;
    private static final int MAX_BMP = 32 << 20;
    private static final Duration DEADLINE = Duration.ofSeconds(90);

    private static final Duration GRACE = Duration.ofSeconds(5);

    private DevFrameExtractionHost() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("No command arguments accepted");
        String user = ProcessHandle.current().info().user().orElseThrow();
        Path socket = socketPath(System.getenv(), user);
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            listener.bind(UnixDomainSocketAddress.of(socket), 4);
            Object identity = fileIdentity(socket);
            var worker = new Worker();
            Thread hook = new Thread(() -> {
                try { listener.close(); } catch (IOException ignored) { /* stopping */ }
                worker.stop(GRACE);
                unlink(socket, identity);
            }, "frame-host-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
                if (!Files.getOwner(socket, LinkOption.NOFOLLOW_LINKS).getName().equals(user)
                        || !Files.getPosixFilePermissions(socket, LinkOption.NOFOLLOW_LINKS)
                                .equals(PosixFilePermissions.fromString("rw-------"))
                        || !identity.equals(fileIdentity(socket))) throw new IOException("Unsafe socket");
                while (listener.isOpen()) {
                    try (var client = listener.accept()) {
                        var peer = client.getOption(ExtendedSocketOptions.SO_PEERCRED);
                        if (peer == null || !user.equals(peer.user().getName())) continue;
                        // No unbounded queue or overlapping workers, including after timeout.
                        Thread request = worker.start(client, () -> {
                            try {
                                exchange(new DataInputStream(Channels.newInputStream(client)),
                                        new DataOutputStream(Channels.newOutputStream(client)), new VideoFrameExtractor());
                            } catch (IOException | RuntimeException rejected) {
                                // Closing the connection conveys failure without leaking paths or media.
                            }
                        });
                        if (!request.join(DEADLINE) && !worker.cancel(GRACE)) {
                            throw new IOException("Frame worker failed to terminate");
                        }
                    }
                }
            } finally {
                worker.stop(GRACE);
                unlink(socket, identity);
                try { Runtime.getRuntime().removeShutdownHook(hook); }
                catch (IllegalStateException ignored) { /* already shutting down */ }
            }
        }
    }

    // The worker never acquires this monitor. Admission and cancellation are serialized,
    // including when shutdown races with a freshly accepted connection.
    static final class Worker {
        private Thread active;
        private Closeable connection;
        private boolean stopping;

        synchronized Thread start(Closeable client, Runnable task) throws IOException {
            if (stopping || (active != null && active.isAlive())) throw new IOException("Frame worker unavailable");
            connection = client;
            active = Thread.ofPlatform().daemon(true).name("frame-host-request").start(task);
            return active;
        }

        synchronized void stop(Duration grace) {
            stopping = true;
            cancel(grace);
        }

        synchronized boolean cancel(Duration grace) {
            if (active == null || !active.isAlive()) return true;
            try { connection.close(); } catch (IOException ignored) { /* also interrupt below */ }
            active.interrupt();
            try {
                if (active.join(grace)) return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            // Never admit a replacement after a failed cancellation, or wait a second
            // grace period when the listener and JVM shutdown hook both stop.
            stopping = true;
            active = null;
            return false;
        }
    }

    static Path socketPath(Map<String, String> env, String user) throws IOException {
        if (!"dev".equals(env.get("MEDIA_RUNTIME_ENVIRONMENT"))
                || HostOciVisionWorkerSupervisor.brokerRequired(env)
                || env.containsKey(HostOciVisionWorkerSupervisor.BROKER_SOCKET_ENV)
                || env.containsKey(HostOciVisionWorkerSupervisor.BROKER_TOKEN_ENV)
                || !env.getOrDefault(HostOciVisionWorkerSupervisor.IMAGE_ENV, "")
                        .matches("(?:[^\\s,@]+@)?sha256:[a-f0-9]{64}")) {
            throw new IOException("A pinned direct DEV vision worker is required");
        }
        Path socket = Path.of(env.getOrDefault("MEDIA_DEV_FRAME_SOCKET", ""));
        Path parent = socket.getParent();
        if (!socket.isAbsolute() || parent == null || !socket.equals(socket.normalize())
                || !parent.toRealPath().equals(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !Files.getOwner(parent).getName().equals(user)
                || !Files.getPosixFilePermissions(parent).equals(PosixFilePermissions.fromString("rwx------"))
                || !Files.notExists(socket, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("A new socket in a private host directory is required");
        }
        return socket;
    }

    private static Object fileIdentity(Path socket) throws IOException {
        var attrs = Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isOther() || attrs.fileKey() == null) throw new IOException("Unknown socket identity");
        return attrs.fileKey();
    }

    private static void unlink(Path socket, Object identity) {
        try {
            if (identity.equals(fileIdentity(socket))) Files.delete(socket);
        } catch (IOException ignored) {
            // A replacement or stale socket must be resolved by its owner.
        }
    }

    static void exchange(DataInputStream in, DataOutputStream out, VideoFrameExtractor extractor) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("Invalid request");
        int ordinal = in.readInt();
        int size = in.readInt();
        if (ordinal < 0 || ordinal > 10_000_000 || size < 1 || size > MAX_SOURCE) throw new IOException("Invalid bounds");
        byte[] sourceHash = new byte[32];
        in.readFully(sourceHash);
        Path workspace = VideoFrameExtractor.createPrivateWorkspace();
        byte[] bmp;
        SourceMediaTimestamp time;
        try {
            Path source = Files.createFile(workspace.resolve("source.mp4"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            MessageDigest digest = sha256();
            try (var sink = Files.newOutputStream(source, LinkOption.NOFOLLOW_LINKS, java.nio.file.StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[64 << 10];
                for (int remaining = size; remaining > 0;) {
                    int count = Math.min(remaining, buffer.length);
                    in.readFully(buffer, 0, count);
                    digest.update(buffer, 0, count);
                    sink.write(buffer, 0, count);
                    remaining -= count;
                }
            }
            if (in.read() != -1 || !MessageDigest.isEqual(sourceHash, digest.digest())) throw new IOException("Invalid source");
            Path output = Files.createDirectory(workspace.resolve("output"));
            var frames = extractor.extractFrames(source, output, VideoFrameExtractor.ExtractionConfig.builder()
                    .sourceFrameNumber(ordinal).format("bmp").build());
            if (frames.size() != 1 || frames.getFirst().getFrameNumber() != ordinal) throw new IOException("Wrong frame");
            var frame = frames.getFirst();
            time = frame.getSourceTimestamp();
            Path path = frame.getPath();
            if (!time.isKnown() || !output.equals(path.getParent()) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(path) > MAX_BMP) throw new IOException("Invalid frame");
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                bmp = input.readNBytes(MAX_BMP + 1);
            }
            if (bmp.length < 2 || bmp.length > MAX_BMP || bmp[0] != 'B' || bmp[1] != 'M') throw new IOException("Invalid BMP");
        } finally {
            VideoFrameExtractor.cleanupStagingDirectory(workspace);
        }
        out.writeInt(MAGIC);
        out.writeInt(ordinal);
        out.write(sourceHash);
        out.writeLong(time.pts());
        out.writeLong(time.timeBaseNumerator());
        out.writeLong(time.timeBaseDenominator());
        out.writeInt(bmp.length);
        out.write(sha256().digest(bmp));
        out.write(bmp);
        out.flush();
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
