package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;

import com.ghatana.media.production.timeline.ProjectTimelineEngine;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.Edit;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.CurrentRegisteredCreditAuthority;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaDevProjectTimelineStoreFactory;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectAccessDeniedException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.CanonicalProjectListContext;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListUnknown;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

/** DEV_ONLY host composition for owner-scoped durable project and timeline revision operations. */
public final class MediaDevProjectTimelineRuntime implements AutoCloseable {
    public static final String ENABLED = "MEDIA_PROJECT_TIMELINE_DEV_ENABLED";
    static final String EDIT_RECEIPT_ENABLED = "MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED";
    private final boolean editReceiptEnabled;
    private final ManagedProjectTimelineStore store;
    private final StoryboardSceneGraphResolver.Authority sceneGraphAuthority;
    private final StoryboardSceneGraphResolver.CandidateAuthority storyboardCandidateAuthority;
    private final StoryboardPlanner.ScenePlanAuthority storyboardPlanAuthority;
    private final StoryboardPlanner.ScenePlanReadAuthority storyboardPlanReadAuthority;
    private final StoryboardPlanner.ScenePlanReplayReadAuthority storyboardPlanReplayReadAuthority;
    private final ProjectTimelineEngine engine;
    private final AtomicBoolean closed = new AtomicBoolean();

    MediaDevProjectTimelineRuntime(ManagedProjectTimelineStore store) {
        this(store, false);
    }

    MediaDevProjectTimelineRuntime(ManagedProjectTimelineStore store, boolean editReceiptEnabled) {
        this.editReceiptEnabled = editReceiptEnabled;
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.sceneGraphAuthority = store instanceof StoryboardSceneGraphResolver.Authority authority
                ? authority : null;
        this.storyboardCandidateAuthority = store instanceof StoryboardSceneGraphResolver.CandidateAuthority authority
                ? authority : null;
        this.storyboardPlanAuthority = store instanceof StoryboardPlanner.ScenePlanAuthority authority
                ? authority : null;
        this.storyboardPlanReadAuthority = store instanceof StoryboardPlanner.ScenePlanReadAuthority authority
                ? authority : null;
        this.storyboardPlanReplayReadAuthority = store instanceof StoryboardPlanner.ScenePlanReplayReadAuthority authority
                ? authority : null;
        this.engine = new ProjectTimelineEngine(store);
    }

    /** Returns null when the explicit DEV_ONLY local timeline feature flag is absent. */
    public static MediaDevProjectTimelineRuntime compose(Map<String, String> environment) {
        boolean enabled = parseBoolean(environment.getOrDefault(ENABLED, "false"), ENABLED);
        if (!enabled) return null;
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(java.util.Locale.ROOT);
        if (!"dev".equals(profile) || !MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(environment)) {
            throw new IllegalArgumentException(
                    "DEV_ONLY project timeline runtime requires profile=dev and exactly one development auth mode "
                            + "(MEDIA_DEV_IDENTITY_ENABLED or MEDIA_OIDC_REQUIRED)");
        }
        List<MediaDevProjectTimelineStoreFactory> factories = ServiceLoader
                .load(MediaDevProjectTimelineStoreFactory.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(factory -> "postgresql-dev-project-timeline".equals(factory.factoryId()))
                .toList();
        if (factories.size() != 1) {
            throw new IllegalStateException("exactly one PostgreSQL DEV_ONLY project timeline store factory is required");
        }
        boolean receiptEnabled = parseBoolean(environment.getOrDefault(EDIT_RECEIPT_ENABLED, "false"),
                EDIT_RECEIPT_ENABLED);
        return new MediaDevProjectTimelineRuntime(factories.get(0).createDevOnly(Map.copyOf(environment)), receiptEnabled);
    }

    public String workspaceId(String tenantId, String principalId) {
        ensureOpen();
        return developmentWorkspaceId(actor(tenantId, principalId));
    }

    public Created createProject(String tenantId, String principalId, String selectedWorkspaceId,
                                 String title, String requestId) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        String workspaceId = developmentWorkspaceId(actor);
        if (!workspaceId.equals(selectedWorkspaceId)) {
            throw new SecurityException("selected workspace is not the authenticated owner's DEV_ONLY workspace");
        }
        return engine.createProject(actor, workspaceId, title, requestId);
    }

    public Project project(String tenantId, String principalId, String projectId) {
        ensureOpen();
        try {
            return engine.project(actor(tenantId, principalId), projectId);
        } catch (ProjectAccessDeniedException foreignOwner) {
            throw new ProjectNotFoundException();
        } catch (IllegalStateException scopeMismatch) {
            if ("project timeline store returned a project outside the requested identity scope"
                    .equals(scopeMismatch.getMessage())) {
                throw new ProjectNotFoundException();
            }
            throw scopeMismatch;
        }
    }

