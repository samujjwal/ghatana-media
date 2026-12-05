package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.DispatchBinding;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.CurrentDispatchCheck;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.ProcessStarter;

/** Internal recorder FILE lane. Artifact identity and current approved performance are independent requirements. */
final class MediaRecorderFileNarrationAuthority {
    @FunctionalInterface
    interface CurrentPerformanceApproval {
        boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId,
                        String revisionId, String timelineVersion,
                        String purpose, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt);

        default boolean permitsCurrentSourceRights(AuthenticatedPrincipal actor, String workspaceId, String projectId,
                String revisionId, String timelineVersion, String purpose,
                Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt) {
            return permits(actor, workspaceId, projectId, revisionId, timelineVersion, purpose,
                    clip, script, audio, observedAt);
        }
    }

    @FunctionalInterface
    interface DispatchApproval {
        Process start(List<DispatchBinding> bindings, CurrentDispatchCheck currentCheck,
                      ProcessStarter starter) throws IOException;
    }

    private final MediaArtifactStore artifactOwner;
    private final CurrentPerformanceApproval approval;
    private final DispatchApproval dispatchApproval;

    MediaRecorderFileNarrationAuthority(MediaArtifactStore artifactOwner, CurrentPerformanceApproval approval) {
        this(artifactOwner, approval, (bindings, currentCheck, starter) -> {
            throw new SecurityException("FILE narration dispatch permit is unavailable");
        });
    }

    MediaRecorderFileNarrationAuthority(MediaArtifactStore artifactOwner, CurrentPerformanceApproval approval,
                                        DispatchApproval dispatchApproval) {
        this.artifactOwner = Objects.requireNonNull(artifactOwner, "artifactOwner");
        this.approval = Objects.requireNonNull(approval, "approval");
        this.dispatchApproval = Objects.requireNonNull(dispatchApproval, "dispatchApproval");
    }

    Process startWithPermit(AuthenticatedPrincipal actor, String workspaceId, String projectId,
            String revisionId, String timelineVersion, List<Clip> clips, ProcessStarter starter) throws IOException {
        if (actor == null || clips == null || clips.isEmpty() || starter == null) {
            throw new SecurityException("FILE narration dispatch permit is unavailable");
        }
        List<DispatchBinding> bindings = new ArrayList<>();
        for (Clip clip : clips) {
            var source = clip == null ? null : clip.fileNarrationSource();
            if (source == null) throw new SecurityException("FILE narration dispatch permit is unavailable");
            var audioRef = new MediaArtifactVersionReference(clip.source().artifactId(), clip.source().artifactVersionId());
            MediaArtifact audio = artifactOwner.artifact(actor.tenantId(), audioRef)
                    .filter(value -> matchesExactOwner(value, actor, audioRef))
                    .orElseThrow(() -> new SecurityException("exact FILE narration audio is unavailable"));
            MediaArtifact script = artifactOwner.artifact(actor.tenantId(), source.approvedScript())
                    .filter(value -> matchesExactOwner(value, actor, source.approvedScript()))
                    .orElseThrow(() -> new SecurityException("exact FILE narration script is unavailable"));
            Instant observedAt = Instant.now();
            if (!script.expiresAt().isAfter(observedAt) || !audio.expiresAt().isAfter(observedAt)
                    || !approval.permits(actor, workspaceId, projectId, revisionId, timelineVersion,
                            source.purposeRef(), clip, script, audio, observedAt)) {
                throw new SecurityException("current FILE narration approval is unavailable");
            }
            bindings.add(new DispatchBinding(actor, workspaceId, projectId, revisionId, timelineVersion,
                    source.purposeRef(), clip, script, audio, observedAt));
        }
        List<DispatchBinding> exactBindings = List.copyOf(bindings);
        return dispatchApproval.start(exactBindings, () -> exactBindings.stream().allMatch(binding -> {
            Instant observedAt = Instant.now();
            return binding.script().expiresAt().isAfter(observedAt) && binding.audio().expiresAt().isAfter(observedAt)
                    && approval.permitsCurrentSourceRights(binding.actor(), binding.workspaceId(), binding.projectId(),
                            binding.revisionId(), binding.timelineVersion(), binding.purpose(), binding.clip(),
                            binding.script(), binding.audio(), observedAt);
        }), starter);
    }

    boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId,
                    String revisionId, String timelineVersion,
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
                                    && approval.permits(actor, workspaceId, projectId, revisionId, timelineVersion,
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
