package com.ghatana.audio.video.vision.video;

import jdk.net.ExtendedSocketOptions;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;

/** DEV container transport to the same isolated host extractor. No command or path crosses the socket. */
public final class DevFrameExtractionClient extends VideoFrameExtractor {
    private static final int MAGIC = 0x4d464531;
    private final Path socket;

    private DevFrameExtractionClient(Path socket) { this.socket = socket; }

    public static VideoFrameExtractor configured(Map<String, String> environment) {
        String value = environment.get("MEDIA_DEV_FRAME_SOCKET");
        if (value == null || value.isBlank()) return new VideoFrameExtractor();
        if (!"dev".equals(environment.get("MEDIA_RUNTIME_ENVIRONMENT"))
                || !"dev".equals(environment.get("MEDIA_PROFILE"))
                || HostOciVisionWorkerSupervisor.brokerRequired(environment)
                || HostOciVisionWorkerSupervisor.brokerRequired()
                || HostOciVisionWorkerSupervisor.brokerConfigured()
                || !"/run/media/frames/extract.sock".equals(value)) {
            throw new IllegalArgumentException("Local frame socket requires the dedicated DEV deployment");
        }
        return new DevFrameExtractionClient(Path.of(value));
    }

    @Override
    public List<ExtractedFrame> extractFrames(Path video, Path output, ExtractionConfig config) throws IOException {
        Integer ordinal = config.getSourceFrameNumber();
        if (ordinal == null || config.getMaxFrames() != 1 || !"bmp".equals(config.getFormat())
                || !video.getFileName().toString().endsWith(".mp4")
                || !socket.toRealPath().equals(socket)
                || ((int) Files.getAttribute(socket.getParent(), "unix:mode") & 0777) != 0700
                || ((int) Files.getAttribute(socket, "unix:mode") & 0177077) != 0140000) {
            throw new IOException("Invalid local frame request or endpoint");
        }
        var source = readSource(video);
        byte[] input = source.bytes();
        byte[] sourceHash = digest(input);
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            Thread deadline = Thread.startVirtualThread(() -> {
                try {
                    Thread.sleep(90_000);
                    channel.close();
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) { /* closed on return */ }
            });
            try {
                channel.connect(UnixDomainSocketAddress.of(socket));
                var peer = channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user();
                if (!peer.equals(source.owner()) || !peer.equals(Files.getOwner(socket))
                        || !peer.equals(Files.getOwner(socket.getParent()))) {
                    throw new IOException("Unexpected frame worker identity");
                }
                var out = new DataOutputStream(Channels.newOutputStream(channel));
                out.writeInt(MAGIC);
                out.writeInt(ordinal);
                out.writeInt(input.length);
                out.write(sourceHash);
                out.write(input);
                out.flush();
                channel.shutdownOutput();
                var in = new DataInputStream(Channels.newInputStream(channel));
                return List.of(readFrame(in, ordinal, sourceHash, output));
            } finally {
                deadline.interrupt();
            }
        }
    }

    record Source(byte[] bytes, java.nio.file.attribute.UserPrincipal owner) { }

    static Source readSource(Path video) throws IOException {
        var before = Files.readAttributes(video, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.fileKey() == null || before.size() < 1 || before.size() > (64L << 20)) {
            throw new IOException("Invalid frame source");
        }
        try (var file = FileChannel.open(video, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (file.size() != before.size()) throw new IOException("Frame source size changed");
            var buffer = ByteBuffer.allocate((int) before.size());
            while (buffer.hasRemaining()) {
                if (file.read(buffer) <= 0) throw new IOException("Incomplete frame source");
            }
            if (file.read(ByteBuffer.allocate(1)) != -1) throw new IOException("Frame source grew");
            var after = Files.readAttributes(video, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.fileKey().equals(after.fileKey()) || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !before.owner().equals(after.owner())) throw new IOException("Frame source changed");
            return new Source(buffer.array(), before.owner());
        }
    }

    static ExtractedFrame readFrame(DataInputStream in, int ordinal, byte[] sourceHash, Path output) throws IOException {
        if (in.readInt() != MAGIC || in.readInt() != ordinal
                || !MessageDigest.isEqual(sourceHash, in.readNBytes(32))) {
            throw new IOException("Frame source binding mismatch");
        }
        var clock = SourceMediaTimestamp.fromPts(Long.toString(in.readLong()), in.readLong() + "/" + in.readLong());
        int length = in.readInt();
        if (!clock.isKnown() || length < 54 || length > 32 * 1024 * 1024) throw new IOException("Invalid frame bounds");
        byte[] hash = in.readNBytes(32);
        byte[] bmp = in.readNBytes(length);
        if (bmp.length != length || bmp[0] != 'B' || bmp[1] != 'M'
                || !MessageDigest.isEqual(hash, digest(bmp)) || in.read() != -1) {
            throw new IOException("Invalid frame content");
        }
        Path frame = Files.createDirectory(output).resolve("frame.bmp");
        Files.write(frame, bmp, StandardOpenOption.CREATE_NEW);
        return new ExtractedFrame(frame, clock, ordinal);
    }

    private static byte[] digest(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
