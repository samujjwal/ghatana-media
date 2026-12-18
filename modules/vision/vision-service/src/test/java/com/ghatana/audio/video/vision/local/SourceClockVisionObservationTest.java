package com.ghatana.audio.video.vision.local;

import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SourceClockVisionObservationTest {
    private static Map<String, Object> mapping() {
        return Map.of("sourceClockId", "clock", "sourceClockMappingEvidenceRef", "mapping",
                "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", 96_000,
                "sourceClockEpochOffsetTicks", 100, "sourceVideoPtsOrigin", 1000,
                "sourceVideoTimeBaseNumerator", 1, "sourceVideoTimeBaseDenominator", 12_000);
    }

    private static ProcessingContext context(Map<String, Object> metadata, String evidenceRef, boolean expired) {
        Instant now = Instant.now();
        String sha = "a".repeat(64);
        var artifact = new MediaArtifact("tenant", "owner", "video", "av1_fixture", "video.mp4", "video/mp4",
                1, sha, "fixture", "INTERNAL", now, now.plusSeconds(3600), metadata);
        var request = new ProcessingJobRequest("request", "tenant", "owner", "correlation", "video",
                artifact.version().value(), JobType.VISION, "", Map.of());
        var evidence = new Evidence("fixture", "decision", "tenant", "owner", "owner", "video", artifact.version(),
                sha, "VISION", "test", LocalOpenModelVisionProvider.PROVIDER_ID, "v1", ProcessingBoundary.LOCAL, "local",
                ProviderDataRetention.NONE, Set.of("vision"), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "rights", "policy", "", "v1", SourceKind.ORIGINAL_NONHUMAN,
                HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", evidenceRef, 0,
                now.minusSeconds(60), expired ? now.minusSeconds(1) : now.plusSeconds(60), artifact.versionId(),
                UseMode.PROCESSING, null, null);
        return new ProcessingContext(request, artifact, new Cancellation(), null, null, evidence);
    }

    @Test void mapsActualDecoderSpanToTheAuthorizedClock() {
        var frame = new LocalOpenModelVisionProvider.DecodedFrame(new byte[] {1}, 4000, 500, 1, 12_000);
        var result = SourceClockVisionObservation.observations(context(mapping(), "mapping", false), frame,
                Map.of("caption", "A blue square."));
        assertThat(result).containsExactly(MultimodalOperationSpec.timedObservation(
                "A blue square.", 12_100, 14_100, "clock", 48_000));
    }

    @Test void refusesUnboundExpiredOutOfRangeAndFractionalMappings() {
        var frame = new LocalOpenModelVisionProvider.DecodedFrame(new byte[] {1}, 4000, 500, 1, 12_000);
        var result = Map.<String, Object>of("objects", List.of(Map.of("label", "square")));
        assertThat(SourceClockVisionObservation.observations(context(mapping(), "other", false), frame, result)).isEmpty();
        assertThat(SourceClockVisionObservation.observations(context(mapping(), "mapping", true), frame, result)).isEmpty();
        var changed = new HashMap<>(mapping());
        changed.put("sourceVideoTimeBaseDenominator", 12_001);
        assertThat(SourceClockVisionObservation.observations(context(changed, "mapping", false), frame, result)).isEmpty();
        changed = new HashMap<>(mapping());
        changed.put("sourceVideoPtsOrigin", 4001);
        assertThat(SourceClockVisionObservation.observations(context(changed, "mapping", false), frame, result)).isEmpty();
        changed = new HashMap<>(mapping());
        changed.put("sourceClockTicksPerSecond", 7);
        assertThat(SourceClockVisionObservation.observations(context(changed, "mapping", false), frame, result)).isEmpty();
        changed = new HashMap<>(mapping());
        changed.put("sourceDurationTicks", 10);
        assertThat(SourceClockVisionObservation.observations(context(changed, "mapping", false), frame, result)).isEmpty();
        changed = new HashMap<>(mapping());
        changed.remove("sourceVideoPtsOrigin");
        assertThat(SourceClockVisionObservation.hasMapping(context(changed, "mapping", false))).isFalse();
    }
}
