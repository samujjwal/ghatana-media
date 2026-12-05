package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;

/**
 * Source-bound descriptor for the PXD-291 development candidate. This is request-shape metadata only: it carries no
 * provider configuration digest, qualification, destination approval, source authority, or runtime admission.
 */
final class MediaDevTranscodeProfileCatalog {
    static final Candidate PXD_291_FLAC_8KHZ_MONO = new Candidate(
            "media.dev.transcode.flac-8khz-mono",
            "1",
            "delivery-profile:media.dev.transcode.flac-8khz-mono:1",
            "accepted-media-artifact",
            "audio/wav",
            "flac",
            "flac",
            "audio/flac",
            8_000,
            1,
            "delivery-destination:media.dev.private-artifact-registration:1",
            "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION",
            ApprovalState.PENDING,
            QualificationState.NOT_EVALUATED,
            RuntimeAdmission.NOT_ADMITTED);

    enum ApprovalState { PENDING }
    enum QualificationState { NOT_EVALUATED }
    enum RuntimeAdmission { NOT_ADMITTED }

    record Candidate(
            String profileId,
            String profileVersion,
            String deliveryProfileRef,
            String sourceKind,
            String sourceContentType,
            String container,
            String codec,
            String outputContentType,
            int sampleRateHz,
            int channels,
            String destinationRef,
            String destinationClassification,
            ApprovalState ownerApproval,
            QualificationState qualification,
            RuntimeAdmission runtimeAdmission) {

        void requireRequest(MediaTranscodeSubmissionSnapshot.Inputs inputs) {
            if (!sourceKind.equals(inputs.sourceKind())) {
                throw new IllegalArgumentException("PXD-291 requires one accepted-media-artifact source");
            }
            if (!profileId.equals(inputs.profileId()) || !profileVersion.equals(inputs.profileVersion())
                    || !deliveryProfileRef.equals(inputs.deliveryProfileRef())) {
                throw new IllegalArgumentException("PXD-291 requires the exact candidate profile identity and reference");
            }
            if (!destinationRef.equals(inputs.destinationRef())) {
                throw new IllegalArgumentException("PXD-291 requires the exact private registration destination");
            }
            if (inputs.sourceRef() != null && !inputs.source().canonicalRef().equals(inputs.sourceRef())) {
                throw new IllegalArgumentException(
                        "PXD-291 sourceRef must identify the selected immutable source version");
            }
            if (!inputs.expectedSourceVersionRefs().equals(java.util.List.of(inputs.source().canonicalRef()))) {
                throw new IllegalArgumentException("PXD-291 source version references must equal the selected immutable source version");
            }
        }
    }

    private MediaDevTranscodeProfileCatalog() { }
}
