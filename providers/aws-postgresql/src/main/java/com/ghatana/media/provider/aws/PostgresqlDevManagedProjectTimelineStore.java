package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListQuery;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Internal DEV-only managed-store composition; canonical project stores never expose workspace preferences. */
final class PostgresqlDevManagedProjectTimelineStore
        implements ManagedProjectTimelineStore, MediaWorkspaceSelectionStore,
        StoryboardSceneGraphResolver.Authority, StoryboardSceneGraphResolver.CandidateAuthority,
        ProjectSceneGraphBinding.Authority,
        StoryboardPlanner.ScenePlanAuthority, StoryboardPlanner.ScenePlanReadAuthority,
        StoryboardPlanner.ScenePlanReplayReadAuthority {
    private final PostgresqlProjectTimelineStore timelineStore;
    private final PostgresqlDevWorkspaceSelectionStore workspaceSelections;

    PostgresqlDevManagedProjectTimelineStore(
            PostgresqlProjectTimelineStore timelineStore,
            PostgresqlDevWorkspaceSelectionStore workspaceSelections) {
        this.timelineStore = Objects.requireNonNull(timelineStore, "timelineStore");
        this.workspaceSelections = Objects.requireNonNull(workspaceSelections, "workspaceSelections");
    }

    @Override
    public Created create(Actor actor, String workspaceId, String title, String requestId,
                          String projectId, String initialRevisionId) {
        return timelineStore.create(actor, workspaceId, title, requestId, projectId, initialRevisionId);
    }

    @Override public Project project(Actor actor, String projectId) { return timelineStore.project(actor, projectId); }
    @Override public Revision revision(Actor actor, String projectId, String revisionId) {
        return timelineStore.revision(actor, projectId, revisionId);
    }
    @Override public Revision commit(Actor actor, String projectId, String expectedHeadRevisionId,
                                     String newRevisionId, List<TimelineSnapshot> timelines) {
        return timelineStore.commit(actor, projectId, expectedHeadRevisionId, newRevisionId, timelines);
    }
    @Override public ProjectListResult listProjects(ProjectListQuery query) { return timelineStore.listProjects(query); }
    @Override public StoryboardSceneGraphResolver.Result resolve(Actor actor,
            StoryboardSceneGraphResolver.Request request) {
        return timelineStore.resolve(actor, request);
    }
    @Override public StoryboardSceneGraphResolver.CandidateResult resolveCandidate(Actor actor,
            StoryboardSceneGraphResolver.CandidateRequest request) {
        return timelineStore.resolveCandidate(actor, request);
    }
    @Override public Revision bind(Actor actor, ProjectSceneGraphBinding.Request request,
                                   ProjectSceneGraphBinding.CurrentSourceAuthority rights) {
        return timelineStore.bind(actor, request, rights);
    }
    @Override public StoryboardPlanner.SavedPlan append(Actor actor, StoryboardPlanner.ScenePlan plan,
            String expectedProjectHeadRevisionId, String expectedParentSemanticVersion, String requestId) {
        return timelineStore.append(actor, plan, expectedProjectHeadRevisionId,
                expectedParentSemanticVersion, requestId);
    }
    StoryboardPlanner.SavedPlan readStoryboardPlan(Actor actor, String projectId,
            String scenePlanId, String semanticVersion) {
        return timelineStore.readStoryboardPlan(actor, projectId, scenePlanId, semanticVersion);
    }
    @Override public StoryboardPlanner.SavedPlan read(Actor actor, String projectId,
            String scenePlanId, String semanticVersion) {
        return timelineStore.readStoryboardPlan(actor, projectId, scenePlanId, semanticVersion);
    }
    @Override public StoryboardPlanner.SavedPlan findExactReplay(Actor actor, StoryboardPlanner.ScenePlan plan,
            String expectedProjectHeadRevisionId, String expectedParentSemanticVersion, String requestId) {
        return timelineStore.findExactReplay(actor, plan, expectedProjectHeadRevisionId,
                expectedParentSemanticVersion, requestId);
    }
    @Override public Revision replayCommand(Actor actor, String projectId, String canonicalOperationRef,
                                             String requestId, String requestFingerprint) {
        return timelineStore.replayCommand(actor, projectId, canonicalOperationRef, requestId, requestFingerprint);
    }
    @Override public Revision commitCommand(Actor actor, String projectId, String expectedHeadRevisionId,
                                             String canonicalOperationRef, String requestId,
                                             String requestFingerprint, String newRevisionId,
                                             List<TimelineSnapshot> timelines) {
        return timelineStore.commitCommand(actor, projectId, expectedHeadRevisionId, canonicalOperationRef,
                requestId, requestFingerprint, newRevisionId, timelines);
    }

    @Override public void replaceConfirmedSelection(Actor actor, String workspaceId) {
        workspaceSelections.replaceConfirmedSelection(actor, workspaceId);
    }

    @Override public Optional<String> selectedWorkspace(Actor actor) {
        return workspaceSelections.selectedWorkspace(actor);
    }

    @Override public void close() { timelineStore.close(); }
}
