package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Graph;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.CurrentRegisteredCreditAuthority;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RegisteredCreditUse;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.VideoProvenanceClass;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptionTimingBinding;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Stateless owner resolution for the project-backed DEV_ONLY recorder render candidate. The exact immutable
 * project revision remains the only timeline store; plan, source snapshot and profile identities are derived from
 * that owner state and the source-defined profile, with every caller field treated as an assertion.
 */
final class MediaCanonicalRecorderRenderPlanResolver {
    static final String PLAN_SCHEMA = "media.recorder.resolved-plan.v1";
    static final String PROFILE_OWNER = "media.recorder.value.render-profile.v1";
    static final String PROFILE_ID = "media.recorder.profile.dev-final-mp4-h264-aac-cfr30";
    static final String PROFILE_VERSION = "1";
    static final String OUTPUT_SLOT = "final-playable-recording";
    static final int FPS = 30;
    static final long MAX_DURATION_SECONDS = 86_400L;
    static final long MAX_SOURCE_BYTES = 268_435_456L;
    static final long MAX_OUTPUT_BYTES = 2_147_483_648L;
    static final int MAX_CLIPS = 256;

    enum SourceRole {
        CAPTURE(TrackKind.VIDEO),
        NARRATION(TrackKind.AUDIO),
        CAPTION(TrackKind.CAPTION),
        CREDIT(TrackKind.OVERLAY);

        private final TrackKind trackKind;

        SourceRole(TrackKind trackKind) {
            this.trackKind = trackKind;
        }

        TrackKind trackKind() {
            return trackKind;
        }
    }

    static final class ResolutionFailure extends RuntimeException {
        private final String errorCode;

        ResolutionFailure(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        ResolutionFailure(String errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }

        String errorCode() { return errorCode; }
    }

    record RoleBoundSource(
            SourceRole role,
            String clipId,
            String sceneId,
            String trackId,
            RenderSourceArtifactVersionRef sourceVersion,
            RationalTime sourceIn,
            RationalTime sourceOut,
            RationalTime storyStart,
            RationalTime storyEnd) {
        RoleBoundSource {
            Objects.requireNonNull(role, "role");
            Objects.requireNonNull(sourceVersion, "sourceVersion");
            Objects.requireNonNull(sourceIn, "sourceIn");
            Objects.requireNonNull(sourceOut, "sourceOut");
            Objects.requireNonNull(storyStart, "storyStart");
            Objects.requireNonNull(storyEnd, "storyEnd");
        }

        Map<String, Object> toJsonValue() {
            return Map.of(
                    "role", role.name(),
                    "clipId", clipId,
                    "sceneId", sceneId,
                    "trackId", trackId,
                    "sourceVersionRef", sourceVersion.toJsonValue(),
                    "sourceIn", rationalValue(sourceIn),
                    "sourceOut", rationalValue(sourceOut),
                    "storyStart", rationalValue(storyStart),
                    "storyEnd", rationalValue(storyEnd));
        }
    }

    record OutputSlot(String slotId, String kind) {
        OutputSlot {
            if (!OUTPUT_SLOT.equals(slotId) || !"final-playable-recording".equals(kind)) {
                throw new IllegalArgumentException("unsupported recorder render output slot");
            }
        }
    }

    record CreditSlateBinding(
            String clipId,
            RenderSourceArtifactVersionRef sourceVersion,
            RationalTime storyStart,
            RationalTime storyEnd,
            boolean fullFrame,
            boolean opaque) {
        CreditSlateBinding {
            Objects.requireNonNull(sourceVersion, "sourceVersion");
            Objects.requireNonNull(storyStart, "storyStart");
            Objects.requireNonNull(storyEnd, "storyEnd");
            if (!fullFrame || !opaque || storyStart.clock() != Clock.STORY || storyEnd.clock() != Clock.STORY) {
                throw new IllegalArgumentException("CREDIT slate must be opaque full-frame STORY content");
            }
        }
    }

    record DevRenderProfile(
            RenderProfileVersionRef version,
            Map<String, Object> identity,
            Map<String, Object> configuration,
            Map<String, Object> output,
            List<OutputSlot> outputSlots) {
        DevRenderProfile {
            Objects.requireNonNull(version, "version");
            identity = immutableMap(identity);
            configuration = immutableMap(configuration);
            output = immutableMap(output);
            outputSlots = List.copyOf(outputSlots);
        }

        Map<String, Object> requestValue() {
            return Map.of("profileRef", version.profileRef(),
                    "profileVersion", version.profileVersion(),
                    "profileVersionRef", version.profileVersionRef(),
                    "configurationDigest", version.configurationDigest());
        }

        Map<String, Object> planIdentityAndDigest() {
            return Map.of("identity", identity,
                    "profileVersionRef", version.profileVersionRef(),
                    "configurationDigest", version.configurationDigest());
        }
    }

    /** Exact owner graph plus its role-bound render projection and source-derived companion requirement. */
    record PlanSnapshot(
            Revision projectRevision,
            TimelineSnapshot timelineSnapshot,
            List<RoleBoundSource> orderedRoleSources,
            List<RenderSourceArtifactVersionRef> orderedSourceVersionRefs,
            List<RoleBoundSource> exactOrderedCaptionClipRefs,
            CreditSlateBinding creditSlate,
            List<String> persistedMediaRunRefs,
            RationalTime finalDuration,
            long finalDurationFrames,
            boolean captionSidecarRequired,
            List<OutputSlot> outputSlots,
            Map<String, Object> canonicalMaterial) {
        PlanSnapshot {
            Objects.requireNonNull(projectRevision, "projectRevision");
            Objects.requireNonNull(timelineSnapshot, "timelineSnapshot");
            orderedRoleSources = List.copyOf(orderedRoleSources);
            orderedSourceVersionRefs = List.copyOf(orderedSourceVersionRefs);
            exactOrderedCaptionClipRefs = List.copyOf(exactOrderedCaptionClipRefs);
            Objects.requireNonNull(creditSlate, "creditSlate");
            persistedMediaRunRefs = List.copyOf(persistedMediaRunRefs);
            Objects.requireNonNull(finalDuration, "finalDuration");
            outputSlots = List.copyOf(outputSlots);
            canonicalMaterial = immutableMap(canonicalMaterial);
            if (captionSidecarRequired != !exactOrderedCaptionClipRefs.isEmpty()) {
                throw new IllegalArgumentException("caption sidecar requirement must follow exact caption clip occurrences");
            }
        }
    }

    /** Renderer-facing projection. Source geometry and WebVTT cue bytes are verified by their existing owners. */
    record RendererRequest(
            String requestId,
            String projectId,
            String revisionId,
            String timelineId,
            String timelineSemanticVersionId,
            TimelineSnapshot exactTimelineSnapshot,
            DevRenderProfile profile,
            List<RoleBoundSource> orderedSourceClips,
            List<RoleBoundSource> exactOrderedCaptionClipRefs,
            CreditSlateBinding creditSlate,
            int frameRateNumerator,
            int frameRateDenominator,
            long durationFrames,
            long maxOutputBytes,
            String outputSlotId,
            boolean captionSidecarRequired) {
        RendererRequest {
            Objects.requireNonNull(exactTimelineSnapshot, "exactTimelineSnapshot");
            Objects.requireNonNull(profile, "profile");
            orderedSourceClips = List.copyOf(orderedSourceClips);
            exactOrderedCaptionClipRefs = List.copyOf(exactOrderedCaptionClipRefs);
            Objects.requireNonNull(creditSlate, "creditSlate");
            if (frameRateNumerator != FPS || frameRateDenominator != 1
                    || !OUTPUT_SLOT.equals(outputSlotId) || maxOutputBytes != MAX_OUTPUT_BYTES) {
                throw new IllegalArgumentException("renderer request does not match the source-defined DEV profile");
            }
        }
    }

