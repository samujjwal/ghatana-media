package com.ghatana.media.production.rendering;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Evidence gathered from the configured local recorder executables. */
public final class RecorderToolchainMeasurement {
    private static final int PROBE_STDOUT_BYTES = 128 * 1024;
    private static final int PROBE_STDERR_BYTES = 16 * 1024;
    private static final long MAX_EXECUTABLE_BYTES = 512L * 1024 * 1024;

    private final Path ffmpegPath;
    private final Path ffprobePath;
    private final Path workingDirectory;
    private final Map<String, String> environment;
    private final Duration timeout;

    public RecorderToolchainMeasurement(Path ffmpegPath, Path ffprobePath, Path workingDirectory,
            Map<String, String> environment, Duration timeout) {
        this.ffmpegPath = Objects.requireNonNull(ffmpegPath, "ffmpegPath");
        this.ffprobePath = Objects.requireNonNull(ffprobePath, "ffprobePath");
        this.workingDirectory = Objects.requireNonNull(workingDirectory, "workingDirectory");
        this.environment = Map.copyOf(environment);
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (!ffmpegPath.isAbsolute() || !ffprobePath.isAbsolute() || !workingDirectory.isAbsolute()
                || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("absolute tool and working directory paths and positive timeout required");
        }
    }

    public record RecorderToolObservation(String executableSha256, String buildIdentitySha256,
            String capabilityEvidenceSha256, String versionBanner) { }

    public record RecorderToolchainObservation(RecorderToolObservation ffmpeg, RecorderToolObservation ffprobe) { }

    /**
     * Uncached, bounded host observation for the recorder profile. The host must separately establish
     * the identity of independently mutable linked components and prevent executable substitution
     * through invocation before using this observation as an admission binding.
     * The profile digest is the bare lowercase 64-character SHA-256, without a type prefix.
     */
    public RecorderToolchainObservation observe(String profileConfigurationSha256,
            boolean audioRequired, boolean captionsRequired) throws IOException {
        if (profileConfigurationSha256 == null || !profileConfigurationSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("recorder profile configuration digest required");
        }
        var ffmpeg = observeRecorderTool(ffmpegPath, "ffmpeg", profileConfigurationSha256, audioRequired,
                captionsRequired, "-encoders", "-muxers", "libx264", "(?:\\S+,)?mp4", "E", "zscale");
        var ffprobe = observeRecorderTool(ffprobePath, "ffprobe", profileConfigurationSha256, audioRequired,
                captionsRequired, "-decoders", "-demuxers", "h264", "mov,mp4(?:,[^\\s]+)?", "D", null);
        return new RecorderToolchainObservation(ffmpeg, ffprobe);
    }

    private RecorderToolObservation observeRecorderTool(Path executable, String name, String profileDigest,
            boolean audioRequired, boolean captionsRequired, String codecArgument, String formatArgument,
            String videoCodec, String container, String formatFlag, String requiredVideoFilter) throws IOException {
        Path measured = executable.toRealPath();
        if (!Files.isRegularFile(measured) || !Files.isExecutable(measured)) {
            throw new IOException(name + " is not a regular executable");
        }
        String executableSha256 = sha256File(measured);
        String report = capture(measured, "-version");
        String build = buildIdentity(name, report);
        String versionBanner = report.lines().findFirst().orElseThrow();
        String codecs = capture(measured, "-hide_banner", codecArgument);
        String formats = capture(measured, "-hide_banner", formatArgument);
        List<String> capabilities = new ArrayList<>();
        capabilities.add(requiredCapability(name, codecs, "V[.A-Z]{5}", videoCodec));
        if (audioRequired) capabilities.add(requiredCapability(name, codecs, "A[.A-Z]{5}", "aac"));
        if (captionsRequired) capabilities.add(requiredCapability(name, codecs, "S[.A-Z]{5}", "mov_text"));
        capabilities.add(requiredCapability(name, formats, "[DE]*" + formatFlag + "[DE]*", container));
        if (requiredVideoFilter != null) {
            String filters = capture(measured, "-hide_banner", "-filters");
            capabilities.add(requireVideoFilter(name, filters, requiredVideoFilter));
        }
        if (!measured.equals(executable.toRealPath()) || !executableSha256.equals(sha256File(measured))) {
            throw new IOException(name + " changed during measurement");
        }
        String capabilityEvidence = digestText("{\"profileConfigurationSha256\":\"" + profileDigest
                + "\",\"requiredCapabilities\":" + jsonArray(capabilities) + "}");
        return new RecorderToolObservation(executableSha256, build, capabilityEvidence, versionBanner);
    }

