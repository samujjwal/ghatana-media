package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

final class MediaRecorderNarrationFixture {
    static final String TRACK = "recorder-narration";
    private static final String PURPOSE = "fixture-purpose";
    private static final int SAMPLE_RATE = 48_000;
    private static final long SAMPLES = 96_000;

    private MediaRecorderNarrationFixture() { }

    record Prepared(Clip clip, MediaArtifact script, MediaArtifact audio) {
        MediaRecorderFileNarrationAuthority authority(MediaArtifactStore artifacts, AuthenticatedPrincipal reader,
                String workspaceId, String projectId, String revisionId, String timelineVersion, AtomicBoolean currentRights) {
            return new MediaRecorderFileNarrationAuthority(artifacts,
                    (actor, workspace, project, revision, timeline, purpose, selected, actualScript, actualAudio, observedAt) ->
                            currentRights.get() && workspaceId.equals(workspace) && actor.tenantId().equals(reader.tenantId())
                                    && actor.principalId().equals(reader.principalId())
                                    && projectId.equals(project) && revisionId.equals(revision)
                                    && timelineVersion.equals(timeline) && PURPOSE.equals(purpose) && clip.equals(selected)
                                    && script.equals(actualScript) && audio.equals(actualAudio)
                                    && script.expiresAt().isAfter(observedAt) && audio.expiresAt().isAfter(observedAt),
                    (bindings, currentCheck, starter) -> {
                        // Limit the isolated FFmpeg test to this exact synthetic flite performance.
                        if (bindings.size() != 1 || !clip.equals(bindings.getFirst().clip())
                                || !currentCheck.stillCurrent()) {
                            throw new SecurityException("Recorder fixture performance is no longer current");
                        }
                        return starter.start();
                    });
        }
    }

    static Prepared register(MediaArtifactStore artifacts, AuthenticatedPrincipal actor, Path work) throws Exception {
        var json = JsonMapper.builder().build();
        byte[] storyboard = json.writeValueAsBytes(Map.of(
                "fixture", "nonpersonal-recorder-script", "locale", "en-US", "text", "Ready"));
        var script = register(artifacts, actor, "approved-storyboard.json", "application/json", storyboard);
        String text = json.readTree(storyboard).path("text").asString();
        String ffmpeg = System.getenv(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = System.getenv(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        Path wave = work.resolve("narration-fixture.wav");
        run(work.resolve("narration-encode.log"), ffmpeg, "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "flite=text=" + text + ":voice=slt", "-af",
                "apad=whole_dur=2,atrim=duration=2", "-ar", "48000", "-ac", "1", "-c:a", "pcm_s16le", wave.toString());
        Path probe = work.resolve("narration-probe.json");
        run(probe, ffprobe, "-v", "error", "-select_streams", "a:0",
                "-show_entries", "stream=codec_name,sample_rate,channels,time_base,duration_ts",
                "-of", "json", wave.toString());
        var stream = json.readTree(Files.readString(probe)).path("streams").get(0);
        assertThat(stream.path("codec_name").asString()).isEqualTo("pcm_s16le");
        assertThat(stream.path("sample_rate").asString()).isEqualTo("48000");
        assertThat(stream.path("channels").asInt()).isEqualTo(1);
        assertThat(stream.path("time_base").asString()).isEqualTo("1/48000");
        assertThat(stream.path("duration_ts").asLong()).isEqualTo(SAMPLES);

        var audio = register(artifacts, actor, "approved-performance.wav", "audio/wav", Files.readAllBytes(wave));
        var narration = new FileNarrationSource("fixture-narration", MediaArtifactVersionReference.from(script),
                "en-US", PURPOSE, audio.sha256(), "fixture-approved-performance",
                "fixture-nonpersonal-voice-rights", "fixture-source-sample-to-story-map");
        var clip = new Clip("narration-clip", "scene", TRACK, new SourceVersion(audio.artifactId(), audio.versionId()),
                new RationalTime(0, SAMPLE_RATE, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(SAMPLES, SAMPLE_RATE, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(2, 1, 1, Clock.STORY),
                null, null, narration);
        return new Prepared(clip, script, audio);
    }

    private static MediaArtifact register(MediaArtifactStore artifacts, AuthenticatedPrincipal actor, String name,
                                          String mediaType, byte[] bytes) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var upload = new UploadRequest(actor.tenantId(), actor.principalId(), name, mediaType, bytes.length,
                digest, "INTERNAL", Duration.ofHours(1), Map.of());
        var session = artifacts.begin(upload, "fixture-recorder-" + name);
        artifacts.append(actor.tenantId(), actor.principalId(), session.uploadId(), 0, bytes);
        return artifacts.complete(actor.tenantId(), actor.principalId(), session.uploadId());
    }

    private static void run(Path log, String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }
}
