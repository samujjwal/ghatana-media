package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MediaProjectSourceReferenceRevalidationTest {
    private static final String SHA = "a".repeat(64);
    private static final String VERSION = "av1_" + "b".repeat(32);
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final MediaSourceAuthorizationContracts.ProjectReferenceBinding PROJECT =
            new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                    "workspace", "workspace", "project", "head", "head", "timeline", "timeline-version");
    private static final MediaSourceAuthorizationContracts.Request REQUEST =
            new MediaSourceAuthorizationContracts.Request("tenant", "owner", "artifact", ArtifactVersion.fromSha256(SHA),
                    SHA, MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "", ProcessingBoundary.LOCAL,
                    "local", ProviderDataRetention.NONE, VERSION,
                    MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, PROJECT);

    private static MediaSourceAuthorizationContracts.Evidence evidence(String decision, String projectDecision,
            long epoch, Instant expiry) {
        return new MediaSourceAuthorizationContracts.Evidence("authority", decision, "tenant", "owner", "source-owner",
                "artifact", ArtifactVersion.fromSha256(SHA), SHA, REQUEST.operation(), REQUEST.purpose(), "", "",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, Set.of(REQUEST.operation()), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), decision, "source-policy", projectDecision, "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "clock", epoch, NOW.minusSeconds(1), expiry, VERSION,
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, PROJECT, null, "");
    }

    @Test
    void revalidationRequiresTheSameCurrentSourceAndProjectDecisions() {
        var issued = evidence("decision", "project-policy", 1, NOW.plusSeconds(30));
        assertThat(MediaRuntime.matchesRevalidatedProjectReference(REQUEST, issued, issued, CLOCK)).isTrue();
        assertThat(MediaRuntime.matchesRevalidatedProjectReference(REQUEST, issued,
                evidence("other-decision", "project-policy", 1, NOW.plusSeconds(30)), CLOCK)).isFalse();
        assertThat(MediaRuntime.matchesRevalidatedProjectReference(REQUEST, issued,
                evidence("decision", "other-project-policy", 1, NOW.plusSeconds(30)), CLOCK)).isFalse();
        assertThat(MediaRuntime.matchesRevalidatedProjectReference(REQUEST, issued,
                evidence("decision", "project-policy", 2, NOW.plusSeconds(30)), CLOCK)).isFalse();
        assertThat(MediaRuntime.matchesRevalidatedProjectReference(REQUEST, issued,
                evidence("decision", "project-policy", 1, NOW), CLOCK)).isFalse();
    }
}
