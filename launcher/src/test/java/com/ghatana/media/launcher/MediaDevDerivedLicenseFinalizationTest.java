package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevDerivedLicenseFinalizationTest {
    private static MediaArtifact source(String id) {
        return new MediaArtifact("tenant", "owner", id, "av1_12345678901234567890123456789012",
                "source.wav", "audio/wav", 10, "a".repeat(64), "s3:source", "INTERNAL",
                Instant.now(), Instant.now().plusSeconds(3600), Map.of());
    }

    private static com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver resolver(
            java.util.function.Function<com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest, Resolution> fn) {
        return new com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver() {
            public String resolverId() { return "authority"; }
            public boolean ready() { return true; }
            public Resolution resolve(com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest request) {
                return fn.apply(request);
            }
            public Resolution resolve(com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest request,
                                      com.ghatana.media.runtime.MediaOperationDeadline deadline) {
                return fn.apply(request);
            }
        };
    }

    @Test void revokedParentCannotFinalizeAndTheExactPurposeAndDigestAreChecked() {
        var requested = new AtomicReference<com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest>();
        var parent = source("parent");
        assertThatThrownBy(() -> MediaDevDerivedLicenseSupport.finalizeOutputs(null, null, resolver(request -> {
            requested.set(request);
            return new Resolution(Verdict.REVOKED, Set.of(Reason.REVOKED), List.of(), "authority");
        }), null, List.of(source("output")), List.of(parent), "transcription", "profile", "engine", "v1", Map.of()))
                .isInstanceOf(MediaDevRequestLedger.OutcomeUnknownException.class);
        assertThat(requested.get().artifactId()).isEqualTo(parent.artifactId());
        assertThat(requested.get().artifactVersion()).isEqualTo(parent.versionId());
        assertThat(requested.get().contentSha256()).isEqualTo(parent.sha256());
        assertThat(requested.get().scope()).isEqualTo(Scope.PROCESSING);
        assertThat(requested.get().purpose()).isEqualTo("transcription");
    }

    @Test void missingStatementCannotBeUsedToOmitAContributingInput() {
        assertThatThrownBy(() -> MediaDevDerivedLicenseSupport.finalizeOutputs(null, null,
                resolver(request -> new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), "authority")),
                null, List.of(source("output")), List.of(source("one"), source("two")),
                "media.dev.dub.mux.v1", "profile", "engine", "v1", Map.of()))
                .isInstanceOf(MediaDevRequestLedger.OutcomeUnknownException.class);
    }

    @Test void legacySingleUnattestedDerivativeDoesNotCreateALicense() {
        MediaDevDerivedLicenseSupport.finalizeOutputs(null, null,
                resolver(request -> new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), "authority")),
                null, List.of(source("output")), List.of(source("parent")),
                "transcription", "profile", "engine", "v1", Map.of());
    }
}
