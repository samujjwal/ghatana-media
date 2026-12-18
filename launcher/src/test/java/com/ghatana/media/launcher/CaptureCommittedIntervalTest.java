package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CaptureCommittedIntervalTest {
    @Test void selectsEntireSourceBoundCommittedIntervalAndRejectsMissingFacts() {
        var scope = Scope.newBuilder().setTenant("tenant").setPrincipal("principal").setWorkspace("workspace")
                .setSession("session").setPurpose("capture").setSource("artifact").setVersion("version")
                .setClockEpoch("clock").setKind(Scope.Kind.AUDIO).setSequenceStart(8).build();
        var segment = new CaptureGrpcProvider.Segment(0, 1, "a".repeat(64), 0, null);
        var source = new CaptureGrpcProvider.Source(scope, 20, Path.of("/source.wav"), List.of(segment, segment, segment), true);
        var session = mock(StreamSession.class);
        when(session.tenantId()).thenReturn("tenant");
        when(session.principalId()).thenReturn("principal");
        when(session.sessionId()).thenReturn("session");
        when(session.streamKind()).thenReturn(StreamKind.AUDIO);
        when(session.sourceRef()).thenReturn("artifact");
        when(session.sourceVersion()).thenReturn("version");
        when(session.clockDomainRef()).thenReturn("clock");
        when(session.metadata()).thenReturn(Map.of("governance.purpose", "capture"));
        when(session.sequenceStart()).thenReturn(8L);
        when(session.lastSequence()).thenReturn(10L);
        when(session.sourceCursor()).thenReturn(22L);
        when(session.inFlightSequence()).thenReturn(null);
        when(session.finality()).thenReturn(StreamFinality.NONE);

        var interval = CaptureGrpcProvider.committedInterval(source, session).orElseThrow();
        assertThat(interval).isEqualTo(new CaptureGrpcProvider.CommittedInterval(8, 10));
        assertThat(interval.contains(9)).isTrue();
        assertThat(interval.contains(11)).isFalse();
        when(session.sourceCursor()).thenReturn(21L);
        assertThat(CaptureGrpcProvider.committedInterval(source, session)).isEmpty();
        when(session.sourceCursor()).thenReturn(22L);
        when(session.inFlightSequence()).thenReturn(11L);
        assertThat(CaptureGrpcProvider.committedInterval(source, session)).isEmpty();
        when(session.inFlightSequence()).thenReturn(null);
        when(session.sourceVersion()).thenReturn("other");
        assertThat(CaptureGrpcProvider.committedInterval(source, session)).isEmpty();
    }
}
