package com.ghatana.media.production.rendering;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;

/**
 * Host proof for an owner-pinned pair of self-contained Linux executables.
 * The host administrator and the owner who reviewed the pinned build are trusted.
 */
public final class ProtectedRecorderToolchain {
    private static final Set<String> LOCAL_FILE_SYSTEMS = Set.of(
            "ext2", "ext3", "ext4", "xfs", "btrfs", "overlay", "squashfs", "erofs", "tmpfs");
    private static final int UNSAFE_MODE = 06022;

    private final Path ffmpeg;
    private final Path ffprobe;

    private ProtectedRecorderToolchain(Path ffmpeg, Path ffprobe) {
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
    }

    public static ProtectedRecorderToolchain prove(Path ffmpeg, Path ffprobe, String ffmpegSha256,
            String ffprobeSha256) throws IOException {
        if (!"Linux".equals(System.getProperty("os.name"))) {
            throw new IOException("protected recorder toolchains require a Linux host");
        }
        return new ProtectedRecorderToolchain(proveExecutable(ffmpeg, ffmpegSha256),
                proveExecutable(ffprobe, ffprobeSha256));
    }

    public Path ffmpeg() { return ffmpeg; }

    public Path ffprobe() { return ffprobe; }

    private static Path proveExecutable(Path executable, String expectedSha256) throws IOException {
        if (expectedSha256 == null || !expectedSha256.matches("[0-9a-f]{64}")) {
            throw new IOException("an owner-bound recorder executable digest is required");
        }
        if (executable == null || executable.getFileSystem() != FileSystems.getDefault()
                || !executable.isAbsolute() || !executable.equals(executable.normalize()) || executable.getNameCount() == 0) {
            throw new IOException("recorder executable path must be absolute and normalized");
        }
        Path component = executable.getRoot();
        requireProtected(component, true);
        for (Path name : executable) {
            component = component.resolve(name);
            requireProtected(component, !component.equals(executable));
        }
        if (!Files.isExecutable(executable) || !expectedSha256.equals(RecorderToolchainMeasurement.sha256File(executable))) {
            throw new IOException("recorder executable does not match its owner-bound digest");
        }
        requireStaticElf(executable);
        return executable;
    }

    private static void requireProtected(Path path, boolean directory) throws IOException {
        var attrs = Files.readAttributes(path, "unix:uid,mode,isDirectory,isRegularFile", LinkOption.NOFOLLOW_LINKS);
        if (!Boolean.TRUE.equals(attrs.get(directory ? "isDirectory" : "isRegularFile"))
                || !Integer.valueOf(0).equals(attrs.get("uid"))
                || (((int) attrs.get("mode")) & UNSAFE_MODE) != 0
                || Files.isWritable(path)
                || !LOCAL_FILE_SYSTEMS.contains(Files.getFileStore(path).type())) {
            throw new IOException("recorder executable path is outside protected local storage");
        }
    }

    /** Rejects interpreted, dynamically linked, and unsupported executable layouts before starting a tool. */
    static void requireStaticElf(Path executable) throws IOException {
        try (var channel = FileChannel.open(executable)) {
            ByteBuffer header = readExact(channel, 0, 64);
            if (header.getInt(0) != 0x7f454c46 || header.get(6) != 1) {
                throw new IOException("recorder executable must be ELF");
            }
            boolean is64 = switch (header.get(4)) {
                case 1 -> false;
                case 2 -> true;
                default -> throw new IOException("recorder executable has an unsupported ELF class");
            };
            header.order(switch (header.get(5)) {
                case 1 -> ByteOrder.LITTLE_ENDIAN;
                case 2 -> ByteOrder.BIG_ENDIAN;
                default -> throw new IOException("recorder executable has an unsupported ELF byte order");
            });
            long tableOffset = is64 ? header.getLong(32) : Integer.toUnsignedLong(header.getInt(28));
            int headerSize = Short.toUnsignedInt(header.getShort(is64 ? 52 : 40));
            int entrySize = Short.toUnsignedInt(header.getShort(is64 ? 54 : 42));
            int entryCount = Short.toUnsignedInt(header.getShort(is64 ? 56 : 44));
            if (header.getShort(16) != 2 || header.getInt(20) != 1
                    || headerSize != (is64 ? 64 : 52) || entrySize != (is64 ? 56 : 32)
                    || entryCount == 0 || entryCount > 256 || tableOffset < headerSize
                    || tableOffset > channel.size() - (long) entrySize * entryCount) {
                throw new IOException("recorder executable has an unsupported ELF program header");
            }
            ByteBuffer entries = readExact(channel, tableOffset, entrySize * entryCount).order(header.order());
            boolean executableLoad = false;
            for (int index = 0; index < entryCount; index++) {
                int offset = index * entrySize;
                int type = entries.getInt(offset);
                if (type == 2 || type == 3) { // PT_DYNAMIC, PT_INTERP
                    throw new IOException("recorder executable requires independently loaded components");
                }
                int flags = entries.getInt(offset + (is64 ? 4 : 24));
                executableLoad |= type == 1 && (flags & 1) != 0; // PT_LOAD, PF_X
            }
            if (!executableLoad) throw new IOException("recorder executable has no executable load segment");
        }
    }

    private static ByteBuffer readExact(FileChannel channel, long offset, int size) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) {
            if (channel.read(bytes, offset + bytes.position()) <= 0) throw new IOException("truncated recorder ELF");
        }
        return bytes.flip();
    }
}
