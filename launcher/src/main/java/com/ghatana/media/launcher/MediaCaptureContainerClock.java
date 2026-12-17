package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Scope;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies an interleaved, presentation-ordered AV container against its native packets.
 * The clock and evidence are shared by both modalities and bound to the exact container bytes.
 * A source-owner grant must independently authorize the resulting evidence before disclosure.
 */
record MediaCaptureContainerClock(String clockId, String evidenceRef, long durationMicros) {
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static MediaCaptureContainerClock verify(CaptureGrpcProvider.Source source, String sha256, Path ffprobe)
            throws IOException {
        if (source.scope().getKind() != Scope.Kind.MULTIMODAL || !source.sealed() || source.frames().isEmpty()
                || ffprobe == null || !ffprobe.isAbsolute() || !Files.isRegularFile(ffprobe)
                || !Files.isExecutable(ffprobe)) {
            throw new IllegalArgumentException("A sealed AV source and configured FFprobe are required");
        }
        Path snapshot = Files.createTempFile("media-capture-av-clock-", ".mp4");
        try {
            try (var input = Files.newInputStream(source.file(), LinkOption.NOFOLLOW_LINKS);
                 var output = Files.newOutputStream(snapshot)) {
                var digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[64 * 1024];
                long size = 0;
                for (int n; (n = input.read(buffer)) != -1;) {
                    size = Math.addExact(size, n);
                    if (size > MAX_BYTES) throw new IllegalArgumentException("AV source exceeds the clock limit");
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                }
                if (!MessageDigest.isEqual(digest.digest(), HexFormat.of().parseHex(sha256))) {
                    throw new SecurityException("AV clock source digest differs");
                }
            }
            byte[] description = MediaCaptureVideoClock.probe(ffprobe, snapshot, List.of("-show_entries",
                    "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate"),
                    256 * 1024);
            var clock = MediaDevGroundedClock.parse(description, sha256);
            if (!clock.audio().present() || !clock.video().present() || clock.containerStartMicros() != 0
                    || clock.audio().startMicros() < 0 || clock.video().startMicros() < 0
                    || !clock.clockId().equals(source.scope().getClockEpoch())) {
                throw new IllegalArgumentException("AV source does not bind the shared container clock");
            }
            byte[] packets = MediaCaptureVideoClock.probe(ffprobe, snapshot, List.of("-show_packets", "-show_entries",
                    "packet=stream_index,pts,pos,size,flags"), 16 * 1024 * 1024);
            JsonNode rows = JSON.readTree(packets).path("packets");
            if (!rows.isArray() || rows.size() != source.frames().size()) {
                throw new IllegalArgumentException("AV index does not cover every native packet");
            }
            var observations = new ArrayList<Map<String, Object>>(rows.size());
            BigInteger previousTime = null, previousDen = null;
            long previousOffset = -1;
            boolean audioSeen = false, videoSeen = false;
            try (var file = new java.io.RandomAccessFile(snapshot.toFile(), "r")) {
                for (int i = 0; i < rows.size(); i++) {
                    JsonNode packet = rows.get(i);
                    var segment = source.frames().get(i);
                    long streamIndex = number(packet.path("stream_index"));
                    boolean video = streamIndex == clock.video().index();
                    if (!video && streamIndex != clock.audio().index()) {
                        throw new IllegalArgumentException("Unexpected AV source stream");
                    }
                    audioSeen |= !video;
                    videoSeen |= video;
                    var stream = video ? clock.video() : clock.audio();
                    long pts = number(packet.path("pts")), offset = number(packet.path("pos")),
                            size = number(packet.path("size"));
                    boolean key = packet.path("flags").asString("").contains("K");
                    BigInteger time = BigInteger.valueOf(pts).multiply(BigInteger.valueOf(stream.timebaseNum()));
                    BigInteger den = BigInteger.valueOf(stream.timebaseDen());
                    long millis = time.multiply(BigInteger.valueOf(1000)).divide(den).longValueExact();
                    var timing = segment.video();
                    if (pts < 0 || offset <= previousOffset || offset != segment.offset() || size != segment.length()
                            || previousTime != null && time.multiply(previousDen).compareTo(previousTime.multiply(den)) < 0
                            || millis != segment.transportMillis() || video != (timing != null)
                            || video && (timing.getTicks() != pts || timing.getNumerator() != stream.timebaseNum()
                            || timing.getDenominator() != stream.timebaseDen() || timing.getKeyFrame() != key)) {
                        throw new IllegalArgumentException("AV packet differs from the native source timeline");
                    }
                    byte[] bytes = new byte[segment.length()];
                    file.seek(offset);
                    file.readFully(bytes);
                    if (!segment.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                        throw new SecurityException("AV packet digest differs");
                    }
                    observations.add(Map.of("kind", video ? "VIDEO" : "AUDIO", "stream", streamIndex,
                            "pts", pts, "numerator", stream.timebaseNum(), "denominator", stream.timebaseDen(),
                            "offset", offset, "size", size, "key", key, "sha256", segment.sha256()));
                    previousTime = time;
                    previousDen = den;
                    previousOffset = offset;
                }
            }
            if (!audioSeen || !videoSeen) throw new IllegalArgumentException("Both native AV streams are required");
            String evidence = "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(MediaDevSourceClockEvidence.canonicalJson(
                    Map.of("schema", "media.capture.container-clock.v1", "sourceSha256", sha256,
                            "clockId", clock.clockId(), "durationMicros", clock.containerDurationMicros(),
                            "packets", observations)));
            return new MediaCaptureContainerClock(clock.clockId(), evidence, clock.containerDurationMicros());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }

    private static long number(JsonNode value) {
        try { return Long.parseLong(value.asString()); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("Native AV packet timing is missing", invalid); }
    }
}