    private static String buildIdentity(String tool, String report) throws IOException {
        List<String> lines = report.lines().toList();
        String prefix = tool + " version ";
        if (lines.isEmpty() || !lines.getFirst().startsWith(prefix)) {
            throw new IOException(tool + " version report is invalid");
        }
        String version = lines.getFirst().substring(prefix.length()).split("\\s+", 2)[0];
        String configuration = lines.stream().filter(line -> line.startsWith("configuration:"))
                .findFirst().map(line -> line.substring("configuration:".length()).strip()).orElse("");
        List<String> libraries = lines.stream().filter(line -> line.matches("lib[a-zA-Z0-9_]+\\s+.*"))
                .map(line -> line.strip().replaceAll("\\s+", " ")).sorted().toList();
        if (version.isBlank() || configuration.isEmpty()
                || libraries.stream().noneMatch(line -> line.startsWith("libavcodec "))
                || libraries.stream().noneMatch(line -> line.startsWith("libavformat "))) {
            throw new IOException(tool + " build report is incomplete");
        }
        return digestText("{\"configuration\":" + jsonString(configuration) + ",\"reportedLibraries\":"
                + jsonArray(libraries) + ",\"version\":" + jsonString(version) + "}");
    }

    private static String jsonString(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (ch < 0x20) out.append("\\u00").append(HexFormat.of().toHexDigits((byte) ch));
                    else out.append(ch);
                }
            }
        }
        return out.append('"').toString();
    }

    private static String requiredCapability(String tool, String listing, String flags, String identifier)
            throws IOException {
        var row = Pattern.compile("(?m)^[ \\t]*(" + flags + ")[ \\t]+(" + identifier + ")[ \\t]")
                .matcher(listing);
        if (!row.find()) throw new IOException(tool + " is missing a required recorder capability");
        return row.group(1) + " " + row.group(2);
    }

    private static String requireVideoFilter(String tool, String listing, String filter) throws IOException {
        var row = Pattern.compile("(?m)^[ \\t]*[TSC.]{2,3}[ \\t]+(" + Pattern.quote(filter)
                + ")[ \\t]+V->V(?:[ \\t].*)?$").matcher(listing);
        if (!row.find()) throw new IOException(tool + " is missing a required recorder capability");
        return row.group(1);
    }

    private static String jsonArray(List<String> values) {
        return values.stream().map(RecorderToolchainMeasurement::jsonString)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String digestText(String text) {
        return HexFormat.of().formatHex(sha256Digest().digest(text.getBytes(StandardCharsets.UTF_8)));
    }


    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static String sha256File(Path executable) throws IOException {
        MessageDigest digest = sha256Digest();
        try (var input = Files.newInputStream(executable)) {
            byte[] chunk = new byte[64 * 1024];
            long total = 0;
            for (int read; (read = input.read(chunk)) != -1;) {
                total += read;
                if (total > MAX_EXECUTABLE_BYTES) throw new IOException("executable exceeds measurement budget");
                digest.update(chunk, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String capture(Path executable, String... arguments) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(List.of(arguments));
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, workingDirectory, environment,
                timeout, PROBE_STDOUT_BYTES, PROBE_STDERR_BYTES, null, null, 0);
        if (!result.succeeded()) throw new IOException("recorder tool probe failed");
        return new String(result.stdout(), StandardCharsets.UTF_8);
    }
}
