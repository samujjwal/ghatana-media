package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Adapts a deployment-owned source frame index to the existing capture service.
 * The index pins a peer, source bytes and native clock. It grants no rights.
 * Current session ownership, workspace, consent and disclosure are checked against Media on every read.
 */
final class MediaCaptureSourceIndex implements CaptureGrpcProvider.Authority {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private static final int MAX_INDEX_BYTES = 32 * 1024 * 1024;
    private static final int MAX_FRAMES = 100_000;
    private record Entry(String peerSha256, String fileSha256, CaptureGrpcProvider.Source source) { }
    private final Map<Scope, Entry> sources;
    private final BiPredicate<Scope, String> currentDisclosure;

    private MediaCaptureSourceIndex(Map<Scope, Entry> sources, BiPredicate<Scope, String> currentDisclosure) {
        this.sources = Map.copyOf(sources);
        this.currentDisclosure = Objects.requireNonNull(currentDisclosure);
    }

    static MediaCaptureSourceIndex load(Path index, String expectedSha256,
                                        BiPredicate<Scope, String> currentDisclosure) throws IOException {
        if (expectedSha256 == null || !expectedSha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("A deployment-pinned capture index digest is required");
        }
        Path path = checkedFile(index);
        long size = Files.size(path);
        if (size <= 0 || size > MAX_INDEX_BYTES) throw new IllegalArgumentException("Invalid capture index size");
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length != size) throw new IOException("Capture index changed while reading");
        try {
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(expectedSha256),
                    MessageDigest.getInstance("SHA-256").digest(bytes))) {
                throw new SecurityException("Capture index digest does not match deployment configuration");
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        JsonNode root = JSON.readTree(bytes);
        fields(root, Set.of("schemaVersion", "sources"));
        if (!"media.capture.source-index.v1".equals(text(root, "schemaVersion"))) {
            throw new IllegalArgumentException("Unsupported capture index version");
        }
        JsonNode entries = root.get("sources");
        if (!entries.isArray() || entries.size() > MAX_FRAMES) throw new IllegalArgumentException("Invalid sources");
        Map<Scope, Entry> sources = new HashMap<>();
        int count = 0;
        for (JsonNode entry : entries) {
            fields(entry, Set.of("peerSha256", "tenant", "principal", "workspace", "session", "purpose",
                    "source", "version", "clockEpoch", "kind", "sequenceStart", "firstCursor", "file", "fileSha256",
                    "frames", "sealed"));
            String peer = text(entry, "peerSha256");
            if (!peer.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid capture peer pin");
            String kind = text(entry, "kind");
            if (!kind.equals("AUDIO") && !kind.equals("VIDEO")) throw new IllegalArgumentException("Invalid capture kind");
            Scope scope = Scope.newBuilder().setTenant(text(entry, "tenant")).setPrincipal(text(entry, "principal"))
                    .setWorkspace(text(entry, "workspace")).setSession(text(entry, "session"))
                    .setPurpose(text(entry, "purpose")).setSource(text(entry, "source"))
                    .setVersion(text(entry, "version")).setClockEpoch(text(entry, "clockEpoch"))
                    .setKind(Scope.Kind.valueOf(kind)).setSequenceStart(number(entry, "sequenceStart")).build();
            Path file = checkedFile(Path.of(text(entry, "file")));
            if (!file.startsWith(path.getParent()) || file.equals(path)) {
                throw new IllegalArgumentException("Capture source must be inside the indexed source directory");
            }
            String fileSha256 = text(entry, "fileSha256");
            if (!fileSha256.matches("[a-f0-9]{64}") || !fileSha256.equals(fileDigest(file))) {
                throw new SecurityException("Capture source does not match the pinned artifact digest");
            }
            long fileSize = Files.size(file);
            JsonNode frames = entry.get("frames");
            if (!frames.isArray() || frames.size() > MAX_FRAMES - count) throw new IllegalArgumentException("Invalid frames");
            count += frames.size();
            List<CaptureGrpcProvider.Segment> segments = new ArrayList<>();
            long previousEnd = 0;
            for (JsonNode frame : frames) {
                fields(frame, kind.equals("VIDEO")
                        ? Set.of("offset", "length", "sha256", "transportMillis", "video")
                        : Set.of("offset", "length", "sha256", "transportMillis"));
                long offset = number(frame, "offset");
                int length = Math.toIntExact(number(frame, "length"));
                if (offset < previousEnd || length <= 0 || offset > fileSize - length) {
                    throw new IllegalArgumentException("Invalid capture range");
                }
                previousEnd = offset + length;
                VideoTiming timing = null;
                if (kind.equals("VIDEO")) {
                    JsonNode video = frame.get("video");
                    fields(video, Set.of("ticks", "numerator", "denominator", "keyFrame"));
                    timing = VideoTiming.newBuilder().setTicks(number(video, "ticks"))
                            .setNumerator(number(video, "numerator"))
                            .setDenominator(number(video, "denominator"))
                            .setKeyFrame(bool(video, "keyFrame")).build();
                }
                segments.add(new CaptureGrpcProvider.Segment(offset, length, text(frame, "sha256"),
                        number(frame, "transportMillis"), timing));
            }
            verifySegments(file, segments);
            var source = new CaptureGrpcProvider.Source(scope, number(entry, "firstCursor"), file, segments,
                    bool(entry, "sealed"));
            if (sources.putIfAbsent(scope, new Entry(peer, fileSha256, source)) != null) {
                throw new IllegalArgumentException("Duplicate capture source");
            }
        }
        return new MediaCaptureSourceIndex(sources, currentDisclosure);
    }

    static MediaCaptureSourceIndex load(Path index, String expectedSha256, MediaRuntime runtime,
                                        RightsConsentResolver rights) throws IOException {
        Objects.requireNonNull(rights, "configured source rights resolver");
        return load(index, expectedSha256, (scope, fileSha256) -> {
            var session = runtime.stream(scope.getTenant(), scope.getPrincipal(), scope.getSession()).orElse(null);
            if (!(session != null && MediaGrpcCapture.configuredSession(session)
                    && MediaGrpcCapture.matchesVersion(session, scope.getVersion())
                    && scope.getSource().equals(session.sourceRef())
                    && scope.getClockEpoch().equals(session.clockDomainRef())
                    && scope.getPurpose().equals(session.metadata().get("governance.purpose"))
                    && runtime.streamWorkspaceId(scope.getTenant(), scope.getPrincipal(), scope.getSession())
                            .filter(scope.getWorkspace()::equals).isPresent()
                    && runtime.captureSourceConsentAllowed(session))) return false;
            var artifact = runtime.artifact(scope.getTenant(), scope.getPrincipal(),
                    new MediaArtifactVersionReference(scope.getSource(), scope.getVersion())).orElse(null);
            return artifact != null && fileSha256.equals(artifact.sha256())
                    && rights.resolve(new ResolutionRequest(scope.getTenant(), artifact.artifactId(),
                            artifact.versionId(), artifact.sha256(),
                            com.ghatana.media.runtime.MediaRightsConsentContracts.Scope.PROCESSING,
                            scope.getPurpose())).admitted();
        });
    }

    @Override public CaptureGrpcProvider.Access resolve(X509Certificate peer, Scope requested) {
        Entry entry = sources.get(requested);
        if (entry == null || peer == null || !entry.peerSha256().equals(fingerprint(peer))) {
            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
        }
        try {
            if (!currentDisclosure.test(requested, entry.fileSha256())) {
                return new CaptureGrpcProvider.Access(Decision.Status.REVOKED, null);
            }
        } catch (RuntimeException unavailable) {
            return new CaptureGrpcProvider.Access(Decision.Status.UNKNOWN, null);
        }
        return new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, entry.source());
    }

    private static String fingerprint(X509Certificate peer) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(peer.getEncoded()));
        } catch (CertificateEncodingException | NoSuchAlgorithmException invalid) {
            throw new IllegalStateException("Cannot verify capture peer", invalid);
        }
    }

    private static Path checkedFile(Path path) throws IOException {
        if (!path.isAbsolute() || !path.normalize().equals(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !path.toRealPath().equals(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("Capture index and source must be absolute regular files without symlinks");
        }
        return path;
    }

    private static String fileDigest(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[64 * 1024];
                for (int size; (size = stream.read(buffer)) != -1;) digest.update(buffer, 0, size);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Check the indexed byte ranges at installation; the provider also rechecks each range on disclosure. */
    private static void verifySegments(Path path, List<CaptureGrpcProvider.Segment> segments) throws IOException {
        try (var file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var digest = MessageDigest.getInstance("SHA-256");
            var buffer = ByteBuffer.allocate(64 * 1024);
            for (var segment : segments) {
                digest.reset();
                long offset = segment.offset();
                int remaining = segment.length();
                while (remaining > 0) {
                    buffer.clear().limit(Math.min(buffer.capacity(), remaining));
                    int read = file.read(buffer, offset);
                    if (read <= 0) throw new IOException("Capture source range is incomplete");
                    digest.update(buffer.array(), 0, read);
                    offset += read;
                    remaining -= read;
                }
                if (!MessageDigest.isEqual(HexFormat.of().parseHex(segment.sha256()), digest.digest())) {
                    throw new SecurityException("Capture frame does not match the pinned source bytes");
                }
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void fields(JsonNode node, Set<String> expected) {
        if (node == null || !node.isObject() || node.size() != expected.size()) {
            throw new IllegalArgumentException("Invalid capture index fields");
        }
        for (String field : expected) if (!node.has(field)) throw new IllegalArgumentException("Missing capture index field");
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (!value.isString()) throw new IllegalArgumentException("Invalid capture index text");
        String result = value.asString();
        if (result.isBlank() || !result.equals(result.strip()) || result.length() > 4096
                || result.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid capture index text");
        return result;
    }

    private static long number(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw new IllegalArgumentException("Invalid capture index number");
        return value.asLong();
    }

    private static boolean bool(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (!value.isBoolean()) throw new IllegalArgumentException("Invalid capture index flag");
        return value.asBoolean();
    }
}
