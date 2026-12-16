package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureClockMapping;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureInterval;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureUploadReservation;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CompletedCaptureAttempt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.EncodedCaptureOutput;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaTimebase;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

final class MediaRecorderCaptureFixture {
    private static final String PROVIDER = "com.ghatana.media.provider.aws.";
    private static final String RESERVATIONS = PROVIDER + "PostgresqlMediaCaptureUploadReservations";
    private static final String FINALIZER = PROVIDER + "PostgresqlMediaCaptureFinalizer";
    private static final String CAPTURE_PURPOSE = "fixture-capture-purpose";
    private static final int FRAMES_PER_SECOND = 30;
    private static final int FRAME_COUNT = 300;

    private MediaRecorderCaptureFixture() { }

    static CaptureFinalizationReceipt finalizeVideo(
            MediaArtifactStore artifacts, AuthenticatedPrincipal actor, Path input) throws Exception {
        byte[] bytes = Files.readAllBytes(input);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var output = new EncodedCaptureOutput("fixture-recorder-h264", "1", "mp4", "h264",
                bytes.length, digest, readVerifiedClock(input));
        var attempt = new CompletedCaptureAttempt(
                new CaptureAttemptIdentity(actor.tenantId(), "fixture-capture-run", "fixture-video-source", "attempt-1"),
                actor.principalId(), "fixture-capture-session", "fixture-capture-fence", "fixture-capture-adapter",
                "fixture-video-source-v1", CAPTURE_PURPOSE, List.of("fixture-source-rights"), output);
        var upload = new UploadRequest(actor.tenantId(), actor.principalId(), "registered-video.mp4", "video/mp4",
                bytes.length, digest, "INTERNAL", Duration.ofHours(1), Map.of("purpose", CAPTURE_PURPOSE));
        var reservation = new CaptureUploadReservation(attempt, "fixture-capture-upload", upload);

        // The launcher intentionally loads this provider at runtime; the fixture enters its private owner boundary.
        Class<?> reservations = Class.forName(RESERVATIONS);
        Class<?> finalizer = Class.forName(FINALIZER);
        Class<?> permission = Class.forName(FINALIZER + "$CurrentCaptureRights");
        try (var store = (AutoCloseable) reservations.getConstructor().newInstance()) {
            var construct = finalizer.getDeclaredConstructor(reservations, MediaArtifactStore.class, permission);
            construct.setAccessible(true);
            Object policy = Proxy.newProxyInstance(permission.getClassLoader(), new Class<?>[]{permission},
                    (proxy, method, arguments) -> method.getName().equals("admits") && attempt.equals(arguments[0]));
            Object owner = construct.newInstance(store, artifacts, policy);
            var finalize = finalizer.getDeclaredMethod("finalizeCapture", CaptureUploadReservation.class, byte[].class);
            finalize.setAccessible(true);
            var receipt = readOptional(finalize.invoke(owner, reservation, bytes)).orElseThrow();
            assertThat(receipt.attempt()).isEqualTo(attempt);
            var artifact = artifacts.artifact(actor.tenantId(), receipt.exactArtifactVersionRef()).orElseThrow();
            assertThat(artifact.sha256()).isEqualTo(digest);
            assertThat(artifact.sizeBytes()).isEqualTo(bytes.length);
            return receipt;
        }
    }

