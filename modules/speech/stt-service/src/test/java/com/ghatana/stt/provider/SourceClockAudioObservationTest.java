package com.ghatana.stt.provider;

import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.*;
import com.ghatana.stt.local.LocalMediaAudioExtractor.AudioSpan;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SourceClockAudioObservationTest {
    private static final AudioSpan SPAN = new AudioSpan(12_100, 24_000, 24_000);

    private static Map<String, Object> mapping() {
        return new HashMap<>(Map.of("sourceClockId", "clock", "sourceClockMappingEvidenceRef", "mapping",
                "sourceClockTicksPerSecond", 48_000, "sourceDurationTicks", 96_000,
                "sourceClockEpochOffsetTicks", 500, "sourceAudioPtsOrigin", 100,
                "sourceAudioTimeBaseNumerator", 1, "sourceAudioTimeBaseDenominator", 24_000));
    }

    private static ProcessingContext context(Map<String, Object> metadata, String ref, boolean expired) {
        Instant now = Instant.now();
        String sha = "a".repeat(64);
        var source = new MediaArtifact("tenant", "owner", "video", "av1_fixture", "source.mp4", "video/mp4",
                1, sha, "fixture", "INTERNAL", now, now.plusSeconds(3600), metadata);
        var request = new ProcessingJobRequest("request", "tenant", "owner", "correlation", "video",
                source.version().value(), JobType.SPEECH_TO_TEXT, "", Map.of(),
                new MediaGovernanceContext("", "test", "local", Set.of("local"), false, false));
        var evidence = new Evidence("fixture", "decision", "tenant", "owner", "owner", "video", source.version(),
                sha, "SPEECH_TO_TEXT", "test", LocalWhisperCppSttProvider.PROVIDER_ID, "v1", ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, Set.of("speech_to_text"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "rights", "policy", "", "v1", SourceKind.ORIGINAL_NONHUMAN,
                HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", ref, 0, now.minusSeconds(60),
                expired ? now.minusSeconds(1) : now.plusSeconds(60), source.versionId(), UseMode.PROCESSING, null, null);
        return new ProcessingContext(request, source, new Cancellation(), null, null, evidence);
    }

    @Test void bindsExactResampledExtentWithNonzeroStreamAndSourceOrigins() {
        var context = context(mapping(), "mapping", false);
        assertThat(SourceClockAudioObservation.observations(context, "v1", SPAN, 16_000, 16_000))
                .containsExactly(MultimodalOperationSpec.timedObservation("transcript-span", 24_500, 72_500, "clock", 48_000));
    }

    @Test void withholdsForMissingAuthorityChangedProviderAndResamplingDrift() {
        var context = context(mapping(), "mapping", false);
        assertThat(SourceClockAudioObservation.observations(context, "v2", SPAN, 16_000, 16_000)).isEmpty();
        assertThat(SourceClockAudioObservation.observations(context, "v1", null, 16_000, 16_000)).isEmpty();
        assertThat(SourceClockAudioObservation.observations(context, "v1", SPAN, 16_001, 16_000)).isEmpty();
        assertThat(SourceClockAudioObservation.observations(context, "v1",
                new AudioSpan(12_100, 24_001, 24_000), 16_001, 16_000)).isEmpty();
        assertThat(SourceClockAudioObservation.observations(context(mapping(), "other", false),
                "v1", SPAN, 16_000, 16_000)).isEmpty();
        assertThat(SourceClockAudioObservation.observations(context(mapping(), "mapping", true),
                "v1", SPAN, 16_000, 16_000)).isEmpty();
    }

    @Test void withholdsForChangedPurposeRegionPrincipalOrArtifact() {
        var context = context(mapping(), "mapping", false);
        var version = context.artifact().version().value();
        for (var fields : new String[][] {
                {"other", "local", "owner", "video"}, {"test", "remote", "owner", "video"},
                {"test", "local", "other", "video"}, {"test", "local", "owner", "other"}}) {
            var request = new ProcessingJobRequest("request", "tenant", fields[2], "correlation", fields[3],
                    version, JobType.SPEECH_TO_TEXT, "", Map.of(),
                    new MediaGovernanceContext("", fields[0], "local", Set.of(fields[1]), false, false));
            var changed = new ProcessingContext(request, context.artifact(), new Cancellation(), null, null,
                    context.sourceAuthorization());
            assertThat(SourceClockAudioObservation.authorized(changed, "v1")).isFalse();
        }
    }

    @Test void withholdsOnBadOriginClockOverflowOrNonIntegralMapping() {
        Map.<String, Object>of("sourceAudioPtsOrigin", 12_101, "sourceAudioTimeBaseNumerator", 2,
                "sourceAudioTimeBaseDenominator", 22_050, "sourceDurationTicks", 71_999,
                "sourceClockEpochOffsetTicks", Long.MAX_VALUE, "sourceClockTicksPerSecond", 7)
                .forEach((key, value) -> {
                    var changed = mapping();
                    changed.put(key, value);
                    assertThat(SourceClockAudioObservation.observations(context(changed, "mapping", false),
                            "v1", SPAN, 16_000, 16_000)).as(key).isEmpty();
                });
        var missing = mapping();
        missing.remove("sourceAudioPtsOrigin");
        assertThat(SourceClockAudioObservation.authorized(context(missing, "mapping", false), "v1")).isFalse();
    }
}
