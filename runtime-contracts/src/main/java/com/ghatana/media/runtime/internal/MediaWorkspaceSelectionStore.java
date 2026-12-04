package com.ghatana.media.runtime.internal;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;

import java.util.Optional;

/**
 * Internal DEV host preference for the latest workspace a verified user confirmed.
 *
 * <p>This value is context only. Consumers must re-resolve current Shared membership and current Media policy
 * before returning project data or performing an effect. Implementations persist only tenant, principal, and
 * workspace identifiers; identity credentials and authority evidence do not belong in this store.</p>
 */
public interface MediaWorkspaceSelectionStore {
    /** Replaces the confirmed workspace preference for this exact tenant/principal pair. */
    void replaceConfirmedSelection(Actor actor, String workspaceId);

    /** Returns the latest confirmed workspace preference for this exact tenant/principal pair, if present. */
    Optional<String> selectedWorkspace(Actor actor);
}
