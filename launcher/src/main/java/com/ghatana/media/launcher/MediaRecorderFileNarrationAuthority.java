package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;
import java.util.Objects;

/** Internal recorder FILE lane. Artifact identity and current approved performance are independent requirements. */
final class MediaRecorderFileNarrationAuthority {
    @FunctionalInterface
    interface CurrentPerformanceApproval {
        boolean permits(AuthenticatedPrincipal actor, String projectId, String revisionId, String timelineVersion,
                        String purpose, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt);
    }

    private final MediaArtifactStore artifactOwner;
    private final CurrentPerformanceApproval approval;

    MediaRecorderFileNarrationAuthority(MediaArtifactStore artifactOwner, CurrentPerformanceApproval approval) {
        this.artifactOwner = Objects.requireNonNull(artifactOwner, "artifactOwner");
        this.approval = Objects.requireNonNull(approval, "approval");
    }

    boolean permits(AuthenticatedPrincipal actor, String projectId, String revisionId, String timelineVersion,
                    String purpose, Clip clip) {
        var selection = clip.fileNarrationSource();
        if (selection == null || !selection.purposeRef().equals(purpose)) return false;
        var audioRef = new MediaArtifactVersionReference(clip.source().artifactId(), clip.source().artifactVersionId());
        return artifactOwner.artifact(actor.tenantId(), audioRef)
                .filter(audio -> matchesExactOwner(audio, actor, audioRef)
                        && "audio/wav".equals(audio.contentType()) && selection.contentSha256().equals(audio.sha256()))
                .flatMap(audio -> artifactOwner.artifact(actor.tenantId(), selection.approvedScript())
                        .filter(script -> matchesExactOwner(script, actor, selection.approvedScript()))
                        .map(script -> {
                            Instant observedAt = Instant.now();
                            return script.expiresAt().isAfter(observedAt) && audio.expiresAt().isAfter(observedAt)
                                    && approval.permits(actor, projectId, revisionId, timelineVersion,
                                            purpose, clip, script, audio, observedAt);
                        }))
                .orElse(false);
    }

    private static boolean matchesExactOwner(MediaArtifact artifact, AuthenticatedPrincipal actor,
                                              MediaArtifactVersionReference expected) {
        return actor.tenantId().equals(artifact.tenantId()) && actor.principalId().equals(artifact.principalId())
                && expected.equals(MediaArtifactVersionReference.from(artifact));
    }
}
