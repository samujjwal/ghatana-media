package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectAccessDeniedException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Resolves only the project-backed source subset of a recorder request through the existing immutable project
 * owner. This does not resolve or admit the full recorder plan; scene-run and role-bound source authorities remain
 * separate required inputs.
 */
final class MediaCanonicalRenderProjectSourceResolver {
    static final class ResolutionFailure extends RuntimeException {
        private final String errorCode;

        ResolutionFailure(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        String errorCode() { return errorCode; }
    }

    private MediaCanonicalRenderProjectSourceResolver() { }

    /**
     * Exact project-owner evidence plus the revision's timeline-derived source subset. This is deliberately not a
     * complete recorder source manifest: capture receipts and role-bound narration, caption and credit sources have
     * separate owners and must be joined before a render job can be admitted.
     */
    record ProjectSourceSubset(
            Revision revision,
            TimelineSnapshot timelineSnapshot,
            List<RenderSourceArtifactVersionRef> orderedArtifactVersionRefs) {
        ProjectSourceSubset {
            Objects.requireNonNull(revision, "revision");
            Objects.requireNonNull(timelineSnapshot, "timelineSnapshot");
            orderedArtifactVersionRefs = List.copyOf(Objects.requireNonNull(
                    orderedArtifactVersionRefs, "orderedArtifactVersionRefs"));
            if (orderedArtifactVersionRefs.isEmpty()) {
                throw new IllegalArgumentException("project source subset must contain exact artifact versions");
            }
        }
    }

    static ProjectSourceSubset resolve(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requested,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectOwner) {
        Objects.requireNonNull(requested, "requested");
        Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(requested.tenantId())) {
            throw new ResolutionFailure("SOURCE_NOT_FOUND_OR_NOT_VISIBLE",
                    "project revision is not visible in the authenticated tenant");
        }
        if (projectOwner == null) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the existing project revision owner is unavailable");
        }

        final Revision revision;
        try {
            revision = projectOwner.revision(
                    authenticated.tenantId(), authenticated.principalId(), requested.projectId(), requested.revisionId());
        } catch (ProjectNotFoundException | ProjectAccessDeniedException hidden) {
            throw new ResolutionFailure("SOURCE_NOT_FOUND_OR_NOT_VISIBLE",
                    "the exact project revision is not available in the authenticated caller scope");
        } catch (RuntimeException unavailable) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the existing project revision owner could not resolve the exact revision");
        }
        if (!authenticated.tenantId().equals(revision.tenantId())
                || !requested.projectId().equals(revision.projectId())
                || !requested.revisionId().equals(revision.revisionId())) {
            throw new ResolutionFailure("SOURCE_NOT_FOUND_OR_NOT_VISIBLE",
                    "the project owner returned a revision outside the exact requested identity");
        }

        if (revision.timelines().size() != 1) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the exact project revision must contain exactly one timeline for this recorder binding");
        }

        TimelineSnapshot timelineSnapshot = revision.timelines().getFirst();
        List<RenderSourceArtifactVersionRef> orderedSources = new ArrayList<>();
        try {
            for (var clip : timelineSnapshot.graph().clips()) {
                var source = clip.source();
                orderedSources.add(new RenderSourceArtifactVersionRef(
                        revision.tenantId(), source.artifactId(), source.artifactVersionId()));
            }
        } catch (RuntimeException invalidSourceIdentity) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the project owner returned an invalid timeline source identity");
        }
        if (orderedSources.isEmpty()) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the exact project timeline contains no source artifact versions");
        }

        // The project owner establishes only this ordered immutable timeline subset. It does not establish the
        // complete recorder plan or any role-bound external/capture inputs.
        return new ProjectSourceSubset(revision, timelineSnapshot, orderedSources);
    }
}
