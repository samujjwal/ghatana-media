package com.ghatana.media.production.timeline;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Applies deterministic graph edits and commits project revision changes through the store's CAS boundary. */
public final class ProjectTimelineEngine {
    private static final int MAX_EDIT_OPERATIONS = 10_000;
    private static final String PROJECT_UPDATE_OPERATION = "media.operation.capability.media-project-update";
    private static final String PROJECT_RESTORE_OPERATION = "media.operation.capability.media-project-restore";
    private static final String PROJECT_LIST_OPERATION = "media.operation-slice.list-projects";
    private static final Duration MEMBERSHIP_MAX_CHECK_AGE = Duration.ofSeconds(30);
    private static final Duration MEMBERSHIP_ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);
    private static final String REVISION_SCOPE_MISMATCH =
            "project timeline store returned a revision outside the requested identity scope";
    private static final String PROJECT_SCOPE_MISMATCH =
            "project timeline store returned a project outside the requested identity scope";
    private final ProjectTimelineStore store;
    private final Supplier<String> ids;
    private final Clock clock;

    public ProjectTimelineEngine(ProjectTimelineStore store) {
        this(store, () -> java.util.UUID.randomUUID().toString(), Clock.systemUTC());
    }

    public ProjectTimelineEngine(ProjectTimelineStore store, Supplier<String> ids) {
        this(store, ids, Clock.systemUTC());
    }

    public ProjectTimelineEngine(ProjectTimelineStore store, Supplier<String> ids, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Created createProject(Actor actor, String workspaceId, String title, String requestId) {
        Objects.requireNonNull(actor, "actor");
        requireCreateProjectRequestId(requestId);
        String selectedWorkspaceId = requireSelectedWorkspaceId(workspaceId);
        String selectedTitle = requiredProjectTitle(title);
        String requestedProjectId = nextId();
        String requestedInitialRevisionId = nextId();
        Created created = store.create(actor, selectedWorkspaceId, selectedTitle, requestId,
                requestedProjectId, requestedInitialRevisionId);
        if (created == null || created.project() == null) {
            throw new IllegalStateException(PROJECT_SCOPE_MISMATCH);
        }
        Project project = created.project();
        if (!Objects.equals(actor.tenantId(), project.tenantId())
                || !Objects.equals(selectedWorkspaceId, project.workspaceId())
                || !Objects.equals(actor.principalId(), project.ownerPrincipalId())
                || !Objects.equals(selectedTitle, project.title())
                || (created.createdNow() && !Objects.equals(requestedProjectId, project.projectId()))) {
            throw new IllegalStateException(PROJECT_SCOPE_MISMATCH);
        }
        Revision initial = created.initialRevision();
        if (initial == null
                || !Objects.equals(actor.tenantId(), initial.tenantId())
                || !Objects.equals(project.projectId(), initial.projectId())
                || (created.createdNow() && !Objects.equals(requestedInitialRevisionId, initial.revisionId()))
                || !Objects.equals(project.headRevisionId(), initial.revisionId())
                || initial.parentRevisionId() != null
                || !initial.timelines().isEmpty()) {
            throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        }
        return created;
    }

    public Project project(Actor actor, String projectId) {
        Objects.requireNonNull(actor, "actor");
        requiredOpaqueId(projectId, "projectId");
        Project project = store.project(actor, projectId);
        if (project == null
                || !Objects.equals(actor.tenantId(), project.tenantId())
                || !Objects.equals(projectId, project.projectId())) {
            throw new IllegalStateException(PROJECT_SCOPE_MISMATCH);
        }
        return project;
    }

    /**
     * Observes one bounded metadata-only project page. The store owns snapshot/cursor durability; this layer
     * computes the request binding and verifies that returned rows remain inside the trusted tuple.
     */
    public ProjectListResult listProjects(Actor actor, String workspaceId, String pageToken) {
        Objects.requireNonNull(actor, "actor");
        String selectedWorkspaceId = requireSelectedWorkspaceId(workspaceId);
        if (pageToken != null) {
            if (!pageToken.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}")) {
                throw new IllegalArgumentException("pageToken must be a bounded opaque identifier");
            }
        }
        String fingerprint = projectListFingerprint(actor, selectedWorkspaceId, pageToken);
        String nextTokenCandidate = nextId();
        ProjectListQuery query = new ProjectListQuery(actor, selectedWorkspaceId, pageToken, fingerprint,
                nextTokenCandidate, projectListFingerprint(actor, selectedWorkspaceId, nextTokenCandidate));
        ProjectListResult result;
        try {
            result = store.listProjects(query);
        } catch (RuntimeException unavailable) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
        }
        if (result instanceof ProjectListUnknown unknown) {
            if (!PROJECT_LIST_OPERATION.equals(unknown.operationRef())
                    || !"UNKNOWN_OBSERVATION".equals(unknown.outcome())) {
                return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
            }
            return unknown;
        }
        if (!(result instanceof ProjectListObserved observed)
                || !PROJECT_LIST_OPERATION.equals(observed.operationRef())
                || !"OBSERVED".equals(observed.outcome())
                || !actor.tenantId().equals(observed.tenantId())
                || !actor.principalId().equals(observed.principalId())
                || !selectedWorkspaceId.equals(observed.workspaceId())
                || !fingerprint.equals(observed.queryFingerprint())
                || observed.records().stream().anyMatch(record -> !selectedWorkspaceId.equals(record.workspaceId()))) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
        }
        return observed;
    }

    /**
     * Canonical PXD-294 query entrypoint. The caller supplies a freshly resolved host identity and membership
     * context on every page; this entrypoint keeps the stable trust tuple in the fingerprint while the opaque
     * page token remains a separate cursor. The DEV_ONLY route continues to use the legacy overload above.
     */
    public ProjectListResult listProjects(CanonicalProjectListContext context, String pageToken) {
        if (context == null
                || !CanonicalProjectListContext.DIRECT_DELEGATION_REF.equals(context.delegationRef())
                || !CanonicalProjectListContext.LIST_PROJECTS_SCOPE.equals(context.requestedScope())) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "AUTHORITY_UNAVAILABLE");
        }
        if (pageToken != null && !pageToken.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}")) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "PAGE_TOKEN_INVALID");
        }
        Instant now = clock.instant();
        if (context.membershipCheckedAt().isAfter(now.plus(MEMBERSHIP_ALLOWED_CLOCK_SKEW))
                || context.membershipCheckedAt().isBefore(now.minus(MEMBERSHIP_MAX_CHECK_AGE))
                || !context.membershipExpiresAt().isAfter(now)) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "AUTHORITY_UNAVAILABLE");
        }

        String fingerprint = canonicalProjectListFingerprint(context);
        String nextTokenCandidate = nextId();
        ProjectListQuery query = new ProjectListQuery(context.actor(), context.workspaceId(), pageToken, fingerprint,
                nextTokenCandidate, fingerprint);
        ProjectListResult result;
        try {
            result = store.listProjects(query);
        } catch (RuntimeException unavailable) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
        }
        if (result instanceof ProjectListUnknown unknown) {
            if (!PROJECT_LIST_OPERATION.equals(unknown.operationRef())
                    || !"UNKNOWN_OBSERVATION".equals(unknown.outcome())) {
                return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
            }
            return unknown;
        }
        if (!(result instanceof ProjectListObserved observed)
                || !PROJECT_LIST_OPERATION.equals(observed.operationRef())
                || !"OBSERVED".equals(observed.outcome())
                || !context.tenantId().equals(observed.tenantId())
                || !context.principalId().equals(observed.principalId())
                || !context.workspaceId().equals(observed.workspaceId())
                || !fingerprint.equals(observed.queryFingerprint())
                || observed.records().stream().anyMatch(record -> !context.workspaceId().equals(record.workspaceId()))) {
            return new ProjectListUnknown(PROJECT_LIST_OPERATION, "UNKNOWN_OBSERVATION", "QUERY_UNAVAILABLE");
        }
        return observed;
    }

    /** Stable SHA-256 over the PXD-294 trust tuple; cursor and refreshed membership times are excluded. */
    public static String canonicalProjectListFingerprint(CanonicalProjectListContext context) {
        Objects.requireNonNull(context, "context");
        StringBuilder canonical = new StringBuilder();
        appendField(canonical, "7");
        appendField(canonical, context.tenantId());
        appendField(canonical, context.principalId());
        appendField(canonical, context.workspaceId());
        appendField(canonical, Long.toString(context.identityEpoch()));
        appendField(canonical, context.delegationRef());
        appendField(canonical, context.requestedScope());
        appendField(canonical, context.membershipRevision());
        return "sha256:" + digest(canonical);
    }

    /** SHA-256 over the exact request tuple in a length-delimited canonical order. */
    public static String projectListFingerprint(Actor actor, String workspaceId, String pageToken) {
        Objects.requireNonNull(actor, "actor");
        workspaceId = requireSelectedWorkspaceId(workspaceId);
        StringBuilder canonical = new StringBuilder();
        appendField(canonical, Integer.toString(pageToken == null ? 3 : 4));
        appendField(canonical, workspaceId);
        if (pageToken != null) {
            if (!pageToken.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}")) {
                throw new IllegalArgumentException("pageToken must be a bounded opaque identifier");
            }
            appendField(canonical, pageToken);
        }
        appendField(canonical, actor.tenantId());
        appendField(canonical, actor.principalId());
        return "sha256:" + digest(canonical);
    }

    /** Reads one immutable revision through the store's tenant/project and actor-authorization boundary. */
    public Revision revision(Actor actor, String projectId, String revisionId) {
        Objects.requireNonNull(actor, "actor");
        requiredOpaqueId(projectId, "projectId");
        requiredOpaqueId(revisionId, "revisionId");
        return requireRevisionIdentity(actor, projectId, revisionId,
                store.revision(actor, projectId, revisionId));
    }

    /** Reads the currently committed head and its immutable timeline snapshot. */
    public Revision currentRevision(Actor actor, String projectId) {
        Project project = project(actor, projectId);
        return revision(actor, projectId, project.headRevisionId());
    }

    public Revision createTimeline(Actor actor, String projectId, String expectedHeadRevisionId, String timelineId) {
        return createTimeline(actor, projectId, expectedHeadRevisionId, timelineId, java.util.UUID.randomUUID().toString());
    }

    public Revision createTimeline(Actor actor, String projectId, String expectedHeadRevisionId, String timelineId,
                                   String requestId) {
        Objects.requireNonNull(actor, "actor");
        requiredOpaqueId(projectId, "projectId");
        requireExpectedHead(expectedHeadRevisionId);
        requiredOpaqueId(timelineId, "timelineId");
        requireRequestId(requestId);
        String fingerprint = requestFingerprint(PROJECT_UPDATE_OPERATION, projectId, expectedHeadRevisionId,
                "create-timeline", timelineId);
        Revision replay = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
        if (replay != null) return requireSuccessor(actor, projectId, expectedHeadRevisionId, replay.revisionId(), replay);
        Project project = project(actor, projectId);
        Revision head = revision(actor, projectId, project.headRevisionId());
        if (!head.revisionId().equals(expectedHeadRevisionId)) {
            // The same command may have committed between the first receipt read and the head read.
            replay = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
            if (replay != null) return requireCommittedSuccessor(actor, projectId, expectedHeadRevisionId, replay);
            throw new RevisionConflictException(expectedHeadRevisionId, head.revisionId());
        }
        if (head.timelines().stream().anyMatch(t -> t.timelineId().equals(timelineId))) {
            throw new IllegalArgumentException("timeline already exists in the project");
        }
        List<TimelineSnapshot> next = new ArrayList<>(head.timelines());
        next.add(new TimelineSnapshot(nextVersionId(), Graph.empty(timelineId)));
        String revisionId = nextId();
        return requireCommittedSuccessor(actor, projectId, expectedHeadRevisionId,
                store.commitCommand(actor, projectId, expectedHeadRevisionId, PROJECT_UPDATE_OPERATION,
                        requestId, fingerprint, revisionId, next));
    }

    /** Observes the exact empty-timeline creation receipt without invoking the mutation path. */
    public Revision readTimelineCreateReceipt(Actor actor, String projectId, String expectedHeadRevisionId,
                                              String timelineId, String requestId) {
        Objects.requireNonNull(actor, "actor");
        requiredOpaqueId(projectId, "projectId");
        requireExpectedHead(expectedHeadRevisionId);
        requiredOpaqueId(timelineId, "timelineId");
        requireRequestId(requestId);
        Project selected = project(actor, projectId);
        if (!actor.principalId().equals(selected.ownerPrincipalId())) throw new ProjectNotFoundException();
        String fingerprint = requestFingerprint(PROJECT_UPDATE_OPERATION, projectId, expectedHeadRevisionId,
                "create-timeline", timelineId);
        Revision recorded = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
        if (recorded == null) return null;
        Revision successor = requireSuccessor(actor, projectId, expectedHeadRevisionId, recorded.revisionId(), recorded);
        List<TimelineSnapshot> matches = successor.timelines().stream()
                .filter(snapshot -> snapshot.graph().timelineId().equals(timelineId)).toList();
        if (matches.size() != 1 || !matches.getFirst().graph().scenes().isEmpty()
                || !matches.getFirst().graph().tracks().isEmpty() || !matches.getFirst().graph().clips().isEmpty()) {
            throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        }
        return successor;
    }

    public Revision edit(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                         List<Edit> edits) {
        return edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, java.util.UUID.randomUUID().toString());
    }

    public Revision edit(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                         List<Edit> edits, String requestId) {
        return edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId, null, null);
    }

    /** Commits an edit whose durable request receipt also binds a caller-supplied exact evidence digest. */
    public Revision edit(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                         List<Edit> edits, String requestId, String requestFingerprintBinding) {
        return edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId, null,
                requireRequestFingerprintBinding(requestFingerprintBinding));
    }

    public enum RegisteredCreditUse { ATTACH, RENDER }

    @FunctionalInterface
    public interface CurrentRegisteredCreditAuthority {
        boolean allows(RegisteredCreditUse use, Actor actor, Revision authoredRevision,
                       TimelineSnapshot authoredTimeline, Clip registeredCredit);
    }

    /** Commits a direct successor containing only the trusted registered CREDIT clip attachment. */
    public Revision attachRegisteredCredit(Actor actor, String projectId, String timelineId,
                                            String expectedHeadRevisionId, Clip clip, String requestId,
                                            CurrentRegisteredCreditAuthority authority) {
        Objects.requireNonNull(clip, "clip");
        if (clip.registeredCreditSource() == null) {
            throw new IllegalArgumentException("registered credit source selectors are required");
        }
        return edit(actor, projectId, timelineId, expectedHeadRevisionId, List.of(new PutClip(clip)), requestId,
                Objects.requireNonNull(authority, "authority"));
    }

    private Revision edit(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                          List<Edit> edits, String requestId, CurrentRegisteredCreditAuthority creditAuthority) {
        return edit(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId, creditAuthority, null);
    }

    private Revision edit(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                          List<Edit> edits, String requestId, CurrentRegisteredCreditAuthority creditAuthority,
                          String requestFingerprintBinding) {
        Objects.requireNonNull(actor, "actor");
        requiredOpaqueId(projectId, "projectId");
        requireExpectedHead(expectedHeadRevisionId);
        requiredOpaqueId(timelineId, "timelineId");
        requireRequestId(requestId);
        List<Edit> commandEdits = copyBoundedEdits(Objects.requireNonNull(edits, "edits"));
        for (Edit edit : commandEdits) {
            if (edit instanceof PutClip put && put.clip().registeredCreditSource() != null) {
                var credit = put.clip().registeredCreditSource();
                if (creditAuthority == null || !credit.authoredRevisionId().equals(expectedHeadRevisionId)) {
                    throw new IllegalArgumentException("registered credit attachment requires its exact authored base and owner");
                }
                Revision base = revision(actor, projectId, expectedHeadRevisionId);
                TimelineSnapshot timeline = base.timelines().get(indexOfTimeline(base.timelines(), timelineId));
                var graph = timeline.graph();
                if (graph.authoredTextSegments().stream().noneMatch(segment -> segment.kind() == AuthoredTextKind.CREDITS)
                        || graph.clips().stream().anyMatch(clip -> clip.clipId().equals(put.clip().clipId()))) {
                    throw new IllegalArgumentException("registered credit must attach to existing authored credits without replacing a clip");
                }
                if (!creditAuthority.allows(RegisteredCreditUse.ATTACH, actor, base, timeline, put.clip())) {
                    throw new IllegalStateException("registered credit authority is unavailable");
                }
            }
        }
        String fingerprint = editFingerprint(projectId, timelineId, expectedHeadRevisionId, commandEdits,
                requestFingerprintBinding);
        Revision replay = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
        if (replay != null) return requireSuccessor(actor, projectId, expectedHeadRevisionId, replay.revisionId(), replay);
        Project project = project(actor, projectId);
        Revision head = revision(actor, projectId, project.headRevisionId());
        if (!head.revisionId().equals(expectedHeadRevisionId)) {
            replay = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
            if (replay != null) return requireCommittedSuccessor(actor, projectId, expectedHeadRevisionId, replay);
            throw new RevisionConflictException(expectedHeadRevisionId, head.revisionId());
        }
        List<TimelineSnapshot> next = new ArrayList<>(head.timelines());
        int selected = indexOfTimeline(next, timelineId);
        TimelineSnapshot current = next.get(selected);
        Graph graph = apply(current.graph(), commandEdits);
        next.set(selected, new TimelineSnapshot(nextVersionId(), graph));
        String revisionId = nextId();
        return requireCommittedSuccessor(actor, projectId, expectedHeadRevisionId,
                store.commitCommand(actor, projectId, expectedHeadRevisionId, PROJECT_UPDATE_OPERATION,
                        requestId, fingerprint, revisionId, next));
    }

    /** Observes the original edit command's durable successor without calling the commit path. */
    public Revision readEditReceipt(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                                    List<Edit> edits, String requestId) {
        return readEditReceipt(actor, projectId, timelineId, expectedHeadRevisionId, edits, requestId, null);
    }

    /** Reads an edit receipt using the same exact evidence binding used at commit. */
    public Revision readEditReceipt(Actor actor, String projectId, String timelineId, String expectedHeadRevisionId,
                                    List<Edit> edits, String requestId, String requestFingerprintBinding) {
        requireExpectedHead(expectedHeadRevisionId);
        requiredOpaqueId(timelineId, "timelineId");
        requireRequestId(requestId);
        if (requestFingerprintBinding != null) requireRequestFingerprintBinding(requestFingerprintBinding);
        List<Edit> commandEdits = copyBoundedEdits(Objects.requireNonNull(edits, "edits"));
        // Verify owner scope before querying request identity: a conflict must not expose a foreign request key.
        if (!actor.principalId().equals(project(actor, projectId).ownerPrincipalId())) throw new ProjectNotFoundException();
        String fingerprint = editFingerprint(projectId, timelineId, expectedHeadRevisionId, commandEdits,
                requestFingerprintBinding);
        Revision recorded = store.replayCommand(actor, projectId, PROJECT_UPDATE_OPERATION, requestId, fingerprint);
        return recorded == null ? null
                : requireSuccessor(actor, projectId, expectedHeadRevisionId, recorded.revisionId(), recorded);
    }

    /** Restore copies the target project's complete timeline set into a new successor revision. */
    public Revision restore(Actor actor, String projectId, String expectedHeadRevisionId, String targetRevisionId) {
        return restore(actor, projectId, expectedHeadRevisionId, targetRevisionId, java.util.UUID.randomUUID().toString());
    }

    public Revision restore(Actor actor, String projectId, String expectedHeadRevisionId, String targetRevisionId,
                            String requestId) {
        return restore(actor, projectId, expectedHeadRevisionId, targetRevisionId, requestId, target -> { });
    }

    /** Validates the selected immutable target only before creating a new successor. */
    public Revision restore(Actor actor, String projectId, String expectedHeadRevisionId, String targetRevisionId,
                            String requestId, java.util.function.Consumer<Revision> validateTarget) {
        return restore(actor, projectId, expectedHeadRevisionId, targetRevisionId, requestId, validateTarget, null);
    }

    /** Restores through the ordinary owner receipt with an additional exact evidence binding in its fingerprint. */
    public Revision restore(Actor actor, String projectId, String expectedHeadRevisionId, String targetRevisionId,
                            String requestId, java.util.function.Consumer<Revision> validateTarget,
                            String requestFingerprintBinding) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(validateTarget, "validateTarget");
        requiredOpaqueId(projectId, "projectId");
        requireExpectedHead(expectedHeadRevisionId);
        requiredOpaqueId(targetRevisionId, "targetRevisionId");
        requireRequestId(requestId);
        if (requestFingerprintBinding != null) requireRequestFingerprintBinding(requestFingerprintBinding);
        String fingerprint = requestFingerprintBinding == null
                ? requestFingerprint(PROJECT_RESTORE_OPERATION, projectId, expectedHeadRevisionId, targetRevisionId)
                : requestFingerprint(PROJECT_RESTORE_OPERATION, projectId, expectedHeadRevisionId, targetRevisionId,
                        "request-fingerprint-binding", requestFingerprintBinding);
        Revision replay = store.replayCommand(actor, projectId, PROJECT_RESTORE_OPERATION, requestId, fingerprint);
        if (replay != null) {
            return requireRestoreSuccessor(actor, projectId, expectedHeadRevisionId, targetRevisionId, replay);
        }
        Project project = project(actor, projectId);
        Revision head = revision(actor, projectId, project.headRevisionId());
        if (!head.revisionId().equals(expectedHeadRevisionId)) {
            replay = store.replayCommand(actor, projectId, PROJECT_RESTORE_OPERATION, requestId, fingerprint);
            if (replay != null) {
                return requireRestoreSuccessor(actor, projectId, expectedHeadRevisionId, targetRevisionId, replay);
            }
            throw new RevisionConflictException(expectedHeadRevisionId, head.revisionId());
        }
        Revision target = revision(actor, projectId, targetRevisionId);
        validateTarget.accept(target);
        Map<String, TimelineSnapshot> current = byTimeline(head.timelines());
        List<TimelineSnapshot> restored = new ArrayList<>();
        for (TimelineSnapshot snapshot : target.timelines()) {
            TimelineSnapshot prior = current.get(snapshot.timelineId());
            restored.add(prior != null && prior.graph().equals(snapshot.graph()) ? prior
                    : new TimelineSnapshot(nextVersionId(), snapshot.graph()));
        }
        String revisionId = nextId();
        return requireRestoreSuccessor(actor, projectId, expectedHeadRevisionId, targetRevisionId,
                store.commitCommand(actor, projectId, expectedHeadRevisionId, PROJECT_RESTORE_OPERATION,
                        requestId, fingerprint, revisionId, restored));
    }

    private static String editFingerprint(String projectId, String timelineId, String expectedHeadRevisionId,
                                          List<Edit> edits, String requestFingerprintBinding) {
        StringBuilder canonical = new StringBuilder();
        appendField(canonical, PROJECT_UPDATE_OPERATION);
        appendField(canonical, projectId);
        appendField(canonical, expectedHeadRevisionId);
        appendField(canonical, "edit-timeline");
        appendField(canonical, timelineId);
        appendField(canonical, Integer.toString(edits.size()));
        for (Edit edit : edits) {
            if (edit instanceof AddScene value) {
                appendField(canonical, "add-scene"); appendField(canonical, value.scene().sceneId());
                appendField(canonical, Integer.toString(value.scene().order()));
            } else if (edit instanceof RemoveScene value) {
                appendField(canonical, "remove-scene"); appendField(canonical, value.sceneId());
            } else if (edit instanceof AddTrack value) {
                appendField(canonical, "add-track"); appendField(canonical, value.track().trackId());
                appendField(canonical, value.track().sceneId()); appendField(canonical, value.track().kind().name());
                appendField(canonical, Integer.toString(value.track().order()));
                appendField(canonical, value.track().semanticRole() == null ? "" : value.track().semanticRole().name());
            } else if (edit instanceof RemoveTrack value) {
                appendField(canonical, "remove-track"); appendField(canonical, value.trackId());
            } else if (edit instanceof PutClip value) {
                var clip = value.clip();
                var provenance = clip.videoSourceProvenance();
                var credit = clip.registeredCreditSource();
                var narration = clip.fileNarrationSource();
                appendField(canonical, credit != null ? "attach-registered-credit"
                        : narration != null ? "put-file-narration"
                        : provenance == null ? "put-clip" : "put-owner-video-clip");
                appendClip(canonical, clip);
                if (credit != null) {
                    appendField(canonical, credit.authoredRevisionId());
                    appendField(canonical, credit.candidateSha256());
                    appendField(canonical, credit.registrationRequestId());
                    appendField(canonical, credit.registrationReceiptRef());
                }
                if (narration != null) {
                    appendField(canonical, narration.narrationId());
                    appendField(canonical, narration.approvedScript().canonicalRef());
                    appendField(canonical, narration.locale());
                    appendField(canonical, narration.purposeRef());
                    appendField(canonical, narration.contentSha256());
                    appendField(canonical, narration.performanceApprovalRef());
                    appendField(canonical, narration.voiceRightsRef());
                    appendField(canonical, narration.timeMapRef());
                }
                if (provenance != null) {
                    appendField(canonical, provenance.provenanceClass().name());
                    var attempt = provenance.captureAttempt();
                    if (attempt != null) {
                        appendField(canonical, attempt.tenantId());
                        appendField(canonical, attempt.runId());
                        appendField(canonical, attempt.sourceId());
                        appendField(canonical, attempt.captureAttemptId());
                        appendField(canonical, provenance.captureFinalizationReceiptRef());
                    }
                }
            } else if (edit instanceof AddAuthoredText value) {
                var segment = value.segment();
                appendField(canonical, "add-authored-text");
                appendField(canonical, segment.editOperationId());
                appendField(canonical, segment.layerRef());
                appendField(canonical, segment.kind().name());
                appendField(canonical, segment.approvedTextVersionRef());
                appendField(canonical, segment.locale());
                appendTime(canonical, segment.storyStart());
                appendTime(canonical, segment.storyDuration());
                appendField(canonical, segment.layoutRef());
                appendField(canonical, segment.typographyRef());
                appendField(canonical, Integer.toString(segment.sourceRightsDecisionRefs().size()));
                segment.sourceRightsDecisionRefs().forEach(ref -> appendField(canonical, ref));
            } else if (edit instanceof RemoveClip value) {
                appendField(canonical, "remove-clip"); appendField(canonical, value.clipId());
            } else if (edit instanceof RemoveAuthoredText value) {
                appendField(canonical, "remove-authored-text");
                appendField(canonical, value.editOperationId());
                appendField(canonical, value.layerRef());
            } else {
                throw new IllegalArgumentException("unsupported timeline edit operation");
            }
        }
        if (requestFingerprintBinding != null) {
            appendField(canonical, "request-fingerprint-binding");
            appendField(canonical, requestFingerprintBinding);
        }
        return digest(canonical);
    }

    private static String requireRequestFingerprintBinding(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("request fingerprint binding must be an exact lowercase SHA-256 digest");
        }
        return value;
    }

    private static String requestFingerprint(String operation, String... fields) {
        StringBuilder canonical = new StringBuilder();
        appendField(canonical, operation);
        for (String field : fields) appendField(canonical, field);
        return digest(canonical);
    }

    private static void appendClip(StringBuilder canonical, Clip clip) {
        appendField(canonical, clip.clipId()); appendField(canonical, clip.sceneId()); appendField(canonical, clip.trackId());
        appendField(canonical, clip.source().artifactId()); appendField(canonical, clip.source().artifactVersionId());
        appendTime(canonical, clip.sourceIn()); appendTime(canonical, clip.sourceOut());
        appendTime(canonical, clip.storyStart()); appendTime(canonical, clip.storyDuration());
    }

    private static void appendTime(StringBuilder canonical, RationalTime time) {
        appendField(canonical, Long.toString(time.ticks()));
        appendField(canonical, Long.toString(time.rateNumerator()));
        appendField(canonical, Long.toString(time.rateDenominator()));
        appendField(canonical, time.clock().name());
    }

    private static void appendField(StringBuilder canonical, String field) {
        canonical.append(field.length()).append(':').append(field);
    }

    private static String digest(StringBuilder canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** Reads two actor-authorized immutable revisions and returns a stable graph delta between them. */
    public RevisionDiff diff(Actor actor, String projectId, String fromRevisionId, String toRevisionId) {
        requiredOpaqueId(fromRevisionId, "fromRevisionId");
        requiredOpaqueId(toRevisionId, "toRevisionId");
        Revision from = revision(actor, projectId, fromRevisionId);
        Revision to = revision(actor, projectId, toRevisionId);
        Map<String, TimelineSnapshot> before = byTimeline(from.timelines());
        Map<String, TimelineSnapshot> after = byTimeline(to.timelines());
        List<String> added = after.keySet().stream().filter(id -> !before.containsKey(id)).sorted().toList();
        List<String> removed = before.keySet().stream().filter(id -> !after.containsKey(id)).sorted().toList();
        Map<String, TimelineDiff> changes = new java.util.TreeMap<>();
        before.keySet().stream().filter(after::containsKey).sorted().forEach(id -> {
            TimelineSnapshot oldTimeline = before.get(id);
            TimelineSnapshot newTimeline = after.get(id);
            changes.put(id, new TimelineDiff(id, oldTimeline.semanticVersionId(), newTimeline.semanticVersionId(),
                    diff(oldTimeline.graph(), newTimeline.graph())));
        });
        return new RevisionDiff(from.revisionId(), to.revisionId(), added, removed, changes);
    }

    private static Revision requireRevisionIdentity(Actor actor, String projectId, String revisionId,
                                                    Revision revision) {
        if (revision == null || actor == null
                || !Objects.equals(actor.tenantId(), revision.tenantId())
                || !Objects.equals(projectId, revision.projectId())
                || !Objects.equals(revisionId, revision.revisionId())) {
            throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        }
        return revision;
    }

    private static Revision requireSuccessor(Actor actor, String projectId, String expectedParentRevisionId,
                                             String revisionId, Revision revision) {
        Revision scoped = requireRevisionIdentity(actor, projectId, revisionId, revision);
        if (!Objects.equals(expectedParentRevisionId, scoped.parentRevisionId())
                || Objects.equals(expectedParentRevisionId, scoped.revisionId())) {
            throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        }
        return scoped;
    }

    private static Revision requireCommittedSuccessor(Actor actor, String projectId,
                                                      String expectedParentRevisionId, Revision revision) {
        if (revision == null) throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        return requireSuccessor(actor, projectId, expectedParentRevisionId, revision.revisionId(), revision);
    }

    private static Revision requireRestoreSuccessor(Actor actor, String projectId, String expectedParentRevisionId,
                                                    String targetRevisionId, Revision revision) {
        Revision successor = requireCommittedSuccessor(actor, projectId, expectedParentRevisionId, revision);
        if (targetRevisionId.equals(successor.revisionId())) {
            throw new IllegalStateException(REVISION_SCOPE_MISMATCH);
        }
        return successor;
    }

    /** Check live authority for every exact source before an external effect such as rendering. */
    public void requireCurrentSources(Actor actor, String projectId, String revisionId,
                                      Predicate<SourceVersion> currentlyEligible) {
        Revision revision = revision(actor, projectId, revisionId);
        if (revision.timelines().stream().allMatch(t -> t.graph().clips().isEmpty())) return;
        if (currentlyEligible == null) throw new SourceEligibilityException(SourceEligibility.UNKNOWN);
        for (Clip clip : revision.timelines().stream().flatMap(t -> t.graph().clips().stream()).toList()) {
            final boolean eligible;
            try {
                eligible = currentlyEligible.test(clip.source());
            } catch (RuntimeException unavailable) {
                throw new SourceEligibilityException(SourceEligibility.UNKNOWN);
            }
            if (!eligible) throw new SourceEligibilityException(SourceEligibility.REVOKED);
        }
    }

    /**
     * Preferred host binding: rechecks each exact artifact version against live authority.
     * Missing, null, revoked, or failing authority observations block the effect.
     */
    public void requireCurrentSources(Actor actor, String projectId, String revisionId,
                                      SourceEligibilityPort authority) {
        Revision revision = revision(actor, projectId, revisionId);
        if (revision.timelines().stream().allMatch(t -> t.graph().clips().isEmpty())) return;
        if (authority == null) throw new SourceEligibilityException(SourceEligibility.UNKNOWN);
        for (Clip clip : revision.timelines().stream().flatMap(t -> t.graph().clips().stream()).toList()) {
            final SourceEligibility current;
            try {
                current = authority.current(actor, clip.source());
            } catch (RuntimeException unavailable) {
                throw new SourceEligibilityException(SourceEligibility.UNKNOWN);
            }
            if (current != SourceEligibility.ELIGIBLE) {
                throw new SourceEligibilityException(current == null ? SourceEligibility.UNKNOWN : current);
            }
        }
    }

    public static Graph apply(Graph graph, List<Edit> edits) {
        Objects.requireNonNull(graph, "graph");
        List<Edit> commands = copyBoundedEdits(edits);
        if (commands.isEmpty()) throw new IllegalArgumentException("an edit command must contain at least one operation");
        Graph result = graph;
        for (Edit edit : commands) result = Objects.requireNonNull(edit, "edit").apply(result);
        return result;
    }

    /** Copies by actual iterator traversal; List.size() is only a hint for untrusted custom Lists. */
    private static List<Edit> copyBoundedEdits(List<Edit> edits) {
        if (edits == null) return List.of();
        List<Edit> commands = new ArrayList<>();
        Iterator<Edit> iterator = edits.iterator();
        while (commands.size() < MAX_EDIT_OPERATIONS && iterator.hasNext()) {
            commands.add(Objects.requireNonNull(iterator.next(), "edit"));
        }
        if (iterator.hasNext()) throw new IllegalArgumentException("an edit command exceeds the 10000 operation limit");
        return List.copyOf(commands);
    }

    public static GraphDiff diff(Graph before, Graph after) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        if (!before.timelineId().equals(after.timelineId())) throw new IllegalArgumentException("cannot diff different timelines");
        ChangeSet scenes = changes(before.scenes(), after.scenes(), Scene::sceneId);
        ChangeSet tracks = changes(before.tracks(), after.tracks(), Track::trackId);
        ChangeSet clips = changes(before.clips(), after.clips(), Clip::clipId);
        return new GraphDiff(scenes.added(), scenes.removed(), scenes.changed(),
                tracks.added(), tracks.removed(), tracks.changed(),
                clips.added(), clips.removed(), clips.changed());
    }

    public sealed interface Edit permits AddScene, RemoveScene, AddTrack, RemoveTrack, PutClip, RemoveClip, AddAuthoredText, RemoveAuthoredText {
        Graph apply(Graph graph);
    }

    public record AddScene(Scene scene) implements Edit {
        public AddScene { Objects.requireNonNull(scene, "scene"); }
        @Override public Graph apply(Graph g) {
            List<Scene> values = new ArrayList<>(g.scenes()); values.add(scene);
            return graph(g, values, g.tracks(), g.clips());
        }
    }

    public record RemoveScene(String sceneId) implements Edit {
        public RemoveScene { sceneId = required(sceneId, "sceneId"); }
        @Override public Graph apply(Graph g) {
            if (g.scenes().stream().noneMatch(s -> s.sceneId().equals(sceneId))) {
                throw new IllegalArgumentException("scene does not exist in the current graph");
            }
            if (g.tracks().stream().anyMatch(t -> t.sceneId().equals(sceneId))) {
                throw new IllegalArgumentException("scene with tracks cannot be removed; remove tracks and clips explicitly");
            }
            return graph(g, g.scenes().stream().filter(s -> !s.sceneId().equals(sceneId)).toList(), g.tracks(), g.clips());
        }
    }

    public record AddTrack(Track track) implements Edit {
        public AddTrack { Objects.requireNonNull(track, "track"); }
        @Override public Graph apply(Graph g) {
            List<Track> values = new ArrayList<>(g.tracks()); values.add(track);
            return graph(g, g.scenes(), values, g.clips());
        }
    }

    public record RemoveTrack(String trackId) implements Edit {
        public RemoveTrack { trackId = required(trackId, "trackId"); }
        @Override public Graph apply(Graph g) {
            if (g.tracks().stream().noneMatch(t -> t.trackId().equals(trackId))) {
                throw new IllegalArgumentException("track does not exist in the current graph");
            }
            if (g.clips().stream().anyMatch(c -> c.trackId().equals(trackId))) {
                throw new IllegalArgumentException("track with clips cannot be removed; remove clips explicitly");
            }
            return graph(g, g.scenes(), g.tracks().stream().filter(t -> !t.trackId().equals(trackId)).toList(), g.clips());
        }
    }

    /** Adds a clip or replaces the same stable clip identity with a new immutable revision value. */
    public record PutClip(Clip clip) implements Edit {
        public PutClip { Objects.requireNonNull(clip, "clip"); }
        @Override public Graph apply(Graph g) {
            if (clip.videoSourceProvenance() == null && g.clips().stream()
                    .anyMatch(existing -> existing.clipId().equals(clip.clipId()) && existing.videoSourceProvenance() != null)) {
                throw new IllegalArgumentException("replacing owner-classified video requires owner provenance");
            }
            List<Clip> values = new ArrayList<>(g.clips());
            values.removeIf(existing -> existing.clipId().equals(clip.clipId()));
            values.add(clip);
            return graph(g, g.scenes(), g.tracks(), values);
        }
    }

    public record RemoveClip(String clipId) implements Edit {
        public RemoveClip { clipId = required(clipId, "clipId"); }
        @Override public Graph apply(Graph g) {
            if (g.clips().stream().noneMatch(c -> c.clipId().equals(clipId))) {
                throw new IllegalArgumentException("clip does not exist in the current graph");
            }
            return graph(g, g.scenes(), g.tracks(), g.clips().stream().filter(c -> !c.clipId().equals(clipId)).toList());
        }
    }

    /** Owner-side edit. Records immutable references without granting rights to use them. */
    public record AddAuthoredText(AuthoredTextSegment segment) implements Edit {
        public AddAuthoredText { Objects.requireNonNull(segment, "segment"); }
        @Override public Graph apply(Graph graph) {
            List<AuthoredTextSegment> segments = new ArrayList<>(graph.authoredTextSegments());
            segments.add(segment);
            return new Graph(graph.timelineId(), graph.scenes(), graph.tracks(), graph.clips(), segments);
        }
    }

    public record RemoveAuthoredText(String editOperationId, String layerRef) implements Edit {
        public RemoveAuthoredText {
            editOperationId = requiredOpaqueId(editOperationId, "editOperationId");
            layerRef = requiredOpaqueId(layerRef, "layerRef");
        }
        @Override public Graph apply(Graph graph) {
            List<AuthoredTextSegment> segments = new ArrayList<>(graph.authoredTextSegments());
            if (!segments.removeIf(segment -> segment.editOperationId().equals(editOperationId)
                    && segment.layerRef().equals(layerRef))) {
                throw new IllegalArgumentException("authored text does not exist on the current layer");
            }
            return new Graph(graph.timelineId(), graph.scenes(), graph.tracks(), graph.clips(), segments);
        }
    }

    public record GraphDiff(List<String> addedScenes, List<String> removedScenes, List<String> changedScenes,
                            List<String> addedTracks, List<String> removedTracks, List<String> changedTracks,
                            List<String> addedClips, List<String> removedClips, List<String> changedClips) {
        public GraphDiff {
            addedScenes = List.copyOf(addedScenes); removedScenes = List.copyOf(removedScenes); changedScenes = List.copyOf(changedScenes);
            addedTracks = List.copyOf(addedTracks); removedTracks = List.copyOf(removedTracks); changedTracks = List.copyOf(changedTracks);
            addedClips = List.copyOf(addedClips); removedClips = List.copyOf(removedClips); changedClips = List.copyOf(changedClips);
        }
    }

    public record TimelineDiff(String timelineId, String fromSemanticVersionId, String toSemanticVersionId,
                               GraphDiff changes) {
        public TimelineDiff {
            timelineId = requiredOpaqueId(timelineId, "timelineId");
            fromSemanticVersionId = requiredOpaqueVersionId(fromSemanticVersionId, "fromSemanticVersionId");
            toSemanticVersionId = requiredOpaqueVersionId(toSemanticVersionId, "toSemanticVersionId");
            Objects.requireNonNull(changes, "changes");
        }
    }

    /** Project-scoped revision delta with timeline membership and per-shared-timeline changes. */
    public record RevisionDiff(String fromRevisionId, String toRevisionId, List<String> addedTimelineIds,
                               List<String> removedTimelineIds, Map<String, TimelineDiff> timelineChanges) {
        public RevisionDiff {
            fromRevisionId = requiredOpaqueId(fromRevisionId, "fromRevisionId");
            toRevisionId = requiredOpaqueId(toRevisionId, "toRevisionId");
            addedTimelineIds = List.copyOf(addedTimelineIds);
            removedTimelineIds = List.copyOf(removedTimelineIds);
            timelineChanges = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(timelineChanges));
        }
    }

    private static <T> ChangeSet changes(List<T> before, List<T> after, java.util.function.Function<T, String> id) {
        Map<String, T> left = byId(before, id), right = byId(after, id);
        List<String> added = right.keySet().stream().filter(k -> !left.containsKey(k)).sorted().toList();
        List<String> removed = left.keySet().stream().filter(k -> !right.containsKey(k)).sorted().toList();
        List<String> changed = left.keySet().stream().filter(right::containsKey)
                .filter(k -> !left.get(k).equals(right.get(k))).sorted().toList();
        return new ChangeSet(added, removed, changed);
    }

    private static <T> Map<String, T> byId(List<T> values, java.util.function.Function<T, String> id) {
        Map<String, T> result = new HashMap<>(); values.forEach(v -> result.put(id.apply(v), v)); return result;
    }
    private record ChangeSet(List<String> added, List<String> removed, List<String> changed) { }

    private static Map<String, TimelineSnapshot> byTimeline(List<TimelineSnapshot> values) {
        Map<String, TimelineSnapshot> result = new HashMap<>();
        values.forEach(value -> result.put(value.timelineId(), value));
        return result;
    }

    private static int indexOfTimeline(List<TimelineSnapshot> values, String timelineId) {
        for (int i = 0; i < values.size(); i++) if (values.get(i).timelineId().equals(timelineId)) return i;
        throw new IllegalArgumentException("timeline does not exist in the current project revision");
    }

    private static Graph graph(Graph g, List<Scene> scenes, List<Track> tracks, List<Clip> clips) {
        return new Graph(g.timelineId(), scenes, tracks, clips, g.authoredTextSegments());
    }

    private static void requireExpectedHead(String expectedHeadRevisionId) {
        try {
            requiredOpaqueId(expectedHeadRevisionId, "expectedHeadRevisionId");
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("expectedHeadRevisionId must be a valid opaque revision id", invalid);
        }
    }

    private String nextId() {
        String value = ids.get();
        try {
            return requiredOpaqueId(value, "generatedId");
        } catch (IllegalArgumentException invalidId) {
            throw new IllegalStateException("id supplier returned an invalid opaque id", invalidId);
        }
    }

    private String nextVersionId() {
        String value = ids.get();
        try {
            return requiredOpaqueVersionId(value, "generatedSemanticVersionId");
        } catch (IllegalArgumentException invalidId) {
            throw new IllegalStateException("id supplier returned an invalid opaque semantic version id", invalidId);
        }
    }
}