    static MediaCanonicalRecorderRenderPlanResolver.CurrentCaptureReceiptReader readCurrent(
            CaptureFinalizationReceipt expected, AuthenticatedPrincipal actor, String purpose) {
        return (attempt, receiptRef, artifact, reader, renderPurpose) -> {
            if (!sameOwner(actor, reader) || !purpose.equals(renderPurpose)
                    || !expected.attempt().attemptIdentity().equals(attempt) || !expected.receiptRef().equals(receiptRef)
                    || !expected.exactArtifactVersionRef().equals(artifact)) {
                return Optional.empty();
            }
            try {
                Class<?> reservations = Class.forName(RESERVATIONS);
                Class<?> permission = Class.forName(RESERVATIONS + "$CurrentCaptureReaderRights");
                Object policy = Proxy.newProxyInstance(permission.getClassLoader(), new Class<?>[]{permission},
                        (proxy, method, arguments) -> method.getName().equals("admits")
                                && sameOwner(actor, (AuthenticatedPrincipal) arguments[0])
                                && purpose.equals(arguments[1]) && expected.equals(arguments[2]));
                try (var store = (AutoCloseable) reservations.getConstructor().newInstance()) {
                    return readOptional(reservations.getMethod("findFinalReceipt", CaptureAttemptIdentity.class,
                            String.class, MediaArtifactVersionReference.class, AuthenticatedPrincipal.class,
                            String.class, permission).invoke(store, attempt, receiptRef, artifact, reader, renderPurpose, policy));
                }
            } catch (InvocationTargetException error) {
                throw new IllegalStateException("Capture receipt owner lookup failed", error.getCause());
            } catch (Exception error) {
                throw new IllegalStateException("Capture receipt fixture is unavailable", error);
            }
        };
    }

    private static Optional<CaptureFinalizationReceipt> readOptional(Object result) {
        return ((Optional<?>) result).map(CaptureFinalizationReceipt.class::cast);
    }

    private static boolean sameOwner(AuthenticatedPrincipal expected, AuthenticatedPrincipal actual) {
        return expected.tenantId().equals(actual.tenantId()) && expected.principalId().equals(actual.principalId());
    }

    private static CaptureClockMapping readVerifiedClock(Path input) throws Exception {
        Path output = input.resolveSibling("capture-ffprobe.json");
        Path log = input.resolveSibling("capture-ffprobe.log");
        String ffprobe = System.getenv(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        Process process = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", "v:0", "-show_frames",
                "-show_streams", "-show_format", "-of", "json", input.toString())
                .redirectOutput(output.toFile()).redirectError(log.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }

        var probe = JsonMapper.builder().build().readTree(Files.readString(output));
        assertThat(probe.path("format").path("format_name").asString()).contains("mp4");
        assertThat(probe.path("streams").size()).isEqualTo(1);
        var stream = probe.path("streams").get(0);
        assertThat(stream.path("codec_name").asString()).isEqualTo("h264");
        for (String field : List.of("color_space", "color_transfer", "color_primaries")) {
            assertThat(stream.path(field).asString("")).as(field).isEqualTo("bt709");
        }
        assertThat(stream.path("color_range").asString("")).isEqualTo("tv");
        assertThat(stream.path("width").asInt()).isEqualTo(640);
        assertThat(stream.path("height").asInt()).isEqualTo(360);
        assertThat(stream.path("start_pts").asLong(-1)).isZero();
        assertThat(stream.path("avg_frame_rate").asString()).isEqualTo("30/1");

        String[] clock = stream.path("time_base").asString().split("/");
        MediaTimebase encoded = new MediaTimebase(Long.parseLong(clock[1]), Long.parseLong(clock[0]));
        var frames = probe.path("frames");
        assertThat(frames.size()).isEqualTo(FRAME_COUNT);
        long step = frames.get(1).path("best_effort_timestamp").asLong(-1);
        assertThat(step).isPositive();
        assertThat(Math.multiplyExact(Math.multiplyExact(step, encoded.denominator()), FRAMES_PER_SECOND))
                .isEqualTo(encoded.numerator());
        for (int index = 0; index < FRAME_COUNT; index++) {
            assertThat(frames.get(index).path("best_effort_timestamp").asLong(-1))
                    .as("exact encoded presentation timestamp of frame %s", index)
                    .isEqualTo(Math.multiplyExact(step, index));
        }
        long encodedEnd = Math.multiplyExact(step, FRAME_COUNT);
        assertThat(stream.path("duration_ts").asLong(-1)).isEqualTo(encodedEnd);
        return new CaptureClockMapping("fixture-verified-cfr-clock",
                new MediaTimebase(FRAMES_PER_SECOND, 1), 0, new CaptureInterval(0, FRAME_COUNT),
                encoded, 0, new CaptureInterval(0, encodedEnd), List.of(),
                "exact-encoded-fixture-presentation-ticks", "exact-half-open");
    }
}
