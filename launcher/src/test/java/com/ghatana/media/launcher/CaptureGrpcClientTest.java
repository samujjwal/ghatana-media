package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.BatchItem;
import com.ghatana.media.capture.v1.BatchRequest;
import com.ghatana.media.capture.v1.CaptureSourceGrpc;
import com.ghatana.media.capture.v1.CapturedFrame;
import com.ghatana.media.capture.v1.Completion;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Position;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import com.google.protobuf.ByteString;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CaptureGrpcClientTest {
    private static final GrpcAudioSourceCapture.Request AUDIO = new GrpcAudioSourceCapture.Request(
            "tenant", "session", "owner", "purpose", "v1", "source@1", 5, "clock-epoch");
    private final Reader reader = new Reader();
    private Server server;
    private CaptureGrpcClient client;

    @BeforeEach void start() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(reader).build().start();
        client = new CaptureGrpcClient(InProcessChannelBuilder.forName(name).directExecutor().build(), 2000);
    }

    @AfterEach void stop() {
        client.close();
        server.shutdownNow();
    }

    @Test void captureServerAndClientRejectExposedOrLinkedPrivateKeys(@TempDir Path directory) throws Exception {
        Assumptions.assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        Path key = Files.writeString(directory.resolve("capture.key"), "test key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r-----"));
        assertThatThrownBy(() -> CaptureGrpcClient.openPrivateKey(key))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("private to its owner");
        assertThatThrownBy(() -> CaptureGrpcProvider.start(0, key, key, key, null, (peer, scope) -> null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("private to its owner");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        try (var input = CaptureGrpcClient.openPrivateKey(key)) {
            assertThat(input.readAllBytes()).isEqualTo(Files.readAllBytes(key));
        }
        Path link = Files.createSymbolicLink(directory.resolve("linked.key"), key);
        assertThatThrownBy(() -> CaptureGrpcClient.openPrivateKey(link))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-symlink");
    }

    @Test void initialAndResumedLookupPreserveExactScopeAndBudget() {
        var audio = client.audio("workspace");
        var admitted = audio.readback(AUDIO, -1, 5);
        assertThat(reader.request.hasCursor()).isFalse();
        assertThat(reader.request.getScope()).isEqualTo(Scope.newBuilder().setKind(Scope.Kind.AUDIO)
                .setWorkspace("workspace").setTenant("tenant").setSession("session").setPrincipal("owner")
                .setSource("source@1").setVersion("v1").setClockEpoch("clock-epoch")
                .setSequenceStart(5).setPurpose("purpose").build());
        assertThat(admitted.sourceCursor()).isEqualTo(17);
        var batch = audio.readBatch(AUDIO, admitted, 1, 2);
        assertThat(batch.endOfStream()).isTrue();
        assertThat(batch.frames()).singleElement().satisfies(f -> {
            assertThat(f.payload()).containsExactly(3, 4);
            assertThat(f.mediaSequence()).isEqualTo(5);
            assertThat(f.sourceCursor()).isEqualTo(17);
        });
        assertThat(reader.batch.getMaxFrames()).isEqualTo(1);
        assertThat(reader.batch.getMaxBytes()).isEqualTo(2);
        assertThat(audio.readback(AUDIO, 18, 6).sourceCursor()).isEqualTo(18);
        assertThat(reader.request.hasCursor()).isTrue();
    }

    @Test void videoPullHonorsTheDeploymentFrameLimit() {
        assertThat(MediaGrpcCapture.videoBatchFrames(Map.of())).isEqualTo(128);
        assertThat(MediaGrpcCapture.videoBatchFrames(Map.of("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES", "2"))).isEqualTo(2);
        for (String invalid : List.of("0", "-1", "129", "not-a-number", "")) {
            assertThatThrownBy(() -> MediaGrpcCapture.videoBatchFrames(
                    Map.of("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES", invalid))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> client.video("workspace", 5L, 0)).isInstanceOf(IllegalArgumentException.class);
        var video = client.video("workspace", 5L, 2);
        var request = new GrpcVideoSourceCapture.Request(
                "tenant", "session", "owner", "purpose", "v1", "source@1", 5, "clock-epoch");
        var admitted = video.readback(request, 17, 5);
        video.readBatch(request, admitted, 128, 2);
        assertThat(reader.batch.getMaxFrames()).isEqualTo(2);
        assertThatThrownBy(() -> video.readBatch(request, new GrpcVideoSourceCapture.Readback(
                GrpcVideoSourceCapture.Authorization.AUTHORIZED, "v1", 18, 6), 128, 2))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void videoRequiresNativeRationalTimeAndExactBatchCompletion() {
        var video = client.video("workspace");
        var request = new GrpcVideoSourceCapture.Request(
                "tenant", "session", "owner", "purpose", "v1", "source@1", 5, "clock-epoch");
        var admitted = video.readback(request, 17, 5);
        var frame = video.readBatch(request, admitted, 1, 2).frames().getFirst();
        assertThat(frame.presentationPts().ticks()).isEqualTo(60);
        assertThat(frame.presentationPts().clockId()).isEqualTo("clock-epoch");
        assertThat(frame.presentationPts().timebaseDenominator()).isEqualTo(90000);
        reader.omitVideo = true;
        assertThatThrownBy(() -> video.readBatch(request, admitted, 1, 2)).isInstanceOf(IllegalStateException.class);
    }

    @Test void staleWorkspaceAndShiftedCursorCannotAuthorizeEvenOnSuccessfulTransport() {
        var audio = client.audio("workspace");
        reader.wrongWorkspace = true;
        assertThatThrownBy(() -> audio.readback(AUDIO, -1, 5)).isInstanceOf(IllegalStateException.class);
        reader.wrongWorkspace = false;
        reader.shift = true;
        assertThatThrownBy(() -> audio.readback(AUDIO, 17, 5)).isInstanceOf(IllegalStateException.class);
        reader.status = Decision.Status.REVOKED;
        var revoked = audio.readback(AUDIO, 17, 5);
        assertThat(revoked.authorization()).isEqualTo(GrpcAudioSourceCapture.Authorization.REVOKED);
        assertThatThrownBy(() -> audio.readBatch(AUDIO, revoked, 1, 2)).isInstanceOf(IllegalStateException.class);
        assertThat(reader.batch).isNull();
    }

    @Test void malformedAndOversizedStreamsExposeNoPartialBatch() {
        var audio = client.audio("workspace");
        var admitted = audio.readback(AUDIO, 17, 5);
        assertThatThrownBy(() -> audio.readBatch(AUDIO, admitted, 1, 1)).isInstanceOf(IllegalStateException.class);
        reader.incomplete = true;
        assertThatThrownBy(() -> audio.readBatch(AUDIO, admitted, 1, 2)).isInstanceOf(IllegalStateException.class);
        reader.incomplete = false;
        reader.extra = true;
        assertThatThrownBy(() -> audio.readBatch(AUDIO, admitted, 1, 4)).isInstanceOf(IllegalStateException.class);
        reader.extra = false;
        reader.wrongWorkspace = true;
        assertThatThrownBy(() -> audio.readBatch(AUDIO, admitted, 1, 2)).isInstanceOf(IllegalStateException.class);
    }

    @Test void changedFrameOrUnsealedEndCannotConfirmPreviouslyReadBytes() {
        var audio = client.audio("workspace");
        var admitted = audio.readback(AUDIO, -1, 5);
        audio.readBatch(AUDIO, admitted, 1, 2);
        assertThat(audio.readback(AUDIO, 17, 5).authorization()).isEqualTo(GrpcAudioSourceCapture.Authorization.AUTHORIZED);
        reader.changedFrame = true;
        assertThatThrownBy(() -> audio.readback(AUDIO, 17, 5)).isInstanceOf(IllegalStateException.class);
        reader.changedFrame = false;
        assertThat(audio.readback(AUDIO, 18, 6).authorization()).isEqualTo(GrpcAudioSourceCapture.Authorization.AUTHORIZED);
        reader.unsealed = true;
        assertThatThrownBy(() -> audio.readback(AUDIO, 18, 6)).isInstanceOf(IllegalStateException.class);
    }

    private static final class Reader extends CaptureSourceGrpc.CaptureSourceImplBase {
        private Position request;
        private BatchRequest batch;
        private boolean wrongWorkspace, shift, incomplete, extra, omitVideo, changedFrame, unsealed;
        private Decision.Status status = Decision.Status.AUTHORIZED;

        private Position echo(Position p) {
            var reply = p.toBuilder().setCursor((p.hasCursor() ? p.getCursor() : 17) + (shift ? 1 : 0));
            if (wrongWorkspace) reply.setScope(p.getScope().toBuilder().setWorkspace("other"));
            return reply.build();
        }

        @Override public void readback(Position p, StreamObserver<Decision> response) {
            request = p;
            var result = Decision.newBuilder().setStatus(status);
            if (status == Decision.Status.AUTHORIZED) {
                result.setAuthorizedPosition(echo(p));
                if (p.getSequence() == 5) {
                    boolean video = p.getScope().getKind() == Scope.Kind.VIDEO;
                    var pts = video ? com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime.known(
                            60, 1, 90000, p.getScope().getClockEpoch()) : null;
                    String hash = MediaDevProjectRenderRuntime.sha256Hex(changedFrame ? new byte[]{9, 4} : new byte[]{3, 4});
                    result.setEndOfStream(false).setFrameFingerprint(
                            CaptureGrpcProvider.fingerprint(hash, 126, video ? true : null, pts));
                } else if (!unsealed) result.setEndOfStream(true);
            }
            response.onNext(result.build());
            response.onCompleted();
        }

        @Override public void readBatch(BatchRequest r, StreamObserver<BatchItem> response) {
            batch = r;
            var frame = CapturedFrame.newBuilder().setPosition(echo(r.getStart())).setTransportMillis(126)
                    .setPayload(ByteString.copyFrom(new byte[] {3, 4}));
            if (!omitVideo && r.getStart().getScope().getKind() == Scope.Kind.VIDEO) {
                frame.setVideo(VideoTiming.newBuilder().setTicks(60).setNumerator(1)
                        .setDenominator(90000).setKeyFrame(true));
            }
            var item = BatchItem.newBuilder().setFrame(frame).build();
            response.onNext(item);
            if (extra) response.onNext(item);
            if (!incomplete) response.onNext(BatchItem.newBuilder().setCompletion(
                    Completion.newBuilder().setStart(r.getStart()).setEndOfStream(true)).build());
            response.onCompleted();
        }
    }
}
