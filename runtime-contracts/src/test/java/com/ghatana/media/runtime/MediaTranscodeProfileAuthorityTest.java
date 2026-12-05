package com.ghatana.media.runtime;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MediaTranscodeProfileAuthorityTest {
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
