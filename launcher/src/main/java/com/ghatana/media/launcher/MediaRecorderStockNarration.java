package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.time.Instant;
import java.util.Map;

/** Exact cataloged stock narration. No human voice consent is asserted. */
final class MediaRecorderStockNarration {
    static final String CATALOG_ID = "media-verified-generated-j18-narration-v1";
    static final String SHA256 = "8a498be225f2e634f800f15fabcbb62773099a31617d5cd2f17dfa6dab0f1662";
    private static final Map<String, String> CATALOG_BY_SHA = Map.of(
            SHA256, CATALOG_ID,
            "450070d6ce6ac33471c4bf680bf9b32b597e4773c181166fbaae1fc9e24f11a8",
            "media-verified-generated-j06-recorder-narration-v1");

    private MediaRecorderStockNarration() { }

    static Scope rightsScope(MediaArtifact audio, String purpose) {
        if (!CATALOG_BY_SHA.containsKey(audio.sha256())) return Scope.VOICE_OR_LIKENESS_USE;
        if (!"audio/wav".equals(audio.contentType())
                || !MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE.equals(purpose)) return null;
        return Scope.PROCESSING;
    }

    /** Require the existing verified catalog registration for this exact owner and content. */
    static boolean verified(AttestationRecord record, AuthenticatedPrincipal actor, MediaArtifact audio,
                            String purpose, Instant now) {
        if (record == null || actor == null || audio == null || now == null
                || rightsScope(audio, purpose) != Scope.PROCESSING || !record.admits(Scope.PROCESSING, now)) return false;
        var attestation = record.attestation();
        var provenance = attestation.verifiedLicenseProvenance();
        return attestation.origin() == AttestationOrigin.VERIFIED_LICENSE
                && attestation.statementKind() == StatementKind.MEDIA_RIGHTS
                && actor.tenantId().equals(attestation.tenantId())
                && audio.artifactId().equals(attestation.artifactId())
                && audio.versionId().equals(attestation.artifactVersion())
                && audio.sha256().equals(attestation.contentSha256())
                && actor.tenantId().equals(audio.tenantId()) && actor.principalId().equals(audio.principalId())
                && provenance != null && CATALOG_BY_SHA.get(audio.sha256()).equals(provenance.catalogEntryId())
                && actor.principalId().equals(provenance.artifactOwnerPrincipalId())
                && audio.sha256().equals(provenance.preparedArtifactSha256())
                && provenance.allowedProcessingPurposes().contains(purpose);
    }
}
