package com.ghatana.media.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Approval;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Record;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Revocation;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MediaRecorderFileNarrationApprovalContractsTest {
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final String SCRIPT_SHA = "a".repeat(64);
    private static final String AUDIO_SHA = "b".repeat(64);

    @Test
    void approvalMatchesOnlyTheExactCurrentTimelineAndArtifactTuple() {
        var actor = new AuthenticatedPrincipal("tenant", "issuer", NOW, AssuranceSource.DEV_ISSUED);
        var script = new MediaRuntimeContracts.MediaArtifact("tenant", "issuer", "script", "av1_script_v1",
                "script.txt", "text/plain", 10, SCRIPT_SHA, "object-script", "INTERNAL", NOW,
                NOW.plusSeconds(600), Map.of());
        var audio = new MediaRuntimeContracts.MediaArtifact("tenant", "issuer", "audio", "av1_audio_v1",
                "narration.wav", "audio/wav", 10, AUDIO_SHA, "object-audio", "INTERNAL", NOW,
                NOW.plusSeconds(600), Map.of());
        var source = new FileNarrationSource("narration", MediaArtifactVersionReference.from(script), "en-US",
                "av1_purpose", AUDIO_SHA, "av1_approval", "av1_voice_rights", "av1_time_map");
        var clip = clip(audio, source);
        var approval = new Approval("tenant", "av1_approval", "workspace", "project", "revision", "timeline-v1", "clip",
                "narration", "script", script.versionId(), SCRIPT_SHA, "audio", audio.versionId(), AUDIO_SHA,
                "en-US", "av1_purpose", "av1_voice_rights", "av1_time_map", "issuer", NOW,
                NOW.plusSeconds(300));

        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, script, audio, NOW.plusSeconds(1))).isTrue();
        var foreignScript = new MediaRuntimeContracts.MediaArtifact("other-tenant", "issuer", "script", "av1_script_v1",
                "script.txt", "text/plain", 10, SCRIPT_SHA, "object-script", "INTERNAL", NOW,
                NOW.plusSeconds(600), Map.of());
        var foreignAudio = new MediaRuntimeContracts.MediaArtifact("tenant", "other-owner", "audio", "av1_audio_v1",
                "narration.wav", "audio/wav", 10, AUDIO_SHA, "object-audio", "INTERNAL", NOW,
                NOW.plusSeconds(600), Map.of());
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, foreignScript, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, script, foreignAudio, NOW.plusSeconds(1))).isFalse();
        var wrongLocaleClip = clip(audio, new FileNarrationSource("narration",
                MediaArtifactVersionReference.from(script), "fr-FR", "av1_purpose", AUDIO_SHA,
                "av1_approval", "av1_voice_rights", "av1_time_map"));
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                wrongLocaleClip, script, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-other", "av1_purpose",
                clip, script, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(new AuthenticatedPrincipal("tenant", "other", NOW), "workspace", "project", "revision",
                "timeline-v1", "av1_purpose", clip, script, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_other-purpose",
                clip, script, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(actor, "different-workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, script, audio, NOW.plusSeconds(1))).isFalse();
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, script, audio, NOW.plusSeconds(300))).isFalse();

        var changedAudio = new MediaRuntimeContracts.MediaArtifact("tenant", "issuer", "audio", "av1_audio_v2",
                "narration.wav", "audio/wav", 10, AUDIO_SHA, "object-audio-v2", "INTERNAL", NOW,
                NOW.plusSeconds(600), Map.of());
        assertThat(approval.matches(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                clip, script, changedAudio, NOW.plusSeconds(1))).isFalse();
    }

    @Test
    void revocationAndExpiryAreSeparateFinalRecordStates() {
        var approval = new Approval("tenant", "av1_approval", "workspace", "project", "revision", "timeline-v1", "clip",
                "narration", "script", "av1_script_v1", SCRIPT_SHA, "audio", "av1_audio_v1", AUDIO_SHA,
                "en-US", "av1_purpose", "av1_voice_rights", "av1_time_map", "issuer", NOW,
                NOW.plusSeconds(60));
        assertThat(new Record(approval, null).activeAt(NOW.plusSeconds(1))).isTrue();
        assertThat(new Record(approval, null).activeAt(NOW.minusNanos(1))).isFalse();
        assertThat(new Record(approval, null).activeAt(NOW.plusSeconds(60))).isFalse();
        assertThat(new Record(approval, new Revocation("issuer", NOW.plusSeconds(10), "withdrawn"))
                .activeAt(NOW.plusSeconds(1))).isFalse();
    }

    private static Clip clip(MediaRuntimeContracts.MediaArtifact audio, FileNarrationSource source) {
        return new Clip("clip", "scene", "track", new SourceVersion(audio.artifactId(), audio.versionId()),
                new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY),
                null, null, source);
    }
}
