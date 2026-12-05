package com.ghatana.media.runtime.internal;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;
import java.io.IOException;
import java.util.List;
import java.util.Objects;

/** Current owner readback for the exact FILE narration performance and voice-rights tuple. */
public interface MediaRecorderFileNarrationApprovalReader extends AutoCloseable {
    record DispatchBinding(AuthenticatedPrincipal actor, String workspaceId, String projectId, String revisionId,
            String timelineVersion, String purpose, Clip clip, MediaArtifact script, MediaArtifact audio,
            Instant observedAt) {
        public DispatchBinding {
            Objects.requireNonNull(actor); Objects.requireNonNull(workspaceId); Objects.requireNonNull(projectId);
            Objects.requireNonNull(revisionId); Objects.requireNonNull(timelineVersion); Objects.requireNonNull(purpose);
            Objects.requireNonNull(clip); Objects.requireNonNull(script); Objects.requireNonNull(audio);
            Objects.requireNonNull(observedAt);
            if (clip.fileNarrationSource() == null) throw new IllegalArgumentException("FILE narration clip required");
        }
    }

    @FunctionalInterface
    interface ProcessStarter { Process start() throws IOException; }

    @FunctionalInterface
    interface CurrentDispatchCheck { boolean stillCurrent(); }

    /** True only while the owner can perform authoritative current readbacks. */
    boolean ready();

    /** Rechecks current approval for the exact actor, timeline, purpose, clip, script and audio. */
    boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId, String revisionId, String timelineVersion,
                    String purpose, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt);

    /** Starts the encoder while all exact approval rows are locked against revocation. Default is fail closed. */
    default Process startWithPermit(List<DispatchBinding> bindings, CurrentDispatchCheck currentCheck,
                                    ProcessStarter starter) throws IOException {
        throw new SecurityException("FILE narration dispatch permit is unavailable");
    }

    @Override
    void close();
}
