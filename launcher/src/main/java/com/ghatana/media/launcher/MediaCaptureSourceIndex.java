package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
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
    @FunctionalInterface
    private interface Disclosure {
        boolean allowed(Scope scope, String fileSha256, boolean receiptOnly);
    }
    private final Disclosure currentDisclosure;

    private MediaCaptureSourceIndex(Map<Scope, Entry> sources, Disclosure currentDisclosure) {
        this.sources = Map.copyOf(sources);
        this.currentDisclosure = Objects.requireNonNull(currentDisclosure);
    }

    static MediaCaptureSourceIndex load(Path index, String expectedSha256,
                                        BiPredicate<Scope, String> currentDisclosure) throws IOException {
        Objects.requireNonNull(currentDisclosure);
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
        String schema = text(root, "schemaVersion");
        boolean sessionBoundOnRead = "media.capture.source-index.v3".equals(schema);
        boolean mixedIndex = sessionBoundOnRead || "media.capture.source-index.v2".equals(schema);
        if (!mixedIndex && !"media.capture.source-index.v1".equals(schema)) {
            throw new IllegalArgumentException("Unsupported capture index version");
        }
        JsonNode entries = root.get("sources");
        if (!entries.isArray() || entries.size() > MAX_FRAMES) throw new IllegalArgumentException("Invalid sources");
        Map<Scope, Entry> sources = new HashMap<>();
        int count = 0;
        for (JsonNode entry : entries) {
            var entryFields = new java.util.HashSet<>(Set.of("peerSha256", "tenant", "principal", "workspace", "purpose",
                    "source", "version", "clockEpoch", "kind", "sequenceStart", "firstCursor", "file", "fileSha256",
                    "frames", "sealed"));
            if (!sessionBoundOnRead) entryFields.add("session");
            fields(entry, entryFields);
            String peer = text(entry, "peerSha256");
            if (!peer.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid capture peer pin");
            String kind = text(entry, "kind");
            boolean mixed = kind.equals("MULTIMODAL");
            if (!kind.equals("AUDIO") && !kind.equals("VIDEO") && !(mixedIndex && mixed)) {
                throw new IllegalArgumentException("Invalid capture kind");
            }
            Scope scope = Scope.newBuilder().setTenant(text(entry, "tenant")).setPrincipal(text(entry, "principal"))
                    .setWorkspace(text(entry, "workspace"))
                    .setSession(sessionBoundOnRead ? "" : text(entry, "session"))
                    .setPurpose(text(entry, "purpose")).setSource(text(entry, "source"))
                    .setVersion(text(entry, "version")).setClockEpoch(text(entry, "clockEpoch"))
                    .setKind(Scope.Kind.valueOf(kind)).setSequenceStart(number(entry, "sequenceStart")).build();
            Path file = checkedFile(Path.of(text(entry, "file")));
            if (!file.startsWith(path.getParent()) || file.equals(path)) {
                throw new IllegalArgumentException("Capture source must be inside the indexed source directory");
            }
            String fileSha256 = text(entry, "fileSha256");
            if (!fileSha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
            long fileSize = Files.size(file);
            JsonNode frames = entry.get("frames");
            if (!frames.isArray() || frames.size() > MAX_FRAMES - count) throw new IllegalArgumentException("Invalid frames");
            count += frames.size();
            List<CaptureGrpcProvider.Segment> segments = new ArrayList<>();
            long previousEnd = 0;
            for (JsonNode frame : frames) {
                String frameKind = mixed ? text(frame, "kind") : kind;
                if (!frameKind.equals("AUDIO") && !frameKind.equals("VIDEO")) {
                    throw new IllegalArgumentException("Invalid capture frame kind");
                }
                Set<String> frameFields = new java.util.HashSet<>(Set.of("offset", "length", "sha256", "transportMillis"));
                if (mixed) frameFields.add("kind");
                if (frameKind.equals("VIDEO")) frameFields.add("video");
                fields(frame, frameFields);
                long offset = number(frame, "offset");
                int length = Math.toIntExact(number(frame, "length"));
                if (offset < previousEnd || length <= 0 || offset > fileSize - length) {
                    throw new IllegalArgumentException("Invalid capture range");
                }
                previousEnd = offset + length;
                VideoTiming timing = null;
                if (frameKind.equals("VIDEO")) {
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
            verifySegments(file, segments, fileSha256);
            var source = new CaptureGrpcProvider.Source(scope, number(entry, "firstCursor"), file, segments,
                    bool(entry, "sealed"));
            if (sources.putIfAbsent(scope, new Entry(peer, fileSha256, source)) != null) {
                throw new IllegalArgumentException("Duplicate capture source");
            }
        }
        return new MediaCaptureSourceIndex(sources, (scope, digest, receiptOnly) -> currentDisclosure.test(scope, digest));
    }

    static MediaCaptureSourceIndex load(Path index, String expectedSha256, MediaRuntime runtime,
                                        RightsConsentResolver rights, MediaSourceRightsAdministration sourceRights) throws IOException {
        return load(index, expectedSha256, runtime, rights, sourceRights, null);
    }

    static MediaCaptureSourceIndex load(Path index, String expectedSha256, MediaRuntime runtime,
                                        RightsConsentResolver rights, MediaSourceRightsAdministration sourceRights,
                                        Path ffprobe) throws IOException {
        Objects.requireNonNull(rights, "configured source rights resolver");
        Objects.requireNonNull(sourceRights, "configured source rights administration");
        var indexData = load(index, expectedSha256, (scope, digest) -> false);
        Map<Scope, MediaCapturePcmClock> clocks = new HashMap<>();
        Map<Scope, MediaCaptureVideoClock> videoClocks = new HashMap<>();
        Map<Scope, MediaCaptureContainerClock> mixedClocks = new HashMap<>();
        for (var entry : indexData.sources.entrySet()) {
            if (entry.getKey().getKind() == Scope.Kind.AUDIO) {
                clocks.put(entry.getKey(), MediaCapturePcmClock.verify(entry.getValue().source(), entry.getValue().fileSha256()));
            } else if (entry.getKey().getKind() == Scope.Kind.MULTIMODAL && ffprobe != null) {
                mixedClocks.put(entry.getKey(), MediaCaptureContainerClock.verify(
                        entry.getValue().source(), entry.getValue().fileSha256(), ffprobe));
            } else if (entry.getKey().getKind() == Scope.Kind.VIDEO && ffprobe != null) {
                videoClocks.put(entry.getKey(), MediaCaptureVideoClock.verify(
                        entry.getValue().source(), entry.getValue().fileSha256(), ffprobe));
            }
        }
        return new MediaCaptureSourceIndex(indexData.sources, (scope, fileSha256, receiptOnly) -> {
            Scope indexedScope = indexData.indexedScope(scope);
            var clock = clocks.get(indexedScope);
            var videoClock = videoClocks.get(indexedScope);
            var mixedClock = mixedClocks.get(indexedScope);
            if (clock == null && videoClock == null && mixedClock == null || !sourceRights.ready()) return false;
            var session = runtime.stream(scope.getTenant(), scope.getPrincipal(), scope.getSession()).orElse(null);
            if (!(session != null && MediaGrpcCapture.configuredSession(session)
                    && MediaGrpcCapture.matchesVersion(session, scope.getVersion())
                    && scope.getKind().name().equals(session.streamKind().name())
                    && scope.getSequenceStart() == session.sequenceStart()
                    && scope.getSource().equals(session.sourceRef())
                    && scope.getClockEpoch().equals(session.clockDomainRef())
                    && scope.getPurpose().equals(session.metadata().get("governance.purpose"))
                    && runtime.streamWorkspaceId(scope.getTenant(), scope.getPrincipal(), scope.getSession())
                            .filter(scope.getWorkspace()::equals).isPresent()
                    && (receiptOnly ? runtime.terminalReceiptDisclosureAllowed(session)
                                    : runtime.captureSourceConsentAllowed(session)))) return false;
            var artifact = runtime.artifact(scope.getTenant(), scope.getPrincipal(),
                    new MediaArtifactVersionReference(scope.getSource(), scope.getVersion())).orElse(null);
            if (artifact == null || !fileSha256.equals(artifact.sha256())) return false;
            var metadata = artifact.metadata();
            if (metadata == null || !"DEV_ONLY".equals(metadata.get("scope"))) return false;
            var record = sourceRights.record(scope.getTenant(), scope.getSource(), scope.getVersion()).orElse(null);
            if (record == null) return false;
            // Recorded PCM has no procedural master schema. Its native clock is still verified
            // from the sealed bytes, and its evidence must match the current source-holder grant.
            boolean proceduralMaster = MediaDevMasterRuntime.SCHEMA_MASTER.equals(metadata.get("masterSchema"))
                    && MediaDevMasterRuntime.KIND_WAV.equals(metadata.get("kind"));
            boolean recordedPcm = record.sourceKind() == MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING;
            if (clock != null && ((recordedPcm ? !clock.evidenceRef().equals(metadata.get("sourceClockEvidenceRef")) : !proceduralMaster)
                    || !clock.clockId().equals(metadata.get("sourceClockId"))
                    || !exactLong(metadata.get("sourceClockTicksPerSecond"), MediaDevSourceClockEvidence.PCM_RATE_HZ)
                    || !exactLong(metadata.get("sourceDurationTicks"), clock.durationTicks()))) return false;
            if (videoClock != null && (!videoClock.clockId().equals(metadata.get("sourceClockId"))
                    || !exactLong(metadata.get("sourceClockTimebaseNumerator"), videoClock.numerator())
                    || !exactLong(metadata.get("sourceClockTimebaseDenominator"), videoClock.denominator())
                    || !exactLong(metadata.get("sourceDurationTicks"), videoClock.durationTicks())
                    || !videoClock.evidenceRef().equals(metadata.get("sourceClockEvidenceRef")))) return false;
            if (mixedClock != null && (!mixedClock.clockId().equals(metadata.get("sourceClockId"))
                    || !exactLong(metadata.get("sourceClockTimebaseNumerator"), 1)
                    || !exactLong(metadata.get("sourceClockTimebaseDenominator"), MediaDevGroundedClock.MICROS_PER_SECOND)
                    || !exactLong(metadata.get("sourceDurationTicks"), mixedClock.durationMicros())
                    || !mixedClock.evidenceRef().equals(metadata.get("sourceClockEvidenceRef")))) return false;
            Object clockRef = metadata.get("sourceClockEvidenceRef");
            if (!(clockRef instanceof String ref) || !ref.matches("sha256:[a-f0-9]{64}")
                    || !ref.equals(metadata.get("sourceClockMappingEvidenceRef"))) return false;
            boolean matches = !record.revoked() && !record.expiredAt(java.time.Instant.now())
                    && record.tenantId().equals(scope.getTenant()) && record.artifactId().equals(scope.getSource())
                    && record.sourceVersion().equals(scope.getVersion()) && record.sourceSha256().equals(fileSha256)
                    && record.principalId().equals(scope.getPrincipal()) && record.sourceOwnerId().equals(scope.getPrincipal())
                    && record.sourceWorkspaceId().equals(scope.getWorkspace())
                    && sourceConsentMatches(record, session) && ref.equals(record.sourceClockEvidenceRef())
                    && record.allowedOperationPurposePairs().contains(new MediaSourceRightsAdministration.OperationPurposePair(
                            "stream:" + scope.getKind().name(), scope.getPurpose()))
                    && (mixedClock == null || List.of("AUDIO", "VIDEO").stream().allMatch(kind ->
                            record.allowedOperationPurposePairs().contains(
                                    new MediaSourceRightsAdministration.OperationPurposePair("stream:" + kind, scope.getPurpose()))))
                    && record.allowedRegions().contains("local")
                    && record.allowedProviderRetentions().contains(ProviderDataRetention.NONE);
            var rightsRequest = new ResolutionRequest(scope.getTenant(), artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(),
                    com.ghatana.media.runtime.MediaRightsConsentContracts.Scope.PROCESSING,
                    scope.getPurpose());
            if (!matches || !rights.resolve(rightsRequest).admitted()) return false;
            // Rights resolution may block while a consent or source grant is revoked.
            // Recheck both authorities and the exact session after that boundary.
            if (!(receiptOnly ? runtime.terminalReceiptDisclosureAllowed(session)
                              : runtime.captureSourceConsentAllowed(session))) return false;
            // Consent readback may itself block while the separate rights attestation is revoked.
            if (!rights.resolve(rightsRequest).admitted()) return false;
            return sourceRights.ready() && !record.expiredAt(java.time.Instant.now())
                    && sourceRights.record(scope.getTenant(), scope.getSource(), scope.getVersion())
                            .filter(record::equals).isPresent()
                    && runtime.stream(scope.getTenant(), scope.getPrincipal(), scope.getSession())
                            .filter(session::equals).isPresent();
        });
    }

    private static boolean sourceConsentMatches(MediaSourceRightsAdministration.SourceRecord record,
            com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession session) {
        if (record.sourceKind() == MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN) {
            return record.humanConsentDisposition()
                    == MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                    && record.consentDecisionId().isEmpty();
        }
        // The current session consent is independently checked for each disclosure.
        // A source holder's recording grant must bind that same consent identity.
        return record.sourceKind() == MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING
                && record.humanConsentDisposition() == MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                && !record.consentDecisionId().isBlank()
                && record.consentDecisionId().equals(session.metadata().get("governance.consentId"));
    }

    private static boolean exactLong(Object value, long expected) {
        if (!(value instanceof Number number)) return false;
        try { return new java.math.BigDecimal(number.toString()).longValueExact() == expected; }
        catch (NumberFormatException | ArithmeticException invalid) { return false; }
    }

    /** V3 pins the source and peer before a session exists. Only the session ID is supplied at read
     * time, and currentDisclosure resolves that exact session through the canonical owner. Legacy
     * indexes keep their exact session binding and never use this fallback. */
    private Scope indexedScope(Scope requested) {
        if (requested == null) return null;
        if (sources.containsKey(requested)) return requested;
        if (!requested.getSession().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) return null;
        Scope sourceScope = requested.toBuilder().clearSession().build();
        return sources.containsKey(sourceScope) ? sourceScope : null;
    }

    @Override public CaptureGrpcProvider.Access resolve(X509Certificate peer, Scope requested) {
        return resolve(peer, requested, false);
    }

    @Override public CaptureGrpcProvider.Access resolveReceipt(X509Certificate peer, Scope requested) {
        return resolve(peer, requested, true);
    }

    private CaptureGrpcProvider.Access resolve(X509Certificate peer, Scope requested, boolean receiptOnly) {
        Scope indexed = indexedScope(requested);
        Entry entry = indexed == null ? null : sources.get(indexed);
        if (requested == null || requested.getSession().isBlank()) {
            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
        }
        if (entry == null || peer == null || !entry.peerSha256().equals(fingerprint(peer))) {
            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
        }
        try {
            if (!currentDisclosure.allowed(requested, entry.fileSha256(), receiptOnly)) {
                return new CaptureGrpcProvider.Access(Decision.Status.REVOKED, null);
            }
        } catch (RuntimeException unavailable) {
            return new CaptureGrpcProvider.Access(Decision.Status.UNKNOWN, null);
        }
        var source = entry.source();
        if (!indexed.equals(requested)) {
            source = new CaptureGrpcProvider.Source(requested, source.firstCursor(), source.file(), source.frames(), source.sealed());
        }
        return new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source);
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

    /** Bind each frame to the same byte stream that establishes the complete source digest. */
    private static void verifySegments(Path path, List<CaptureGrpcProvider.Segment> segments, String expectedFileSha256)
            throws IOException {
        try (var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var whole = MessageDigest.getInstance("SHA-256");
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long offset = 0;
            for (var segment : segments) {
                while (offset < segment.offset()) {
                    int read = file.read(buffer, 0, (int) Math.min(buffer.length, segment.offset() - offset));
                    if (read <= 0) throw new IOException("Capture source range is incomplete");
                    whole.update(buffer, 0, read);
                    offset += read;
                }
                digest.reset();
                int remaining = segment.length();
                while (remaining > 0) {
                    int read = file.read(buffer, 0, Math.min(buffer.length, remaining));
                    if (read <= 0) throw new IOException("Capture source range is incomplete");
                    digest.update(buffer, 0, read);
                    whole.update(buffer, 0, read);
                    offset += read;
                    remaining -= read;
                }
                if (!MessageDigest.isEqual(HexFormat.of().parseHex(segment.sha256()), digest.digest())) {
                    throw new SecurityException("Capture frame does not match the pinned source bytes");
                }
            }
            for (int read; (read = file.read(buffer)) != -1;) whole.update(buffer, 0, read);
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(expectedFileSha256), whole.digest())) {
                throw new SecurityException("Capture source does not match the pinned artifact digest");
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
