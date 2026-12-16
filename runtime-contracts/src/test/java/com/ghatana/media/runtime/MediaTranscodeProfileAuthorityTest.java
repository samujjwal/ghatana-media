package com.ghatana.media.runtime;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaTranscodeProfileAuthorityTest {
    @Test
    void reservationRetainsRequestedDurationAndLegacyJsonHasNoDuration() throws Exception {
        var json = JsonMapper.builder().build();
        String digest = "sha256:" + "a".repeat(64);
        var facts = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                digest, 1024, 2048, 1, 10, List.of("profile:42", "rights:1", "policy:1"), 3000);
        assertThat(json.readValue(json.writeValueAsString(facts),
                MediaTranscodeSubmissionSnapshot.ReservationFacts.class)).isEqualTo(facts);
        String legacy = """
                {"profileConfigurationDigest":"%s","maximumInputBytes":1024,"maximumOutputBytes":2048,
                 "maximumAttempts":1,"maximumCostUnits":10,
                 "acceptanceAuthorityDecisionRefs":["profile:42","rights:1","policy:1"]}
                """.formatted(digest);
        assertThat(json.readValue(legacy, MediaTranscodeSubmissionSnapshot.ReservationFacts.class)
                .maximumDurationMs()).isZero();
        assertThatThrownBy(() -> new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                digest, 1024, 2048, 1, 10, List.of("profile:42"), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void approvalMustMatchExactProfileDestinationAndBoundedBudget() {
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        var source = new MediaArtifactVersionReference("source-1", "source-v1");
        var inputs = new MediaTranscodeSubmissionSnapshot.Inputs(
                "accepted-media-artifact", source, source.canonicalRef(),
                "media.dev.transcode.flac-8khz-mono", "1",
                "delivery-destination:media.dev.private-artifact-registration:1",
                "delivery-profile:media.dev.transcode.flac-8khz-mono:1", List.of(source.canonicalRef()));
        var decision = new MediaTranscodeProfileAuthority.Decision(
                inputs.profileId(), inputs.profileVersion(), "codec@v1", "codec-v1",
                "codec-profile-version:v1", "sha256:" + "a".repeat(64),
                "sha256:" + "b".repeat(64),
                inputs.destinationRef(), "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION",
                "profile-approval:42", now.plusSeconds(60), 1024, 2048, 1, 10, 5000);

        assertThat(decision.binds(inputs, now)).isTrue();
        var externalDestination = new MediaTranscodeSubmissionSnapshot.Inputs(
                inputs.sourceKind(), inputs.source(), inputs.sourceRef(), inputs.profileId(), inputs.profileVersion(),
                "delivery-destination:external:1", inputs.deliveryProfileRef(), inputs.expectedSourceVersionRefs());
        assertThat(decision.binds(externalDestination, now)).isFalse();
        assertThat(decision.binds(inputs, now.plusSeconds(60))).isFalse();
        assertThat(decision.admitsBudget(1024, 2048, 1, 10, 5000)).isTrue();
        assertThat(decision.admitsBudget(1025, 2048, 1, 10, 5000)).isFalse();
        assertThat(decision.admitsBudget(1024, 2048, 2, 10, 5000)).isFalse();
        assertThat(decision.admitsBudget(1024, 2048, 1, 11, 5000)).isFalse();
        assertThat(decision.admitsBudget(1024, 2048, 1, 10, 5001)).isFalse();
    }
}
