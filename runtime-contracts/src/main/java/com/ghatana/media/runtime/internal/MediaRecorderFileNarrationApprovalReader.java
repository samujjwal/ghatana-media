package com.ghatana.media.runtime.internal;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;

/** Current owner readback for the exact FILE narration performance and voice-rights tuple. */
public interface MediaRecorderFileNarrationApprovalReader extends AutoCloseable {
    /** True only while the owner can perform authoritative current readbacks. */
    boolean ready();

    /** Rechecks current approval for the exact actor, timeline, purpose, clip, script and audio. */
    boolean permits(AuthenticatedPrincipal actor, String projectId, String revisionId, String timelineVersion,
                    String purpose, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt);

    @Override
    void close();
}