    /** Lists metadata only inside this verified local principal's deterministic private DEV workspace. */
    public ProjectListResult listProjects(String tenantId, String principalId, String selectedWorkspaceId,
                                          String pageToken) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        String authorizedWorkspace = developmentWorkspaceId(actor);
        if (!authorizedWorkspace.equals(selectedWorkspaceId)) {
            return new ProjectListUnknown("media.operation-slice.list-projects", "UNKNOWN_OBSERVATION",
                    "AUTHORITY_UNAVAILABLE");
        }
        return engine.listProjects(actor, authorizedWorkspace, pageToken);
    }

    /** Canonical host query; the caller must supply freshly resolved Shared membership on every page. */
    ProjectListResult listCanonicalProjects(CanonicalProjectListContext context, String pageToken) {
        ensureOpen();
        if (context == null || !(store instanceof MediaWorkspaceSelectionStore)) {
            return new ProjectListUnknown("media.operation-slice.list-projects", "UNKNOWN_OBSERVATION",
                    "AUTHORITY_UNAVAILABLE");
        }
        return engine.listProjects(context, pageToken);
    }

    /** The selection SPI is unavailable on non-DEV store implementations. */
    java.util.Optional<MediaWorkspaceSelectionStore> workspaceSelectionStore() {
        ensureOpen();
        return store instanceof MediaWorkspaceSelectionStore selectionStore
                ? java.util.Optional.of(selectionStore) : java.util.Optional.empty();
    }

    public Revision currentRevision(String tenantId, String principalId, String projectId) {
        ensureOpen();
        return engine.currentRevision(actor(tenantId, principalId), projectId);
    }

    /** Exact metadata observation only; unsupported local stores produce UNKNOWN without partial state. */
    public StoryboardSceneGraphResolver.Result resolveSceneGraphs(String tenantId, String principalId,
            StoryboardSceneGraphResolver.Request request) {
        ensureOpen();
        if (sceneGraphAuthority == null) {
            return StoryboardSceneGraphResolver.negative(StoryboardSceneGraphResolver.Resolution.UNKNOWN,
                    java.time.Instant.now());
        }
        return sceneGraphAuthority.resolve(actor(tenantId, principalId), request);
    }

    StoryboardSceneGraphResolver.CandidateResult resolveStoryboardCandidate(String tenantId, String principalId,
            StoryboardSceneGraphResolver.CandidateRequest request) {
        ensureOpen();
        if (storyboardCandidateAuthority == null) {
            return StoryboardSceneGraphResolver.negativeCandidate(StoryboardSceneGraphResolver.Resolution.UNKNOWN,
                    java.time.Instant.now());
        }
        return storyboardCandidateAuthority.resolveCandidate(actor(tenantId, principalId), request);
    }

    StoryboardPlanner.ScenePlanAuthority storyboardPlanAuthority() {
        ensureOpen();
        if (storyboardPlanAuthority == null) {
            throw new StoryboardPlanner.ScenePlanAuthorityProtocolException(
                    "durable DEV storyboard append authority is unavailable");
        }
        return storyboardPlanAuthority;
    }

    StoryboardPlanner.SavedPlan readStoryboardPlan(String tenantId, String principalId, String projectId,
            String scenePlanId, String semanticVersion) {
        ensureOpen();
        if (storyboardPlanReadAuthority == null) {
            throw new StoryboardPlanner.ScenePlanAuthorityProtocolException(
                    "durable DEV storyboard readback authority is unavailable");
        }
        return storyboardPlanReadAuthority.read(actor(tenantId, principalId), projectId, scenePlanId, semanticVersion);
    }

    StoryboardPlanner.SavedPlan findStoryboardReplay(String tenantId, String principalId,
            StoryboardPlanner.ScenePlan plan, String expectedProjectHeadRevisionId,
            String expectedParentSemanticVersion, String requestId) {
        ensureOpen();
        if (storyboardPlanReplayReadAuthority == null) return null;
        return storyboardPlanReplayReadAuthority.findExactReplay(actor(tenantId, principalId), plan,
                expectedProjectHeadRevisionId, expectedParentSemanticVersion, requestId);
    }

    ProjectTimelineEngine storyboardTimelineEngine() {
        ensureOpen();
        return engine;
    }

    public Revision revision(String tenantId, String principalId, String projectId, String revisionId) {
        ensureOpen();
        return engine.revision(actor(tenantId, principalId), projectId, revisionId);
    }

    public Revision createTimeline(String tenantId, String principalId, String projectId,
                                   String expectedHeadRevisionId, String timelineId) {
        ensureOpen();
        return engine.createTimeline(actor(tenantId, principalId), projectId, expectedHeadRevisionId, timelineId);
    }

    public Revision createTimeline(String tenantId, String principalId, String projectId,
                                   String expectedHeadRevisionId, String timelineId, String requestId) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.createTimeline(actor, projectId, expectedHeadRevisionId, timelineId, requestId);
    }

    public Revision editTimeline(String tenantId, String principalId, String projectId, String timelineId,
                                 String expectedHeadRevisionId, List<Edit> edits) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.edit(actor, projectId, timelineId, expectedHeadRevisionId, edits);
    }

    public Revision editTimeline(String tenantId, String principalId, String projectId, String timelineId,
                                 String expectedHeadRevisionId, List<Edit> edits, String requestId) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId);
    }

    Revision editTimeline(String tenantId, String principalId, String projectId, String timelineId,
                          String expectedHeadRevisionId, List<Edit> edits, String requestId,
                          String requestFingerprintBinding) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId,
                requestFingerprintBinding);
    }

    Revision attachRegisteredCredit(String tenantId, String principalId, String projectId, String timelineId,
                                    String expectedHeadRevisionId, Clip credit, String requestId,
                                    CurrentRegisteredCreditAuthority authority) {
        ensureOpen();
        return engine.attachRegisteredCredit(actor(tenantId, principalId), projectId, timelineId,
                expectedHeadRevisionId, credit, requestId, authority);
    }

    boolean editReceiptEnabled() { return editReceiptEnabled; }

    Revision bindSceneGraphs(String tenantId, String principalId, ProjectSceneGraphBinding.Request request,
                             ProjectSceneGraphBinding.CurrentSourceAuthority rights) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, request.projectId());
        if (!(store instanceof ProjectSceneGraphBinding.Authority authority)) {
            throw new IllegalStateException("project SceneGraph owner is unavailable");
        }
        return authority.bind(actor, request, rights);
    }

    Revision readEditReceipt(String tenantId, String principalId, String projectId, String timelineId,
                             String expectedHeadRevisionId, List<Edit> edits, String requestId) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.readEditReceipt(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId);
    }

    Revision readTimelineCreateReceipt(String tenantId, String principalId, String projectId,
                                       String expectedHeadRevisionId, String timelineId, String requestId) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.readTimelineCreateReceipt(actor, projectId, expectedHeadRevisionId, timelineId, requestId);
    }

    Revision readEditReceipt(String tenantId, String principalId, String projectId, String timelineId,
                             String expectedHeadRevisionId, List<Edit> edits, String requestId,
                             String requestFingerprintBinding) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        return engine.readEditReceipt(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId,
                requestFingerprintBinding);
    }

    private void requireDevWorkspaceOwner(Actor actor, String projectId) {
        Project project = engine.project(actor, projectId);
        if (!actor.principalId().equals(project.ownerPrincipalId())
                || !developmentWorkspaceId(actor).equals(project.workspaceId())) {
            throw new ProjectNotFoundException();
        }
    }

    public Revision restoreRevision(String tenantId, String principalId, String projectId,
                                    String expectedHeadRevisionId, String targetRevisionId) {
        ensureOpen();
        return engine.restore(actor(tenantId, principalId), projectId, expectedHeadRevisionId, targetRevisionId);
    }

    public Revision restoreRevision(String tenantId, String principalId, String projectId,
                                    String expectedHeadRevisionId, String targetRevisionId, String requestId) {
        ensureOpen();
        return engine.restore(actor(tenantId, principalId), projectId, expectedHeadRevisionId, targetRevisionId, requestId);
    }

    Revision restoreRevision(String tenantId, String principalId, String projectId, String expectedHeadRevisionId,
                             String targetRevisionId, String requestId,
                             java.util.function.Consumer<Revision> validateTarget) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        // Generic route restores validate the owner-scoped immutable target before receipt replay so an old receipt
        // cannot bypass their current workspace correspondence check. The fingerprint-bound J-19 overload below lets
        // the timeline owner reconcile an exact receipt before invoking its new-effect validator.
        Revision target = engine.revision(actor, projectId, targetRevisionId);
        validateTarget.accept(target);
        return engine.restore(actor, projectId, expectedHeadRevisionId, targetRevisionId, requestId);
    }

    Revision restoreRevision(String tenantId, String principalId, String projectId, String expectedHeadRevisionId,
                             String targetRevisionId, String requestId, String requestFingerprintBinding,
                             java.util.function.Consumer<Revision> validateTarget) {
        ensureOpen();
        Actor actor = actor(tenantId, principalId);
        requireDevWorkspaceOwner(actor, projectId);
        // Let the owner resolve the durable command receipt first. The validator runs only for a new restore effect;
        // an exact replay must remain readable after the restored source's use rights later expire.
        return engine.restore(actor, projectId, expectedHeadRevisionId, targetRevisionId, requestId,
                validateTarget, requestFingerprintBinding);
    }

    public static String developmentWorkspaceId(String tenantId, String principalId) {
        return developmentWorkspaceId(actor(tenantId, principalId));
    }

    private static String developmentWorkspaceId(Actor actor) {
        try {
            byte[] identity = (actor.tenantId() + "\u0000" + actor.principalId()).getBytes(StandardCharsets.UTF_8);
            String scope = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity), 0, 16);
            return "dev-workspace." + scope;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static Actor actor(String tenantId, String principalId) { return new Actor(tenantId, principalId); }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("DEV_ONLY project timeline runtime is closed");
    }

    @Override public void close() { if (closed.compareAndSet(false, true)) store.close(); }

    private static boolean parseBoolean(String value, String key) {
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }
}
