package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectTimelineEngine.RegisteredCreditUse;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;
import java.util.Optional;

/** Optional installed DEV host extension. Availability grants no permission to use any source. */
public interface MediaDevRecorderSourceOwnerProvider {
    /** All provisioned ports can currently reach their owner services. */
    boolean ready();

    /** A provider may supply only the owner ports it serves. Absent ports cannot authorize those source types. */
    Ports ports();

    /** Supplies current consent readback to providers that authorize voice or likeness sources. */
    default Ports ports(RightsConsentResolver currentRights) { return ports(); }

    record Ports(CaptureReceipts capture, RegisteredCredits credit, FileNarration narration, RegisteredCaptions caption) { }

    @FunctionalInterface
    interface CaptureReceipts {
        Optional<CaptureFinalizationReceipt> find(CaptureAttemptIdentity attempt, String receiptRef,
                MediaArtifactVersionReference artifact, AuthenticatedPrincipal reader, String purposeRef);
    }

    interface RegisteredCredits {
        /** Resolve the exact original private registration request from the current owner. */
        Optional<MediaRecorderCreditRegistration.Request> registrationRequest(
                AuthenticatedPrincipal reader, Revision authoredRevision, TimelineSnapshot timeline, Clip clip);

        boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader, MediaRecorderCreditRegistration.Request request,
                        Instant observedAt);

        /** Exact-output overload used by canonical render; legacy hosts remain source-compatible. */
        default boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader,
                                MediaRecorderCreditRegistration.Request request,
                                MediaArtifactVersionReference exactOutputArtifact, Instant observedAt) {
            return permits(use, reader, request, observedAt);
        }

        /** Exact occurrence overload for providers that bind registration authorization to one timeline clip. */
        default boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader,
                                MediaRecorderCreditRegistration.Request request, Clip exactClip,
                                MediaArtifactVersionReference exactOutputArtifact, Instant observedAt) {
            return permits(use, reader, request, exactOutputArtifact, observedAt);
        }
    }

    @FunctionalInterface
    interface FileNarration {
        boolean permits(AuthenticatedPrincipal reader, String workspaceId, String projectId,
                        String revisionId, String timelineVersion,
                        String purposeRef, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt);

        default boolean permitsCurrentSourceRights(AuthenticatedPrincipal reader, String workspaceId, String projectId,
                String revisionId, String timelineVersion, String purposeRef, Clip clip,
                MediaArtifact script, MediaArtifact audio, Instant observedAt) {
            return permits(reader, workspaceId, projectId, revisionId, timelineVersion, purposeRef,
                    clip, script, audio, observedAt);
        }

        default Process startWithPermit(java.util.List<com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.DispatchBinding> bindings,
                                        com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.CurrentDispatchCheck currentCheck,
                                        com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.ProcessStarter starter)
                throws java.io.IOException {
            throw new SecurityException("FILE narration dispatch permit is unavailable");
        }
    }

    /** Immutable owner-selected occurrence and the purpose for which its registered caption is needed. */
    record CaptionSourceUse(String projectId, String revisionId, String timelineId, String timelineSemanticVersionId,
                            String clipId, String purposeRef) { }

    @FunctionalInterface
    interface RegisteredCaptions {
        boolean permits(AuthenticatedPrincipal reader, CaptionSourceUse use, MediaArtifact exactCaption);
    }
}