    /** Exact ordered source obligations; no rights decision is inferred by timeline resolution. */
    record SourceRightsRequirements(
            String purpose,
            String purposeRef,
            List<RoleBoundSource> orderedRoleSources,
            List<RenderSourceArtifactVersionRef> exactOrderedSourceVersionRefs) {
        SourceRightsRequirements {
            orderedRoleSources = List.copyOf(orderedRoleSources);
            exactOrderedSourceVersionRefs = List.copyOf(exactOrderedSourceVersionRefs);
            if (orderedRoleSources.size() != exactOrderedSourceVersionRefs.size()) {
                throw new IllegalArgumentException("source rights requirements must retain every source occurrence");
            }
        }
    }

    record Resolved(
            PlanSnapshot plan,
            String workspaceId,
            RenderPlanVersionRef planVersion,
            RenderSourceSnapshot sourceSnapshot,
            DevRenderProfile profile,
            List<Map<String, Object>> typedInputs,
            List<RequiredCompanionArtifact> requiredCompanionArtifacts,
            String immutableInputFingerprint,
            Map<String, Object> confirmationReceipt,
            RendererRequest rendererRequest,
            SourceRightsRequirements sourceRightsRequirements,
            Map<String, Object> resolvedPurposeFields,
            Map<String, Object> expectedExactTargetRef,
            Map<String, Object> expectedSourceSnapshotValue,
            Map<String, Object> expectedProfileValue) {
        Resolved {
            Objects.requireNonNull(plan, "plan");
            workspaceId = text(workspaceId, "workspaceId");
            Objects.requireNonNull(planVersion, "planVersion");
            Objects.requireNonNull(sourceSnapshot, "sourceSnapshot");
            Objects.requireNonNull(profile, "profile");
            typedInputs = immutableMapList(typedInputs);
            requiredCompanionArtifacts = List.copyOf(requiredCompanionArtifacts);
            if (immutableInputFingerprint == null || !immutableInputFingerprint.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("immutableInputFingerprint must be a lowercase SHA-256 digest");
            }
            confirmationReceipt = immutableMap(confirmationReceipt);
            Objects.requireNonNull(rendererRequest, "rendererRequest");
            Objects.requireNonNull(sourceRightsRequirements, "sourceRightsRequirements");
            resolvedPurposeFields = immutableMap(resolvedPurposeFields);
            expectedExactTargetRef = immutableMap(expectedExactTargetRef);
            expectedSourceSnapshotValue = immutableMap(expectedSourceSnapshotValue);
            expectedProfileValue = immutableMap(expectedProfileValue);
        }
    }

    record OwnerResolved(
            PlanSnapshot plan,
            String workspaceId,
            RenderPlanVersionRef planVersion,
            RenderSourceSnapshot sourceSnapshot,
            DevRenderProfile profile,
            List<Map<String, Object>> typedInputs,
            List<RequiredCompanionArtifact> requiredCompanionArtifacts,
            Map<String, Object> expectedExactTargetRef,
            Map<String, Object> expectedSourceSnapshotValue,
            Map<String, Object> expectedProfileValue) {
        OwnerResolved {
            workspaceId = text(workspaceId, "workspaceId");
            typedInputs = immutableMapList(typedInputs);
            requiredCompanionArtifacts = List.copyOf(requiredCompanionArtifacts);
            expectedExactTargetRef = immutableMap(expectedExactTargetRef);
            expectedSourceSnapshotValue = immutableMap(expectedSourceSnapshotValue);
            expectedProfileValue = immutableMap(expectedProfileValue);
        }
    }

    private MediaCanonicalRecorderRenderPlanResolver() { }

    static Resolved resolve(
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            Instant observedAt) {
        return resolve(request, authenticated, projectTimelineOwner, observedAt, null);
    }

    /** Private owner composition. Public submit cannot supply an authority callback. */
    static Resolved resolve(
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            Instant observedAt,
            CurrentRegisteredCreditAuthority creditAuthority) {
        return resolve(request, authenticated, projectTimelineOwner, observedAt, null, creditAuthority, null);
    }

    static Resolved resolveWithRecorderSourceOwners(
            MediaCanonicalJobSubmitRequest request, AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner, Instant observedAt,
            CurrentCaptureReceiptReader captureReader, CurrentRegisteredCreditAuthority creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority) {
        return resolve(request, authenticated, projectTimelineOwner, observedAt, captureReader, creditAuthority,
                narrationAuthority);
    }

    private static Resolved resolve(
            MediaCanonicalJobSubmitRequest request, AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner, Instant observedAt,
            CurrentCaptureReceiptReader captureReader, CurrentRegisteredCreditAuthority creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authenticated, "authenticated");
        Objects.requireNonNull(observedAt, "observedAt");
        MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision = request.projectRevisionRef();
        if (requestedRevision == null) {
            throw failure("SOURCE_UNAVAILABLE", "project-free final render is outside the admitted recorder binding");
        }
        OwnerResolved ownerResolved = resolveOwner(requestedRevision, authenticated, projectTimelineOwner,
                text(request.canonicalRequest().get("purposeRef"), "purposeRef"), captureReader, creditAuthority,
                narrationAuthority, true);
        assertCallerSourceAndProfile(request, ownerResolved.expectedExactTargetRef(),
                ownerResolved.expectedSourceSnapshotValue(), ownerResolved.profile(), ownerResolved.typedInputs());
        List<Map<String, Object>> companionValues = ownerResolved.requiredCompanionArtifacts().stream()
                .map(RequiredCompanionArtifact::toJsonValue).toList();
        String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                request.canonicalRequest(), request.directRequestFields(), authenticated, companionValues);
        Map<String, Object> confirmation = object(
                request.directRequestFields().get("explicitConfirmation"), "explicitConfirmation");
        Map<String, Object> receipt = MediaRuntime.canonicalRenderConfirmationReceipt(
                confirmation, authenticated, request.requestId(), ownerResolved.planVersion(),
                immutableInputFingerprint, observedAt);

