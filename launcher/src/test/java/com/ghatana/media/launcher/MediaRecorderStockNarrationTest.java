package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MediaRecorderStockNarrationTest {
    private static final String PURPOSE = "media.recording.render";

    @Test void requiresCurrentExactCatalogLicenseAndNeverAssertsHumanConsent() {
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("tenant", "owner", now);
        var audio = audio(MediaRecorderStockNarration.SHA256, now);
        var provenance = new VerifiedLicenseProvenance(MediaRecorderStockNarration.CATALOG_ID, "1.0", "owner",
                "workspace", "generator", "Ghatana Media", "CC0-1.0", "1.0", "https://example.test/source",
                "a".repeat(64), Set.of("b".repeat(64)), "", audio.sha256(), "repo:license",
                "c".repeat(64), "Stock synthetic voice", Set.of(PURPOSE));
        var license = new Attestation("tenant", "license", "audio", "version", audio.sha256(), "registrar",
                now.minusSeconds(1), StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "catalog",
                "", "", now.plusSeconds(60), AttestationOrigin.VERIFIED_LICENSE, provenance);
        var record = new AttestationRecord(license, null, null);
        assertThat(MediaRecorderStockNarration.rightsScope(audio, PURPOSE)).isEqualTo(Scope.PROCESSING);
        assertThat(MediaRecorderStockNarration.verified(record, actor, audio, PURPOSE, now)).isTrue();
        assertThat(MediaRecorderStockNarration.verified(record, actor, audio, PURPOSE, now.plusSeconds(61))).isFalse();
        assertThat(MediaRecorderStockNarration.verified(record, actor, audio, "other", now)).isFalse();
        assertThat(MediaRecorderStockNarration.verified(record,
                new AuthenticatedPrincipal("tenant", "other", now), audio, PURPOSE, now)).isFalse();
        assertThat(MediaRecorderStockNarration.verified(record, actor, audio("d".repeat(64), now), PURPOSE, now)).isFalse();
        assertThat(MediaRecorderStockNarration.rightsScope(audio("d".repeat(64), now), PURPOSE))
                .isEqualTo(Scope.VOICE_OR_LIKENESS_USE);
        var human = new Attestation("tenant", "human", "audio", "version", audio.sha256(), "owner", now,
                StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "declaration", "", "", now.plusSeconds(60));
        assertThat(MediaRecorderStockNarration.verified(new AttestationRecord(human, null, null),
                actor, audio, PURPOSE, now)).isFalse();
    }

    @Test void generatedGeometryNarrationRequiresItsOwnCatalogEntry() {
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("tenant", "owner", now);
        var audio = audio("450070d6ce6ac33471c4bf680bf9b32b597e4773c181166fbaae1fc9e24f11a8", now);
        for (String catalogId : Set.of(MediaRecorderStockNarration.CATALOG_ID,
                "media-verified-generated-j06-recorder-narration-v1")) {
            var provenance = new VerifiedLicenseProvenance(catalogId, "1.0", "owner", "workspace", "generator",
                    "Ghatana Media", "CC0-1.0", "1.0", "https://example.test/source", "a".repeat(64),
                    Set.of("b".repeat(64)), "", audio.sha256(), "repo:license", "c".repeat(64), "stock", Set.of(PURPOSE));
            var license = new Attestation("tenant", "license", "audio", "version", audio.sha256(), "registrar",
                    now.minusSeconds(1), StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "catalog",
                    "", "", now.plusSeconds(60), AttestationOrigin.VERIFIED_LICENSE, provenance);
            assertThat(MediaRecorderStockNarration.verified(new AttestationRecord(license, null, null), actor,
                    audio, PURPOSE, now)).isEqualTo(catalogId.contains("j06"));
        }
    }

    private static MediaArtifact audio(String sha, Instant now) {
        return new MediaArtifact("tenant", "owner", "audio", "version", "stock.wav", "audio/wav", 64, sha,
                "store", "INTERNAL", now, now.plusSeconds(120), Map.of());
    }
}
