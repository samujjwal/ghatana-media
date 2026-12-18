package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaRecorderFileNarrationAuthorityTest {
    @Test
    void dispatchPermitRefusesMissingActorBeforeCallingTheProcessStarter() {
        var scriptRef = new MediaArtifactVersionReference("script", "approved-script-version");
        var audioRef = new MediaArtifactVersionReference("audio", "approved-audio-version");
        var source = new FileNarrationSource("narration", scriptRef, "en-US", "render-purpose", "a".repeat(64),
                "approved-performance", "voice-rights", "sample-clock-mapping");
        var clip = new Clip("clip", "scene", "track", new SourceVersion(audioRef.artifactId(), audioRef.versionId()),
                new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY), null, null, source);
        AtomicInteger dispatches = new AtomicInteger();
        AtomicInteger starts = new AtomicInteger();
        var owner = new MediaRecorderFileNarrationAuthority(mock(MediaArtifactStore.class),
                (reader, workspace, project, revision, timeline, purpose, selected, script, audio, observed) -> true,
                (bindings, currentCheck, starter) -> { dispatches.incrementAndGet(); return starter.start(); });

        assertThatThrownBy(() -> owner.startWithPermit(null, "workspace", "project", "revision", "timeline",
                List.of(clip), () -> { starts.incrementAndGet(); return mock(Process.class); }))
                .isInstanceOf(SecurityException.class);
        assertThat(dispatches).hasValue(0);
        assertThat(starts).hasValue(0);
    }

    @Test
    void ownerReadbacksMustStillMatchTheExactCurrentScriptAndAudioBeforePerformanceApproval() {
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("tenant", "reader", now);
        var scriptRef = new MediaArtifactVersionReference("script", "approved-script-version");
        var audioRef = new MediaArtifactVersionReference("audio", "approved-audio-version");
        MediaArtifact audio = artifact(audioRef, "audio/wav", now.plusSeconds(60));
        MediaArtifact script = artifact(scriptRef, "application/json", now.plusSeconds(60));
        var source = new FileNarrationSource("narration", scriptRef, "en-US", "render-purpose", audio.sha256(),
                "approved-performance", "voice-rights", "sample-clock-mapping");
        var clip = new Clip("clip", "scene", "track", new SourceVersion(audioRef.artifactId(), audioRef.versionId()),
                new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY), null, null, source);
        MediaArtifactStore store = mock(MediaArtifactStore.class);
        AtomicInteger approvals = new AtomicInteger();
        var owner = new MediaRecorderFileNarrationAuthority(store,
                (reader, workspace, project, revision, timeline, purpose, selected, text, wav, observed) -> {
                    approvals.incrementAndGet();
                    return script.equals(text) && audio.equals(wav);
                });
        when(store.artifact("tenant", scriptRef)).thenReturn(Optional.of(script));
        when(store.artifact("tenant", audioRef)).thenReturn(Optional.of(audio));
        assertThat(owner.permits(actor, "workspace", "project", "revision", "timeline-version",
                "render-purpose", clip)).isTrue();
        assertThat(owner.permits(actor, "workspace", "project", "revision", "timeline-version",
                "purpose-render", clip)).isFalse();

        var otherAudioVersion = new MediaArtifactVersionReference(audioRef.artifactId(), "different-audio-version");
        when(store.artifact("tenant", audioRef)).thenReturn(Optional.of(
                artifact(otherAudioVersion, "audio/wav", now.plusSeconds(60))));
        assertThat(owner.permits(actor, "workspace", "project", "revision", "timeline-version",
                "render-purpose", clip)).isFalse();

        when(store.artifact("tenant", audioRef)).thenReturn(Optional.of(audio));
        when(store.artifact("tenant", scriptRef)).thenReturn(Optional.of(
                artifact(scriptRef, "application/json", now.minusSeconds(1))));
        assertThat(owner.permits(actor, "workspace", "project", "revision", "timeline-version",
                "render-purpose", clip)).isFalse();
        assertThat(approvals).hasValue(1);
    }

    private static MediaArtifact artifact(MediaArtifactVersionReference reference, String contentType, Instant expiresAt) {
        return new MediaArtifact("tenant", "reader", reference.artifactId(), reference.versionId(), "fixture",
                contentType, 64, "a".repeat(64), "test-object", "INTERNAL", expiresAt.minusSeconds(120), expiresAt, Map.of());
    }
}