        PlanSnapshot plan = ownerResolved.plan();
        RendererRequest renderer = new RendererRequest(
                request.requestId(), plan.projectRevision().projectId(), plan.projectRevision().revisionId(),
                plan.timelineSnapshot().timelineId(), plan.timelineSnapshot().semanticVersionId(),
                plan.timelineSnapshot(), ownerResolved.profile(), plan.orderedRoleSources(),
                plan.exactOrderedCaptionClipRefs(), plan.creditSlate(), FPS, 1, plan.finalDurationFrames(),
                MAX_OUTPUT_BYTES, OUTPUT_SLOT, plan.captionSidecarRequired());
        SourceRightsRequirements sourceRights = new SourceRightsRequirements(
                text(request.canonicalRequest().get("purpose"), "purpose"),
                text(request.canonicalRequest().get("purposeRef"), "purposeRef"),
                plan.orderedRoleSources(), plan.orderedSourceVersionRefs());
        Map<String, Object> purposeFields = Map.of(
                "purpose", sourceRights.purpose(), "purposeRef", sourceRights.purposeRef());
        return new Resolved(plan, ownerResolved.workspaceId(), ownerResolved.planVersion(), ownerResolved.sourceSnapshot(),
                ownerResolved.profile(), ownerResolved.typedInputs(), ownerResolved.requiredCompanionArtifacts(),
                immutableInputFingerprint, receipt, renderer, sourceRights, purposeFields,
                ownerResolved.expectedExactTargetRef(), ownerResolved.expectedSourceSnapshotValue(),
                ownerResolved.expectedProfileValue());
    }

    /** Resolves all immutable owner-derived values before caller selectors or confirmation are considered. */
    @FunctionalInterface
    interface CurrentCaptureReceiptReader {
        /** Read an already committed, currently authorized capture receipt from the capture and artifact owners. */
        Optional<CaptureFinalizationReceipt> find(CaptureAttemptIdentity attempt, String receiptRef,
                MediaArtifactVersionReference artifact, AuthenticatedPrincipal reader, String renderPurposeRef);
    }

    static OwnerResolved resolveOwner(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner) {
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner, null, null, null, null);
    }

    /** Strict recorder provenance lane. Every VIDEO occurrence requires committed classification. */
    static OwnerResolved resolveOwnerWithVideoProvenance(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            String renderPurposeRef,
            CurrentCaptureReceiptReader captureReader) {
        if (renderPurposeRef == null || renderPurposeRef.isBlank()) {
            throw new IllegalArgumentException("recorder render purpose is required");
        }
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner,
                renderPurposeRef, Objects.requireNonNull(captureReader, "captureReader"), null, null);
    }

    /** Current phase-specific authority to consume a registered credit candidate, distinct from its receipt. */
    @FunctionalInterface
    interface CurrentCreditUsePolicy {
        boolean permits(RegisteredCreditUse use, Actor actor, MediaRecorderCreditRegistration.Request request,
                        Instant observedAt);
    }

    /** Binds the owner port to a private exact request and the existing artifact receipt readback. */
    static CurrentRegisteredCreditAuthority registeredCreditAuthority(
            MediaArtifactStore artifactOwner, MediaRecorderCreditRegistration.Request request,
            CurrentCreditUsePolicy policy) {
        Objects.requireNonNull(artifactOwner, "artifactOwner");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(policy, "policy");
        return (use, actor, revision, timeline, clip) -> {
            var selectors = clip.registeredCreditSource();
            if (selectors == null || !actor.tenantId().equals(request.tenantId())
                    || !actor.principalId().equals(request.principalId())
                    || !revision.tenantId().equals(request.tenantId())
                    || !revision.projectId().equals(request.projectId())
                    || !revision.revisionId().equals(request.revisionId())
                    || !timeline.timelineId().equals(request.timelineId())
                    || !timeline.semanticVersionId().equals(request.timelineVersion())
                    || !selectors.authoredRevisionId().equals(request.revisionId())
                    || !selectors.registrationRequestId().equals(request.requestId())
                    || !selectors.candidateSha256().equals("sha256:" + request.digest())
                    || !matchesCreditRegistrationInputs(timeline, request)) {
                return false;
            }
            var version = new MediaArtifactVersionReference(clip.source().artifactId(),
                    clip.source().artifactVersionId());
            try {
                return artifactOwner.findRecorderCreditRegistration(request, (exact, observedAt) ->
                                request.equals(exact) && policy.permits(use, actor, exact, observedAt))
                        .filter(receipt -> receipt.request().equals(request) && receipt.artifact().equals(version)
                                && receipt.receiptRef().equals(selectors.registrationReceiptRef()))
                        .flatMap(receipt -> artifactOwner.artifact(actor.tenantId(), version))
                        .filter(artifact -> artifact.tenantId().equals(request.tenantId())
                                && artifact.principalId().equals(request.principalId())
                                && "image/png".equals(artifact.contentType())
                                && artifact.sizeBytes() == request.byteLength()
                                && artifact.sha256().equals(request.digest()))
                        .isPresent();
            } catch (RuntimeException unavailable) {
                return false;
            }
        };
    }

    static boolean matchesCreditRegistrationInputs(
            TimelineSnapshot timeline, MediaRecorderCreditRegistration.Request request) {
        var selected = request.textInputs().stream()
                .map(text -> Map.entry(text.editId(), text.layerRef())).toList();
        Map<String, Integer> order = new HashMap<>();
        timeline.graph().tracks().forEach(track -> order.put(track.trackId(), track.order()));
        var credits = timeline.graph().authoredTextSegments().stream()
                .filter(segment -> segment.kind() == AuthoredTextKind.CREDITS
                        && selected.contains(Map.entry(segment.editOperationId(), segment.layerRef())))
                .sorted(Comparator.comparingInt(segment -> order.get(segment.layerRef()))).toList();
        if (credits.size() != request.textInputs().size()) return false;
        for (int index = 0; index < credits.size(); index++) {
            var segment = credits.get(index);
            var text = request.textInputs().get(index);
            if (!segment.editOperationId().equals(text.editId()) || !segment.layerRef().equals(text.layerRef())
                    || !segment.approvedTextVersionRef().equals(text.versionRef())
                    || !segment.layoutRef().equals(request.layoutRef())
                    || !segment.typographyRef().equals(request.typographyRef())
                    || !request.rightsRefs().containsAll(segment.sourceRightsDecisionRefs())) {
                return false;
            }
        }
        return true;
    }

    static OwnerResolved resolveOwnerWithRegisteredCredit(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated, MediaDevProjectTimelineRuntime projectTimelineOwner,
            CurrentRegisteredCreditAuthority creditAuthority) {
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner, null, null,
                Objects.requireNonNull(creditAuthority, "creditAuthority"), null);
    }

    /** Internal recorder path with independently current capture and compiled-credit owner readback. */
    static OwnerResolved resolveOwnerWithRecorderProvenance(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated, MediaDevProjectTimelineRuntime projectTimelineOwner,
            String renderPurposeRef, CurrentCaptureReceiptReader captureReader,
            CurrentRegisteredCreditAuthority creditAuthority) {
        if (renderPurposeRef == null || renderPurposeRef.isBlank()) {
            throw new IllegalArgumentException("recorder render purpose is required");
        }
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner, renderPurposeRef,
                Objects.requireNonNull(captureReader, "captureReader"),
                Objects.requireNonNull(creditAuthority, "creditAuthority"), null);
    }

    static OwnerResolved resolveOwnerWithRecorderNarration(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated, MediaDevProjectTimelineRuntime projectTimelineOwner,
            String renderPurposeRef, CurrentCaptureReceiptReader captureReader,
            CurrentRegisteredCreditAuthority creditAuthority, MediaRecorderFileNarrationAuthority narrationAuthority) {
        if (renderPurposeRef == null || renderPurposeRef.isBlank()) {
            throw new IllegalArgumentException("recorder render purpose is required");
        }
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner, renderPurposeRef,
                Objects.requireNonNull(captureReader, "captureReader"),
                Objects.requireNonNull(creditAuthority, "creditAuthority"),
                Objects.requireNonNull(narrationAuthority, "narrationAuthority"));
    }

    private static OwnerResolved resolveOwner(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision,
            AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner,
            String renderPurposeRef,
            CurrentCaptureReceiptReader captureReader,
            CurrentRegisteredCreditAuthority creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority) {
        return resolveOwner(requestedRevision, authenticated, projectTimelineOwner, renderPurposeRef,
                captureReader, creditAuthority, narrationAuthority, false);
    }

    private static OwnerResolved resolveOwner(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision, AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner, String renderPurposeRef,
            CurrentCaptureReceiptReader captureReader, CurrentRegisteredCreditAuthority creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority, boolean preserveLegacySources) {
        Objects.requireNonNull(requestedRevision, "requestedRevision");
        Objects.requireNonNull(authenticated, "authenticated");
        MediaCanonicalRenderProjectSourceResolver.ProjectSourceSubset ownerSource;
        try {
            ownerSource = MediaCanonicalRenderProjectSourceResolver.resolve(
                    requestedRevision, authenticated, projectTimelineOwner);
        } catch (MediaCanonicalRenderProjectSourceResolver.ResolutionFailure unavailable) {
            throw new ResolutionFailure(unavailable.errorCode(), unavailable.getMessage(), unavailable);
        }

        Revision revision = ownerSource.revision();
        TimelineSnapshot timeline = ownerSource.timelineSnapshot();
        final String workspaceId;
        try {
            var project = projectTimelineOwner.project(authenticated.tenantId(), authenticated.principalId(),
                    revision.projectId());
            if (!project.tenantId().equals(authenticated.tenantId())
                    || !project.projectId().equals(revision.projectId())
                    || !project.ownerPrincipalId().equals(authenticated.principalId())) {
                throw failure("SOURCE_UNAVAILABLE", "the exact current project workspace is unavailable");
            }
            workspaceId = project.workspaceId();
        } catch (RuntimeException unavailable) {
            throw new ResolutionFailure("SOURCE_UNAVAILABLE",
                    "the exact current project workspace could not be resolved", unavailable);
        }
        DevRenderProfile profile = resolveProfile(revision, authenticated);
        Projection projection = projectTimeline(revision, timeline, authenticated.tenantId());
        boolean hasRecorderCapture = timeline.graph().clips().stream().anyMatch(clip ->
                clip.videoSourceProvenance() != null
                        && clip.videoSourceProvenance().provenanceClass() == VideoProvenanceClass.RECORDER_CAPTURE);
        var captureBindings = captureReceiptBindings(timeline, projection, authenticated, renderPurposeRef,
                preserveLegacySources && !hasRecorderCapture ? null : captureReader);
        var creditBinding = registeredCreditBinding(projectTimelineOwner, authenticated, revision, timeline,
                projection.creditSlate().clipId(), creditAuthority);
        boolean hasFileNarration = timeline.graph().clips().stream().anyMatch(clip -> clip.fileNarrationSource() != null);
        var narrationBindings = registeredNarrationBindings(authenticated, workspaceId, revision, timeline, renderPurposeRef,
                preserveLegacySources && !hasFileNarration ? null : narrationAuthority);
        if (!ownerSource.orderedArtifactVersionRefs().equals(projection.orderedSourceVersionRefs())) {
            throw failure("SOURCE_UNAVAILABLE",
                    "timeline owner source order does not match the complete role-resolved plan source manifest");
        }
        Map<String, Object> revisionRef = projectRevisionRef(revision);
        Map<String, Object> snapshotBase = Map.of(
                "artifactVersionRefs", projection.orderedSourceVersionRefs().stream()
                        .map(RenderSourceArtifactVersionRef::toJsonValue).toList(),
                "projectBacked", true,
                "projectRevisionRef", revisionRef);
        String snapshotId = snapshotId(revision, timeline, projection.orderedSourceVersionRefs());
        Map<String, Object> sourceSnapshotValue = new LinkedHashMap<>();
        sourceSnapshotValue.put("snapshotId", snapshotId);
        sourceSnapshotValue.putAll(snapshotBase);
        String snapshotDigest = prefixedDigest(MediaJobRequestFingerprint.canonicalJson(sourceSnapshotValue));
        sourceSnapshotValue.put("snapshotDigest", snapshotDigest);
        // The digest payload excludes the digest field itself.
        RenderSourceSnapshot sourceSnapshot = new RenderSourceSnapshot(
                snapshotId, projection.orderedSourceVersionRefs(), snapshotDigest, true,
                MediaJobRequestFingerprint.canonicalJson(revisionRef));
        List<Map<String, Object>> typedInputs = projection.orderedSourceVersionRefs().stream()
                .map(RenderSourceArtifactVersionRef::toJsonValue).toList();

        // Preserve occurrence order for the immutable timing digest and companion source list.
        String captionTimingDigest = prefixedDigest(MediaJobRequestFingerprint.canonicalJson(
                projection.exactOrderedCaptionClipRefs().stream().map(RoleBoundSource::toJsonValue).toList()));
        List<RequiredCompanionArtifact> companions = projection.exactOrderedCaptionClipRefs().isEmpty()
                ? List.of()
                : List.of(new RequiredCompanionArtifact(
                        RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR,
                        OUTPUT_SLOT,
                        projection.exactOrderedCaptionClipRefs().stream()
                                .map(RoleBoundSource::sourceVersion).toList(),
                        new CaptionTimingBinding(CaptionTimingBinding.SCHEMA_ID, captionTimingDigest,
                                CaptionTimingBinding.COMPARISON_RULE)));
        List<Map<String, Object>> companionValues = companions.stream()
                .map(RequiredCompanionArtifact::toJsonValue).toList();

        Map<String, Object> canonicalMaterial = canonicalPlanMaterial(
                revision, timeline, projection, profile, sourceSnapshotValue, companionValues, captureBindings,
                creditBinding, narrationBindings);
        byte[] planDigestBytes = sha256(MediaJobRequestFingerprint.canonicalJson(canonicalMaterial)
                .getBytes(StandardCharsets.UTF_8));
        String planFingerprint = "sha256:" + java.util.HexFormat.of().formatHex(planDigestBytes);
        String planId = "rp-" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(java.util.Arrays.copyOf(planDigestBytes, 24));
        RenderPlanVersionRef planVersion = new RenderPlanVersionRef(
                authenticated.tenantId(), planId, planFingerprint);
        Map<String, Object> expectedTargetRef = Map.of(
                "objectType", "media.domain.resolved-plan",
                "identity", Map.of("tenantId", authenticated.tenantId(), "planId", planId),
                "exactVersion", Map.of("planId", planId, "fingerprint", planFingerprint));
        PlanSnapshot plan = new PlanSnapshot(
                revision, timeline, projection.orderedRoleSources(), projection.orderedSourceVersionRefs(),
                projection.exactOrderedCaptionClipRefs(), projection.creditSlate(), List.of(), projection.finalDuration(),
                projection.finalDurationFrames(), !projection.exactOrderedCaptionClipRefs().isEmpty(),
                List.of(new OutputSlot(OUTPUT_SLOT, "final-playable-recording")), canonicalMaterial);
        return new OwnerResolved(plan, workspaceId, planVersion, sourceSnapshot, profile, typedInputs, companions,
                expectedTargetRef, sourceSnapshotValue, profile.requestValue());
    }

    private static void assertCallerSourceAndProfile(
            MediaCanonicalJobSubmitRequest request,
            Map<String, Object> expectedTarget,
            Map<String, Object> expectedSourceSnapshot,
            DevRenderProfile expectedProfile,
            List<Map<String, Object>> expectedTypedInputs) {
        Map<String, Object> direct = request.directRequestFields();
        Object targetRefs = direct.get("exactTargetRefs");
        if (!(targetRefs instanceof List<?> targetList) || targetList.size() != 1
                || !expectedTarget.equals(targetList.getFirst())) {
            throw failure("PLAN_UNAVAILABLE", "caller plan selectors do not match the owner-resolved exact plan");
        }
        if (!expectedSourceSnapshot.equals(direct.get("sourceSnapshot"))) {
            throw failure("SOURCE_UNAVAILABLE", "caller source snapshot does not match the exact project and ordered plan sources");
        }
        if (!expectedProfile.requestValue().equals(request.canonicalRequest().get("profile"))
                || !expectedProfile.version().profileRef().equals(direct.get("renderProfileRef"))) {
            throw failure("PROFILE_UNAVAILABLE", "caller profile selectors do not match the immutable DEV render profile");
        }
        if (!expectedTypedInputs.equals(request.canonicalRequest().get("typedInputs"))) {
            throw failure("SOURCE_UNAVAILABLE", "typedInputs do not equal the exact ordered source snapshot refs");
        }
        if (!(direct.get("destinationOptions") instanceof List<?> destinations) || !destinations.isEmpty()) {
            throw failure("UNSUPPORTED", "submit-render does not accept delivery destinations");
        }
    }

    private record Projection(
            List<RoleBoundSource> orderedRoleSources,
            List<RenderSourceArtifactVersionRef> orderedSourceVersionRefs,
            List<RoleBoundSource> exactOrderedCaptionClipRefs,
            CreditSlateBinding creditSlate,
            RationalTime finalDuration,
            long finalDurationFrames) { }

    private static Projection projectTimeline(Revision revision, TimelineSnapshot timeline, String tenantId) {
        var graph = timeline.graph();
        if (graph.clips().isEmpty() || graph.clips().size() > MAX_CLIPS) {
            throw failure("UNSUPPORTED", "the exact timeline must contain between one and 256 render clips");
        }
        Map<String, Track> tracks = new HashMap<>();
        for (Track track : graph.tracks()) tracks.put(track.trackId(), track);
        List<RoleBoundSource> roleSources = new ArrayList<>();
        List<RoleBoundSource> videoSources = new ArrayList<>();
        List<RoleBoundSource> audioSources = new ArrayList<>();
        List<RoleBoundSource> captionSources = new ArrayList<>();
        List<RoleBoundSource> creditSources = new ArrayList<>();
        int creditTracks = 0;
        for (Track track : graph.tracks()) {
            if (track.kind() == TrackKind.OVERLAY) {
                if (track.semanticRole() != TrackSemanticRole.CREDIT) {
                    throw failure("UNSUPPORTED", "overlay tracks without the source-defined CREDIT role are unsupported for final render");
                }
                creditTracks++;
            } else if (track.semanticRole() != null) {
                throw failure("UNSUPPORTED", "CREDIT semanticRole is valid only on OVERLAY tracks");
            }
        }
        if (creditTracks != 1) {
            throw failure("UNSUPPORTED", "final render requires exactly one OVERLAY track with semanticRole CREDIT");
        }
        for (Clip clip : graph.clips()) {
            Track track = tracks.get(clip.trackId());
            if (track == null) throw failure("UNSUPPORTED", "timeline clip has no owner-resolved track");
            if (clip.storyStart().clock() != Clock.STORY || clip.storyDuration().clock() != Clock.STORY) {
                throw failure("UNSUPPORTED", "render clip story timing must use the exact STORY clock");
            }
            requireExactSourceDuration(clip);
            RationalTime storyEnd;
            try {
                storyEnd = clip.storyEnd();
            } catch (RuntimeException unrepresentable) {
                throw new ResolutionFailure("UNSUPPORTED", "clip story end is not exactly representable", unrepresentable);
            }
            requireFrameBoundary(clip.storyStart());
            requireFrameBoundary(storyEnd);
            RenderSourceArtifactVersionRef source = new RenderSourceArtifactVersionRef(
                    revision.tenantId(), clip.source().artifactId(), clip.source().artifactVersionId());
            if (!tenantId.equals(source.tenantId())) {
                throw failure("SOURCE_NOT_FOUND_OR_NOT_VISIBLE", "timeline source version is outside the authenticated tenant");
            }
            SourceRole role = switch (track.kind()) {
                case VIDEO -> SourceRole.CAPTURE;
                case AUDIO -> SourceRole.NARRATION;
                case CAPTION -> SourceRole.CAPTION;
                case OVERLAY -> SourceRole.CREDIT;
            };
            RoleBoundSource bound = new RoleBoundSource(role, clip.clipId(), clip.sceneId(), clip.trackId(), source,
                    clip.sourceIn(), clip.sourceOut(), clip.storyStart(), storyEnd);
            roleSources.add(bound);
            switch (role) {
                case CAPTURE -> videoSources.add(bound);
                case NARRATION -> audioSources.add(bound);
                case CAPTION -> captionSources.add(bound);
                case CREDIT -> creditSources.add(bound);
            }
        }
        if (videoSources.isEmpty()) throw failure("UNSUPPORTED", "final render requires at least one VIDEO capture source");
        if (creditSources.size() != 1) throw failure("UNSUPPORTED", "CREDIT track must contain exactly one clip");

        RationalTime finalEnd = videoSources.stream().map(RoleBoundSource::storyEnd)
                .max(RationalTime::compareTo)
                .orElseThrow(() -> failure("UNSUPPORTED", "VIDEO sequence has no final STORY endpoint"));
        RationalTime minimumDuration = new RationalTime(5, 1, 1, Clock.STORY);
        RationalTime maximumDuration = new RationalTime(MAX_DURATION_SECONDS, 1, 1, Clock.STORY);
        if (finalEnd.compareTo(minimumDuration) < 0 || finalEnd.compareTo(maximumDuration) > 0) {
            throw failure("UNSUPPORTED", "VIDEO sequence duration must be within the exact 5 to 86400 second profile bounds");
        }
        RoleBoundSource credit = creditSources.getFirst();
        if (!credit.storyEnd().equals(finalEnd)
                || !credit.storyStart().plus(minimumDuration).equals(finalEnd)
                || !seconds(credit.storyEnd()).subtract(seconds(credit.storyStart()))
                        .equals(seconds(minimumDuration))) {
            throw failure("UNSUPPORTED", "CREDIT clip must occupy the exact final five STORY seconds of the VIDEO sequence");
        }
        validateVideoSequence(videoSources, finalEnd);
        validateNoOverlap(audioSources, "AUDIO narration");
        validateNoOverlap(captionSources, "CAPTION source");
        if (audioSources.stream().anyMatch(source -> source.storyEnd().compareTo(finalEnd) > 0)
                || captionSources.stream().anyMatch(source -> source.storyEnd().compareTo(finalEnd) > 0)) {
            throw failure("UNSUPPORTED", "AUDIO or CAPTION source intervals may not extend beyond finalPlanDuration");
        }
        long durationFrames = frameIndex(finalEnd);
        if (durationFrames > MAX_DURATION_SECONDS * FPS) {
            throw failure("UNSUPPORTED", "final render exceeds the profile frame budget");
        }
        List<RenderSourceArtifactVersionRef> orderedRefs = roleSources.stream()
                .map(RoleBoundSource::sourceVersion).toList();
        List<RoleBoundSource> exactCaptionRefs = List.copyOf(captionSources);
        CreditSlateBinding creditSlate = new CreditSlateBinding(
                credit.clipId(), credit.sourceVersion(), credit.storyStart(), credit.storyEnd(), true, true);
        return new Projection(List.copyOf(roleSources), orderedRefs, exactCaptionRefs,
                creditSlate, finalEnd, durationFrames);
    }

    private static List<Map<String, Object>> captureReceiptBindings(
            TimelineSnapshot timeline, Projection projection, AuthenticatedPrincipal reader, String renderPurposeRef,
            CurrentCaptureReceiptReader captureReader) {
        Map<String, Clip> clips = new HashMap<>();
        for (Clip clip : timeline.graph().clips()) clips.put(clip.clipId(), clip);
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (var source : projection.orderedRoleSources()) {
            if (source.role() != SourceRole.CAPTURE) continue;
            var provenance = clips.get(source.clipId()).videoSourceProvenance();
            if (captureReader == null) {
                if (provenance != null && provenance.provenanceClass() == VideoProvenanceClass.RECORDER_CAPTURE) {
                    throw failure("SOURCE_UNAVAILABLE", "owner capture receipt is unavailable for the legacy render binding");
                }
                continue;
            }
            if (provenance == null) throw failure("SOURCE_UNAVAILABLE", "VIDEO provenance is unresolved for the exact clip");
            if (provenance.provenanceClass() == VideoProvenanceClass.OTHER_REGISTERED_VIDEO) {
                bindings.add(Map.of("clipId", source.clipId(), "provenanceClass", provenance.provenanceClass().name()));
                continue;
            }
            var artifact = new MediaArtifactVersionReference(source.sourceVersion().artifactId(), source.sourceVersion().versionId());
            var capture = captureReader.find(provenance.captureAttempt(), provenance.captureFinalizationReceiptRef(),
                    artifact, reader, renderPurposeRef).filter(receipt -> receipt.attempt().attemptIdentity().equals(provenance.captureAttempt())
                    && receipt.receiptRef().equals(provenance.captureFinalizationReceiptRef())
                    && receipt.exactArtifactVersionRef().equals(artifact)).orElseThrow(
                            () -> failure("SOURCE_UNAVAILABLE", "the exact current capture receipt could not be resolved"));
            var clock = capture.attempt().encodedOutput().clockMapping();
            var interval = clock.encodedInterval();
            if (clock.encodedOrigin() != 0 || interval.startInclusive() < 0 || !clock.discontinuities().isEmpty()) {
                throw failure("UNSUPPORTED", "capture clock is incompatible with zero-origin render trimming");
            }
            var rate = clock.encodedTimebaseOrSampleRate();
            var start = new RationalTime(interval.startInclusive(), rate.numerator(), rate.denominator(), Clock.SOURCE_PRESENTATION);
            var end = new RationalTime(interval.endExclusive(), rate.numerator(), rate.denominator(), Clock.SOURCE_PRESENTATION);
            if (source.sourceIn().compareTo(start) < 0 || source.sourceOut().compareTo(end) > 0) {
                throw failure("SOURCE_UNAVAILABLE", "clip source interval is outside the exact encoded capture");
            }
            bindings.add(Map.of("clipId", source.clipId(), "provenanceClass", provenance.provenanceClass().name(),
                    "captureReceiptRef", capture.receiptRef(), "exactArtifactVersionRef", artifact.canonicalRef()));
        }
        return captureReader == null ? null : List.copyOf(bindings);
    }

    private static void validateVideoSequence(List<RoleBoundSource> video, RationalTime finalDuration) {
        List<RoleBoundSource> ordered = video.stream().sorted(Comparator
                .comparing(RoleBoundSource::storyStart).thenComparing(RoleBoundSource::clipId)).toList();
        RationalTime cursor = new RationalTime(0, 1, 1, Clock.STORY);
        for (RoleBoundSource clip : ordered) {
            if (!clip.storyStart().equals(cursor)) {
                throw failure("UNSUPPORTED", "VIDEO sequence gaps, overlaps and transitions are undefined by this binding");
            }
            cursor = clip.storyEnd();
        }
        if (!cursor.equals(finalDuration)) {
            throw failure("UNSUPPORTED", "VIDEO sequence must end at the exact finalPlanDuration");
        }
    }

    private static void validateNoOverlap(List<RoleBoundSource> sources, String label) {
        List<RoleBoundSource> ordered = sources.stream().sorted(Comparator
                .comparing(RoleBoundSource::storyStart).thenComparing(RoleBoundSource::clipId)).toList();
        RationalTime previousEnd = null;
        for (RoleBoundSource source : ordered) {
            if (previousEnd != null && source.storyStart().compareTo(previousEnd) < 0) {
                throw failure("UNSUPPORTED", label + " overlap or mix policy is undefined by this binding");
            }
            previousEnd = source.storyEnd();
        }
    }

    private static void requireFrameBoundary(RationalTime time) {
        if (time.clock() != Clock.STORY) throw failure("UNSUPPORTED", "render boundaries must use STORY time");
        frameIndex(time);
    }

    private static long frameIndex(RationalTime time) {
        BigInteger numerator = BigInteger.valueOf(time.ticks())
                .multiply(BigInteger.valueOf(time.rateDenominator()))
                .multiply(BigInteger.valueOf(FPS));
        BigInteger denominator = BigInteger.valueOf(time.rateNumerator());
        BigInteger[] division = numerator.divideAndRemainder(denominator);
        if (division[1].signum() != 0) {
            throw failure("UNSUPPORTED", "a STORY boundary is not exactly representable at CFR 30");
        }
        try {
            return division[0].longValueExact();
        } catch (ArithmeticException outOfRange) {
            throw new ResolutionFailure("UNSUPPORTED", "STORY boundary exceeds the supported frame range", outOfRange);
        }
    }

    private static void requireExactSourceDuration(Clip clip) {
        Fraction sourceStart = seconds(clip.sourceIn());
        Fraction sourceEnd = seconds(clip.sourceOut());
        Fraction storyDuration = seconds(clip.storyDuration());
        if (!sourceEnd.subtract(sourceStart).equals(storyDuration)) {
            throw failure("UNSUPPORTED", "source and STORY clip durations differ; no retiming mapping is defined");
        }
    }

    private record Fraction(BigInteger numerator, BigInteger denominator) {
        Fraction {
            BigInteger gcd = numerator.gcd(denominator);
            numerator = numerator.divide(gcd);
            denominator = denominator.divide(gcd);
        }
        Fraction subtract(Fraction other) {
            return new Fraction(
                    numerator.multiply(other.denominator).subtract(other.numerator.multiply(denominator)),
                    denominator.multiply(other.denominator));
        }
    }

    private static Fraction seconds(RationalTime time) {
        return new Fraction(BigInteger.valueOf(time.ticks()).multiply(BigInteger.valueOf(time.rateDenominator())),
                BigInteger.valueOf(time.rateNumerator()));
    }

    private static Map<String, Object> registeredCreditBinding(
            MediaDevProjectTimelineRuntime owner, AuthenticatedPrincipal reader, Revision revision,
            TimelineSnapshot timeline, String clipId, CurrentRegisteredCreditAuthority authority) {
        Graph graph = timeline.graph();
        Clip clip = graph.clips().stream().filter(value -> value.clipId().equals(clipId)).findFirst().orElseThrow();
        var source = clip.registeredCreditSource();
        boolean authoredCredits = graph.authoredTextSegments().stream()
                .anyMatch(segment -> segment.kind() == AuthoredTextKind.CREDITS);
        if (!authoredCredits && source == null) return null;
        if (!authoredCredits || source == null || authority == null
                || !source.authoredRevisionId().equals(revision.parentRevisionId())) {
            throw failure("SOURCE_UNAVAILABLE", "the authored CREDIT clip requires exact registered successor provenance");
        }
        Revision base = owner.revision(reader.tenantId(), reader.principalId(), revision.projectId(),
                source.authoredRevisionId());
        TimelineSnapshot baseTimeline = base.timelines().stream()
                .filter(value -> value.timelineId().equals(timeline.timelineId())).findFirst()
                .orElseThrow(() -> failure("SOURCE_UNAVAILABLE", "authored CREDIT timeline is unavailable"));
        Graph withoutCredit = new Graph(graph.timelineId(), graph.scenes(), graph.tracks(),
                graph.clips().stream().filter(value -> !value.clipId().equals(clipId)).toList(),
                graph.authoredTextSegments());
        if (!baseTimeline.graph().equals(withoutCredit)
                || !timelineGraphValue(baseTimeline).equals(timelineGraphValue(
                        new TimelineSnapshot(baseTimeline.semanticVersionId(), withoutCredit)))
                || !authority.allows(RegisteredCreditUse.RENDER, new Actor(reader.tenantId(), reader.principalId()),
                        base, baseTimeline, clip)) {
            throw failure("SOURCE_UNAVAILABLE", "authored CREDIT source or current authority does not match");
        }
        return Map.of("authoredRevisionId", source.authoredRevisionId(),
                "authoredTimelineVersion", baseTimeline.semanticVersionId(),
                "creditClipId", clipId, "candidateSha256", source.candidateSha256(),
                "registrationRequestId", source.registrationRequestId(),
                "registrationReceiptRef", source.registrationReceiptRef(),
                "artifactId", clip.source().artifactId(), "artifactVersionId", clip.source().artifactVersionId());
    }

    private static List<Map<String, Object>> registeredNarrationBindings(AuthenticatedPrincipal authenticated,
            String workspaceId, Revision revision, TimelineSnapshot timeline, String purpose,
            MediaRecorderFileNarrationAuthority authority) {
        var audioTracks = timeline.graph().tracks().stream().filter(track -> track.kind() == TrackKind.AUDIO)
                .map(Track::trackId).collect(java.util.stream.Collectors.toSet());
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (Clip clip : timeline.graph().clips()) {
            if (!audioTracks.contains(clip.trackId())) continue;
            var narration = clip.fileNarrationSource();
            if (narration == null && authority == null) continue;
            if (narration == null || authority == null || !authority.permits(authenticated, workspaceId,
                    revision.projectId(),
                    revision.revisionId(), timeline.semanticVersionId(), purpose, clip)) {
                throw failure("SOURCE_UNAVAILABLE", "exact current FILE narration performance authority is unavailable");
            }
            bindings.add(Map.of("clipId", clip.clipId(), "narrationId", narration.narrationId(),
                    "approvedScriptVersionRef", narration.approvedScript().canonicalRef(), "locale", narration.locale(),
                    "purposeRef", narration.purposeRef(), "audioContentSha256", narration.contentSha256(),
                    "performanceApprovalRef", narration.performanceApprovalRef(), "voiceRightsRef", narration.voiceRightsRef(),
                    "sourceTimeMapRef", narration.timeMapRef()));
        }
        return List.copyOf(bindings);
    }

    private static Map<String, Object> canonicalPlanMaterial(
            Revision revision,
            TimelineSnapshot timeline,
            Projection projection,
            DevRenderProfile profile,
            Map<String, Object> sourceSnapshotValue,
            List<Map<String, Object>> companionValues,
            List<Map<String, Object>> captureBindings,
            Map<String, Object> creditBinding, List<Map<String, Object>> narrationBindings) {
        Map<String, Object> outputPolicy = new LinkedHashMap<>();
        outputPolicy.put("requiredOutputSlotCount", 1);
        outputPolicy.put("requiredOutputKind", "final-playable-recording");
        outputPolicy.put("outputSlotRefs", List.of(OUTPUT_SLOT));
        outputPolicy.put("companionArtifactPolicyRef", profile.output().get("companionArtifactPolicyRef"));
        outputPolicy.put("companionArtifacts", profile.output().get("companionArtifacts"));
        outputPolicy.put("partialSuccessAllowed", false);
        outputPolicy.put("deliveryOptions", List.of());
        outputPolicy.put("artifactRegistrationPolicy", profile.output().get("artifactRegistrationPolicy"));
        outputPolicy.put("finalDuration", rationalValue(projection.finalDuration()));
        outputPolicy.put("frameCount", projection.finalDurationFrames());
        outputPolicy.put("requiredCompanionArtifacts", companionValues);
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("schemaVersion", PLAN_SCHEMA);
        material.put("trustedContext", Map.of("tenantId", revision.tenantId()));
        material.put("exactProjectRevisionRef", projectRevisionRef(revision));
        material.put("exactTimelineSnapshotIdentity", Map.of(
                "timelineId", timeline.timelineId(), "semanticVersionId", timeline.semanticVersionId()));
        material.put("canonicalTimelineGraph", timelineGraphValue(timeline));
        material.put("orderedFullArtifactVersionRefs", projection.orderedSourceVersionRefs().stream()
                .map(RenderSourceArtifactVersionRef::toJsonValue).toList());
        if (captureBindings != null) material.put("videoProducerBindings", captureBindings);
        if (creditBinding != null) material.put("registeredCreditBinding", creditBinding);
        if (!narrationBindings.isEmpty()) material.put("registeredFileNarrationBindings", narrationBindings);
        material.put("persistedMediaRunRefs", List.of());
        material.put("renderProfileIdentityAndConfigurationDigest", profile.planIdentityAndDigest());
        material.put("sourceSnapshot", sourceSnapshotValue);
        material.put("outputSlotAndPolicy", immutableMap(outputPolicy));
        return immutableMap(material);
    }

    private static Map<String, Object> timelineGraphValue(TimelineSnapshot snapshot) {
        var graph = snapshot.graph();
        List<Map<String, Object>> scenes = graph.scenes().stream().map(scene -> Map.<String, Object>of(
                "sceneId", scene.sceneId(), "order", scene.order())).toList();
        List<Map<String, Object>> tracks = graph.tracks().stream().map(track -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("trackId", track.trackId());
            value.put("sceneId", track.sceneId());
            value.put("kind", track.kind().name());
            value.put("order", track.order());
            if (track.semanticRole() != null) value.put("semanticRole", track.semanticRole().name());
            return immutableMap(value);
        }).toList();
        List<Map<String, Object>> clips = graph.clips().stream().map(clip -> Map.<String, Object>of(
                "clipId", clip.clipId(),
                "sceneId", clip.sceneId(),
                "trackId", clip.trackId(),
                "source", Map.of("artifactId", clip.source().artifactId(),
                        "artifactVersionId", clip.source().artifactVersionId()),
                "sourceIn", rationalValue(clip.sourceIn()),
                "sourceOut", rationalValue(clip.sourceOut()),
                "storyStart", rationalValue(clip.storyStart()),
                "storyDuration", rationalValue(clip.storyDuration()))).toList();
        return Map.of("timelineId", graph.timelineId(), "scenes", scenes, "tracks", tracks, "clips", clips);
    }

    private static DevRenderProfile resolveProfile(Revision revision, AuthenticatedPrincipal authenticated) {
        if (!revision.tenantId().equals(authenticated.tenantId())) {
            throw failure("PROFILE_UNAVAILABLE", "render profile tenant does not match authenticated tenant");
        }
        Map<String, Object> identity = Map.of(
                "tenantId", revision.tenantId(),
                "projectId", revision.projectId(),
                "revisionId", revision.revisionId(),
                "profileId", PROFILE_ID,
                "profileVersion", PROFILE_VERSION);
        String profileVersionRef = PROFILE_OWNER + ":sha256:" + sha256Hex(
                MediaJobRequestFingerprint.canonicalJson(identity).getBytes(StandardCharsets.UTF_8));
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("resolution", "exact-uniform-even-dimensions-of-the-selected-VIDEO-source-versions; "
                + "mixed-or-odd-geometry-is-UNSUPPORTED; no-crop-or-stretch");
        configuration.put("containerProfileRef", "MP4-faststart");
        configuration.put("frameRateRational", Map.of("numerator", FPS, "denominator", 1));
        configuration.put("frameRateModeRef", "CFR");
        configuration.put("aspectRatioRational", "exact-width-to-height-ratio-of-resolved-output-geometry");
        configuration.put("timebaseRef", "exact-TimelineSnapshot.STORY-clock-and-rational-values; "
                + "no-clock-conversion-or-rescaling");
        configuration.put("durationPolicyRef", "exact-STORY-end-of-the-VIDEO-sequence; required-CREDIT-slate-"
                + "occupies-only-the-final-five-seconds-and-does-not-extend-duration; duration-at-least-5-seconds-"
                + "and-at-most-86400-seconds");
        configuration.put("codecProfileRef", "H.264-libx264-veryfast-CRF-18-video-plus-AAC-128-kbps-audio");
        configuration.put("colorSpace", "BT.709-limited-range-yuv420p");
        configuration.put("audioMixProfileRef", "ordered-AUDIO-narration-source-clips-at-exact-STORY-intervals; "
                + "undefined-overlap-or-mix-semantics-return-UNSUPPORTED");
        configuration.put("captionTreatmentRef", "parse-ordered-exact-CAPTION-WebVTT-source-versions; "
                + "mux-MP4-mov_text-track-and-produce-exactly-one-durable-WebVTT-companion-only-when-CAPTION-"
                + "sources-are-present; companion-cue-text-and-exact-rational-STORY-timing-match-the-mov_text-track");
        configuration.put("creditTreatmentRef", "require-exactly-one-full-frame-CREDIT-slate-for-the-final-five-"
                + "STORY-seconds; do-not-render-it-as-a-transparent-or-positioned-overlay");
        configuration.put("accessibilityProfile", "NOT_ASSESSED_BY_THIS_DEV_ONLY_CANDIDATE");
        configuration.put("qualityThresholds", List.of());
        configuration.put("maxOutputBytes", MAX_OUTPUT_BYTES);
        configuration.put("resourceBudget", Map.of("maxDurationSeconds", MAX_DURATION_SECONDS,
                "maxTotalSourceBytes", MAX_SOURCE_BYTES, "maxClips", MAX_CLIPS,
                "maxOutputBytes", MAX_OUTPUT_BYTES));
        configuration.put("licensingDecisionRef", "NOT_ESTABLISHED");
        configuration.put("outputSlotRefs", List.of(OUTPUT_SLOT));
        Map<String, Object> classificationPolicy = Map.of(
                "source", "host-resolved-exact-sourceSnapshot.artifactVersionRefs-and-their-persisted-artifact-classifications",
                "sourceRefs", "every-exact-source-version-including-caption-and-credit-sources; preserve-snapshot-order-and-repeated-occurrences",
                "floor", "INTERNAL",
                "rule", "maximum-of-INTERNAL-and-every-exact-source-artifact-classification",
                "classOrder", List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"),
                "publicRule", "PUBLIC-source-classification-is-below-the-INTERNAL-floor",
                "unknownOrMissing", "reject",
                "callerClassification", "never-authoritative; any-caller-value-must-equal-the-host-derived-classification-or-be-denied");
        Map<String, Object> expiryPolicy = Map.of(
                "anchor", "host-output-registration-time",
                "rule", "minimum-of-registration-time-plus-30-days-every-exact-source-artifact-expiresAt-and-every-accepted-current-source-rights-decision-expiresAt",
                "exactSourceRefs", "every-exact-sourceSnapshot.artifactVersionRef-including-caption-and-credit-sources",
                "rightsRefs", "every-current-source-rights-decision-bound-to-the-exact-sourceSnapshot-version",
                "storageRetention", "expiresAt-minus-host-output-registration-time",
                "remainingLifetime", "must-be-strictly-positive-at-registration",
                "callerExpiryOrRetention", "never-authoritative; any-caller-value-must-equal-the-host-derived-bound-or-be-denied");
        Map<String, Object> registrationPolicy = Map.of(
                "appliesTo", "single-required-playable-output-and-any-required-caption-WebVTT-companion",
                "classification", classificationPolicy,
                "expiresAt", expiryPolicy,
                "cap", "30-days; reused-existing-development-artifact-retention-cap",
                "failureCases", List.of(
                        "missing-or-malformed-source-classification",
                        "unknown-source-classification",
                        "caller-classification-downgrade",
                        "source-artifact-expired-at-registration",
                        "source-rights-decision-expired-at-registration",
                        "output-expiry-after-any-source-or-rights-expiry",
                        "output-expiry-after-30-day-cap",
                        "nonpositive-computed-retention"));
        Map<String, Object> output = Map.of(
                "requiredOutputSlotCount", 1,
                "requiredOutputKind", "final-playable-recording",
                "companionArtifactPolicyRef", ".product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml"
                        + "#objects/@id=media.recorder.production-run/finalRenderPlanBinding/companionArtifactPolicy",
                "companionArtifacts", "exactly-one-caption-WebVTT-companion-iff-sourceSnapshot-contains-CAPTION-"
                        + "source-versions;companion-is-not-a-playable-slot-or-outputVersionRef",
                "partialSuccessAllowed", false,
                "deliveryOptions", List.of(),
                "artifactRegistrationPolicy", registrationPolicy);
        Map<String, Object> configurationCopy = immutableMap(configuration);
        Map<String, Object> profileDigestMaterial = Map.of(
                "identity", identity, "configuration", configurationCopy, "output", output);
        String configurationDigest = prefixedDigest(MediaJobRequestFingerprint.canonicalJson(profileDigestMaterial));
        RenderProfileVersionRef version = new RenderProfileVersionRef(
                PROFILE_ID, PROFILE_VERSION, profileVersionRef, configurationDigest);
        return new DevRenderProfile(version, identity, configurationCopy, output,
                List.of(new OutputSlot(OUTPUT_SLOT, "final-playable-recording")));
    }

    private static String snapshotId(
            Revision revision, TimelineSnapshot timeline, List<RenderSourceArtifactVersionRef> orderedRefs) {
        Map<String, Object> material = Map.of(
                "projectRevisionRef", projectRevisionRef(revision),
                "timelineSnapshotIdentity", Map.of("timelineId", timeline.timelineId(),
                        "semanticVersionId", timeline.semanticVersionId()),
                "orderedArtifactVersionRefs", orderedRefs.stream()
                        .map(RenderSourceArtifactVersionRef::toJsonValue).toList());
        byte[] digest = sha256(MediaJobRequestFingerprint.canonicalJson(material).getBytes(StandardCharsets.UTF_8));
        return "rs-" + Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(digest, 24));
    }

    private static Map<String, Object> projectRevisionRef(Revision revision) {
        return Map.of("objectType", "media.domain.project-revision", "identity", Map.of(
                "tenantId", revision.tenantId(), "projectId", revision.projectId(), "revisionId", revision.revisionId()));
    }

    private static Map<String, Object> rationalValue(RationalTime time) {
        return Map.of("ticks", Long.toString(time.ticks()),
                "rateNumerator", Long.toString(time.rateNumerator()),
                "rateDenominator", Long.toString(time.rateDenominator()),
                "clock", time.clock().name());
    }

    private static String prefixedDigest(String canonicalJson) {
        return "sha256:" + sha256Hex(canonicalJson.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(sha256(bytes));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static Map<String, Object> immutableMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, freeze(value)));
        return java.util.Collections.unmodifiableMap(copy);
    }

    private static List<Map<String, Object>> immutableMapList(List<Map<String, Object>> source) {
        return source.stream().map(MediaCanonicalRecorderRenderPlanResolver::immutableMap).toList();
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put((String) key, freeze(item)));
            return java.util.Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) return list.stream().map(MediaCanonicalRecorderRenderPlanResolver::freeze).toList();
        return value;
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw failure("INVALID_REQUEST", field + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, nested) -> {
            if (!(key instanceof String string)) throw failure("INVALID_REQUEST", field + " contains an invalid key");
            result.put(string, nested);
        });
        return result;
    }

    private static String text(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) throw failure("INVALID_REQUEST", field + " is required");
        return text;
    }

    private static ResolutionFailure failure(String code, String message) {
        return new ResolutionFailure(code, message);
    }
}
