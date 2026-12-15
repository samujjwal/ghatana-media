package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectTimelineEngine.RegisteredCreditUse;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptionContracts.CaptionVersionSnapshot;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.internal.MediaCaptureFinalReceiptReader;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Production DEV adapter over capture, credit and optional caption owners.
 * FILE narration fails closed without its current approval/voice-rights read path.
 */
final class MediaRuntimeRecorderSourceOwnerProvider implements MediaDevRecorderSourceOwnerProvider, AutoCloseable {
    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final MediaCaptionRuntime captions;
    private final Supplier<String> rendererVersion;
    private final MediaCaptureFinalReceiptReader captureReader;
    private final MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval fileNarrationApprovalReadback;
    private final MediaRecorderFileNarrationApprovalReader fileNarrationApprovalReader;
    private final AtomicBoolean closed = new AtomicBoolean();

    private static final MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval NO_FILE_NARRATION_APPROVAL =
            (reader, workspaceId, projectId, revisionId, timelineVersion, purposeRef, clip, script, audio, observedAt) -> false;

    MediaRuntimeRecorderSourceOwnerProvider(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
            MediaCaptionRuntime captions, Supplier<String> rendererVersion) {
        this(runtime, projects, captions, rendererVersion, loadCaptureReader(), null,
                loadFileNarrationApprovalReader());
    }

    MediaRuntimeRecorderSourceOwnerProvider(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
            MediaCaptionRuntime captions, Supplier<String> rendererVersion,
            MediaCaptureFinalReceiptReader captureReader) {
        this(runtime, projects, captions, rendererVersion, captureReader, null,
                loadFileNarrationApprovalReader());
    }

    MediaRuntimeRecorderSourceOwnerProvider(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
            MediaCaptionRuntime captions, Supplier<String> rendererVersion,
            MediaCaptureFinalReceiptReader captureReader,
            MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval fileNarrationApprovalReadback) {
        this(runtime, projects, captions, rendererVersion, captureReader, fileNarrationApprovalReadback, null);
    }

    private MediaRuntimeRecorderSourceOwnerProvider(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
            MediaCaptionRuntime captions, Supplier<String> rendererVersion,
            MediaCaptureFinalReceiptReader captureReader,
            MediaRecorderFileNarrationAuthority.CurrentPerformanceApproval fileNarrationApprovalReadback,
            MediaRecorderFileNarrationApprovalReader fileNarrationApprovalReader) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.projects = Objects.requireNonNull(projects, "projects");
        this.captions = captions;
        this.rendererVersion = Objects.requireNonNull(rendererVersion, "rendererVersion");
        this.captureReader = captureReader;
        this.fileNarrationApprovalReader = fileNarrationApprovalReader;
        this.fileNarrationApprovalReadback = fileNarrationApprovalReadback != null
                ? fileNarrationApprovalReadback
                : NO_FILE_NARRATION_APPROVAL;
    }

    @Override
    public boolean ready() {
        return !closed.get() && !runtime.config().productionLike() && runtime.recorderSourcePolicyReady()
                && captureReader != null && captureReader.ready();
    }

    @Override
    public Ports ports() {
        return ports(RightsConsentResolver.unavailable());
    }

    @Override
    public Ports ports(RightsConsentResolver currentRights) {
        if (!ready()) throw new IllegalStateException("recorder source-owner composition is unavailable");
        RightsConsentResolver rights = currentRights == null ? RightsConsentResolver.unavailable() : currentRights;
        FileNarration narration = new FileNarration() {
            @Override public boolean permits(AuthenticatedPrincipal reader, String workspaceId, String projectId,
                    String revisionId, String timelineVersion, String purposeRef, Clip clip, MediaArtifact script,
                    MediaArtifact audio, Instant observedAt) {
                return permitsFileNarration(rights, reader, workspaceId, projectId, revisionId, timelineVersion,
                        purposeRef, clip, script, audio, observedAt);
            }

            @Override public boolean permitsCurrentSourceRights(AuthenticatedPrincipal reader, String workspaceId,
                    String projectId, String revisionId, String timelineVersion, String purposeRef, Clip clip,
                    MediaArtifact script, MediaArtifact audio, Instant observedAt) {
                return permitsFileNarration(rights, reader, workspaceId, projectId, revisionId, timelineVersion,
                        purposeRef, clip, script, audio, observedAt, false);
            }

            @Override public Process startWithPermit(
                    List<MediaRecorderFileNarrationApprovalReader.DispatchBinding> bindings,
                    MediaRecorderFileNarrationApprovalReader.CurrentDispatchCheck currentCheck,
                    MediaRecorderFileNarrationApprovalReader.ProcessStarter starter) throws java.io.IOException {
                if (fileNarrationApprovalReader == null || !fileNarrationApprovalReader.ready() || bindings == null
                        || bindings.isEmpty() || currentCheck == null) {
                    throw new SecurityException("FILE narration dispatch permit is unavailable");
                }
                return fileNarrationApprovalReader.startWithPermit(bindings, currentCheck, starter);
            }
        };
        return new Ports(this::findCaptureReceipt, new Credits(), narration,
                captions == null ? null : this::permitsRegisteredCaption);
    }

    private Optional<CaptureFinalizationReceipt> findCaptureReceipt(CaptureAttemptIdentity attempt, String receiptRef,
            MediaArtifactVersionReference exactArtifact, AuthenticatedPrincipal reader, String purposeRef) {
        if (!ready() || attempt == null || receiptRef == null || exactArtifact == null || reader == null
                || purposeRef == null || !attempt.tenantId().equals(reader.tenantId())) return Optional.empty();
        try {
            return captureReader.findFinalReceipt(attempt, receiptRef, exactArtifact, reader, purposeRef,
                    (currentReader, currentPurpose, receipt) -> currentReader.equals(reader)
                            && currentPurpose.equals(purposeRef)
                            && exactArtifact.equals(receipt.exactArtifactVersionRef())
                            && attempt.equals(receipt.attempt().attemptIdentity())
                            && receiptRef.equals(receipt.receiptRef())
                            && sourceAllowed(reader, exactArtifact, purposeRef))
                    .filter(receipt -> receipt.receiptRef().equals(receiptRef)
                            && receipt.attempt().attemptIdentity().equals(attempt)
                            && receipt.exactArtifactVersionRef().equals(exactArtifact)
                            && receipt.attempt().encodedOutput().contentSha256() != null);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private final class Credits implements RegisteredCredits {
        @Override
        public Optional<MediaRecorderCreditRegistration.Request> registrationRequest(
                AuthenticatedPrincipal reader, Revision revision, TimelineSnapshot timeline, Clip clip) {
            if (!ready() || reader == null || revision == null || timeline == null || clip == null
                    || clip.registeredCreditSource() == null) return Optional.empty();
            try {
                return runtime.findRecorderCreditRegistrationByTimelineSelectors(reader.tenantId(), reader.principalId(),
                        clip.registeredCreditSource(), (request, observedAt) ->
                                creditRequestMatches(reader, revision, timeline, clip, request, observedAt)
                                        && sourceAllowed(reader, new MediaArtifactVersionReference(
                                                clip.source().artifactId(), clip.source().artifactVersionId()),
                                                request.purpose())
                                        && exactFontAvailable(reader, request, observedAt))
                        .filter(receipt -> receipt.request() != null
                                && receipt.artifact().equals(new MediaArtifactVersionReference(
                                        clip.source().artifactId(), clip.source().artifactVersionId()))
                                && receipt.receiptRef().equals(clip.registeredCreditSource().registrationReceiptRef()))
                        .map(MediaRecorderCreditRegistration.Receipt::request);
            } catch (RuntimeException unavailable) {
                return Optional.empty();
            }
        }

        @Override
        public boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader,
                MediaRecorderCreditRegistration.Request request, Instant observedAt) {
            return false;
        }

        @Override
        public boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader,
                MediaRecorderCreditRegistration.Request request, MediaArtifactVersionReference exactOutputArtifact,
                Instant observedAt) {
            return false;
        }

        @Override
        public boolean permits(RegisteredCreditUse use, AuthenticatedPrincipal reader,
                MediaRecorderCreditRegistration.Request request, Clip exactClip,
                MediaArtifactVersionReference exactOutputArtifact, Instant observedAt) {
            return ready() && use == RegisteredCreditUse.RENDER && reader != null && request != null
                    && exactClip != null && exactOutputArtifact != null && observedAt != null
                    && creditRequestCurrent(reader, request, exactClip, exactOutputArtifact, observedAt)
                    && sourceAllowed(reader, exactOutputArtifact, request.purpose())
                    && exactFontAvailable(reader, request, observedAt);
        }
    }

    private boolean creditRequestMatches(AuthenticatedPrincipal reader, Revision revision, TimelineSnapshot timeline,
            Clip clip, MediaRecorderCreditRegistration.Request request, Instant observedAt) {
        if (request == null || observedAt == null || !observedAt.isBefore(request.artifactExpiresAt())
                || !request.tenantId().equals(reader.tenantId()) || !request.principalId().equals(reader.principalId())
                || !revision.tenantId().equals(request.tenantId()) || !revision.projectId().equals(request.projectId())
                || !revision.revisionId().equals(request.revisionId()) || !timeline.timelineId().equals(request.timelineId())
                || !timeline.semanticVersionId().equals(request.timelineVersion())) return false;
        var selectors = clip.registeredCreditSource();
        if (selectors == null || !selectors.authoredRevisionId().equals(request.revisionId())
                || !selectors.registrationRequestId().equals(request.requestId())
                || !selectors.candidateSha256().equals("sha256:" + request.digest())) return false;
        try {
            Project project = projects.project(reader.tenantId(), reader.principalId(), request.projectId());
            return project.tenantId().equals(request.tenantId())
                    && project.ownerPrincipalId().equals(request.principalId())
                    && project.workspaceId().equals(request.workspaceId())
                    && timeline.graph().clips().contains(clip)
                    && MediaCanonicalRecorderRenderPlanResolver.matchesCreditRegistrationInputs(timeline, request);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean creditRequestCurrent(AuthenticatedPrincipal reader, MediaRecorderCreditRegistration.Request request,
            Clip exactClip, MediaArtifactVersionReference exactOutputArtifact, Instant observedAt) {
        if (!reader.tenantId().equals(request.tenantId()) || !reader.principalId().equals(request.principalId())
                || !observedAt.isBefore(request.artifactExpiresAt())) return false;
        try {
            Project project = projects.project(reader.tenantId(), reader.principalId(), request.projectId());
            Revision revision = projects.revision(reader.tenantId(), reader.principalId(), request.projectId(), request.revisionId());
            TimelineSnapshot timeline = revision.timelines().stream()
                    .filter(value -> value.timelineId().equals(request.timelineId())
                            && value.semanticVersionId().equals(request.timelineVersion()))
                    .findFirst().orElse(null);
            if (!project.ownerPrincipalId().equals(reader.principalId())
                    || !project.workspaceId().equals(request.workspaceId())
                    || !revision.tenantId().equals(reader.tenantId()) || timeline == null
                    || !timeline.graph().clips().contains(exactClip)
                    || exactClip.registeredCreditSource() == null
                    || !exactClip.registeredCreditSource().registrationRequestId().equals(request.requestId())
                    || !exactClip.registeredCreditSource().authoredRevisionId().equals(request.revisionId())
                    || !exactClip.registeredCreditSource().candidateSha256().equals("sha256:" + request.digest())
                    || !exactClip.source().artifactId().equals(exactOutputArtifact.artifactId())
                    || !exactClip.source().artifactVersionId().equals(exactOutputArtifact.versionId())
                    || !MediaCanonicalRecorderRenderPlanResolver.matchesCreditRegistrationInputs(timeline, request)) {
                return false;
            }
            MediaArtifact output = runtime.artifact(reader.tenantId(), reader.principalId(), exactOutputArtifact).orElse(null);
            return output != null && "image/png".equals(output.contentType())
                    && output.sizeBytes() == request.byteLength() && output.sha256().equals(request.digest())
                    && request.policyRef() != null && !request.policyRef().isBlank()
                    && request.retentionRef() != null && !request.retentionRef().isBlank();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean exactFontAvailable(AuthenticatedPrincipal reader, MediaRecorderCreditRegistration.Request request,
            Instant observedAt) {
        try {
            MediaArtifact font = runtime.artifact(reader.tenantId(), reader.principalId(), request.font()).orElse(null);
            return font != null && request.font().artifactId().equals(font.artifactId())
                    && request.font().versionId().equals(font.versionId())
                    && font.sha256().equals(request.fontDigest()) && font.expiresAt().isAfter(observedAt)
                    && sourceAllowed(reader, request.font(), request.purpose());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean permitsFileNarration(RightsConsentResolver currentRights, AuthenticatedPrincipal reader,
            String workspaceId, String projectId, String revisionId,
            String timelineVersion, String purposeRef, Clip clip, MediaArtifact script, MediaArtifact audio,
            Instant observedAt) {
        return permitsFileNarration(currentRights, reader, workspaceId, projectId, revisionId, timelineVersion,
                purposeRef, clip, script, audio, observedAt, true);
    }

    private boolean permitsFileNarration(RightsConsentResolver currentRights, AuthenticatedPrincipal reader,
            String workspaceId, String projectId, String revisionId,
            String timelineVersion, String purposeRef, Clip clip, MediaArtifact script, MediaArtifact audio,
            Instant observedAt, boolean requireApprovalReadback) {
        if (!ready() || reader == null || blank(projectId) || blank(revisionId) || blank(timelineVersion)
                || blank(purposeRef) || clip == null || script == null || audio == null || observedAt == null) {
            return false;
        }
        var selection = clip.fileNarrationSource();
        if (selection == null || !purposeRef.equals(selection.purposeRef())
                || blank(selection.performanceApprovalRef()) || blank(selection.voiceRightsRef())) return false;

        try {
            var expectedAudio = new MediaArtifactVersionReference(
                    clip.source().artifactId(), clip.source().artifactVersionId());
            var exactAudio = MediaArtifactVersionReference.from(audio);
            var exactScript = MediaArtifactVersionReference.from(script);
            if (!reader.tenantId().equals(script.tenantId()) || !reader.principalId().equals(script.principalId())
                    || !reader.tenantId().equals(audio.tenantId()) || !reader.principalId().equals(audio.principalId())
                    || !selection.approvedScript().equals(exactScript) || !expectedAudio.equals(exactAudio)
                    || !"audio/wav".equals(audio.contentType())
                    || !selection.contentSha256().equals(audio.sha256())
                    || !script.expiresAt().isAfter(observedAt) || !audio.expiresAt().isAfter(observedAt)) {
                return false;
            }

            // A timeline voice-rights reference is only a selector. Re-resolve the exact current, confirmed
            // consent record and require that this reference is among the records that still admit this audio.
            if (currentRights == null || !currentRights.ready()) return false;
            var voiceRights = currentRights.resolve(new ResolutionRequest(reader.tenantId(), audio.artifactId(),
                    audio.versionId(), audio.sha256(), Scope.VOICE_OR_LIKENESS_USE, purposeRef));
            if (voiceRights == null || !voiceRights.admitted()
                    || !voiceRights.attestationIds().contains(selection.voiceRightsRef())) return false;

            Project project = projects.project(reader.tenantId(), reader.principalId(), projectId);
            Revision revision = projects.revision(reader.tenantId(), reader.principalId(), projectId, revisionId);
            List<TimelineSnapshot> matchingTimelines = revision.timelines().stream()
                    .filter(timeline -> timeline.semanticVersionId().equals(timelineVersion))
                    .toList();
            if (!project.tenantId().equals(reader.tenantId()) || !project.workspaceId().equals(workspaceId)
                    || !project.projectId().equals(projectId)
                    || !project.ownerPrincipalId().equals(reader.principalId())
                    || !revision.tenantId().equals(reader.tenantId())
                    || !revision.projectId().equals(projectId) || !revision.revisionId().equals(revisionId)
                    || matchingTimelines.size() != 1 || !matchingTimelines.getFirst().graph().clips().contains(clip)
                    || !sourceAllowed(reader, exactScript, purposeRef)
                    || !sourceAllowed(reader, exactAudio, purposeRef)) {
                return false;
            }

            if (!requireApprovalReadback) return true;
            // The injected owner readback must confirm the exact current performance/voice-rights tuple.
            if (fileNarrationApprovalReader != null && !fileNarrationApprovalReader.ready()) return false;
            if (fileNarrationApprovalReader != null) {
                return fileNarrationApprovalReader.permits(reader, workspaceId, projectId, revisionId,
                        timelineVersion, purposeRef, clip, script, audio, observedAt);
            }
            return fileNarrationApprovalReadback.permits(reader, workspaceId, projectId, revisionId, timelineVersion,
                    purposeRef, clip, script, audio, observedAt);
        } catch (RuntimeException unavailableOrDenied) {
            return false;
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private boolean permitsRegisteredCaption(AuthenticatedPrincipal reader,
            MediaDevRecorderSourceOwnerProvider.CaptionSourceUse use, MediaArtifact exactCaption) {
        if (!ready() || captions == null || !captions.ready() || reader == null || use == null || exactCaption == null
                || !reader.tenantId().equals(exactCaption.tenantId())
                || !reader.principalId().equals(exactCaption.principalId())) return false;
        try {
            MediaArtifact currentCaption = runtime.artifact(reader.tenantId(), reader.principalId(),
                    MediaArtifactVersionReference.from(exactCaption)).orElse(null);
            if (!sameArtifact(currentCaption, exactCaption)) return false;
            Map<String, Object> lineage = lineage(exactCaption.metadata().get("recorderCaption"));
            String captionVersionId = text(lineage.get("captionVersionId"));
            String captureReceiptRef = text(lineage.get("captureFinalizationReceiptRef"));
            String expectedSourceVersion = text(lineage.get("sourceArtifactVersionRef"));
            if (captionVersionId == null || captureReceiptRef == null || expectedSourceVersion == null) return false;
            CaptionVersionSnapshot caption = captions.version(reader.tenantId(), reader.principalId(), captionVersionId)
                    .orElse(null);
            if (caption == null || caption.purpose().isEmpty() || !caption.purpose().get().equals(use.purposeRef())
                    || !Objects.equals(lineage.get("captionRegistrationReceiptRef"), caption.registrationReceiptId())) {
                return false;
            }
            Revision revision = projects.revision(reader.tenantId(), reader.principalId(), use.projectId(), use.revisionId());
            TimelineSnapshot timeline = revision.timelines().stream()
                    .filter(value -> value.timelineId().equals(use.timelineId())
                            && value.semanticVersionId().equals(use.timelineSemanticVersionId()))
                    .findFirst().orElse(null);
            if (timeline == null || !revision.tenantId().equals(reader.tenantId())
                    || !revision.projectId().equals(use.projectId()) || !captionClipMatches(timeline, use.clipId(), exactCaption)) {
                return false;
            }
            MediaArtifactVersionReference sourceVersion = new MediaArtifactVersionReference(
                    caption.sourceArtifactId(), caption.sourceArtifactVersionId());
            if (!sourceVersion.canonicalRef().equals(expectedSourceVersion)) return false;
            MediaArtifact source = runtime.artifact(reader.tenantId(), reader.principalId(), sourceVersion).orElse(null);
            if (source == null || !sourceAllowed(reader, sourceVersion, use.purposeRef())
                    || !sourceAllowed(reader, MediaArtifactVersionReference.from(exactCaption), use.purposeRef())) return false;
            CaptureFinalizationReceipt capture = findTimelineCapture(reader, timeline, sourceVersion,
                    captureReceiptRef, use.purposeRef()).orElse(null);
            if (capture == null) return false;
            var target = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                    reader.tenantId(), use.projectId(), use.revisionId());
            var candidate = MediaRecorderCaptionSource.prepare(caption, capture, source, target,
                    (preparedCaption, preparedCapture, preparedSource, preparedTarget) ->
                            currentCaptionPreparationBound(reader, use, caption, capture, source, target,
                                    exactCaption, captureReceiptRef, preparedCaption, preparedCapture,
                                    preparedSource, preparedTarget));
            return candidate.matchesRegisteredArtifact(exactCaption, MediaArtifactVersionReference.from(exactCaption));
        } catch (RuntimeException unavailableOrDenied) {
            return false;
        }
    }

    private boolean currentCaptionPreparationBound(AuthenticatedPrincipal reader,
            MediaDevRecorderSourceOwnerProvider.CaptionSourceUse use, CaptionVersionSnapshot expectedCaption,
            CaptureFinalizationReceipt expectedCapture, MediaArtifact expectedSource,
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef expectedTarget, MediaArtifact exactCaption,
            String captureReceiptRef, CaptionVersionSnapshot currentCaption,
            CaptureFinalizationReceipt currentCapture, MediaArtifact currentSource,
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef currentTarget) {
        if (!ready() || captions == null || !captions.ready() || !expectedCaption.equals(currentCaption)
                || !expectedCapture.equals(currentCapture) || !sameArtifact(expectedSource, currentSource)
                || !expectedTarget.equals(currentTarget) || !expectedTarget.tenantId().equals(reader.tenantId())
                || !expectedCaption.purpose().filter(use.purposeRef()::equals).isPresent()
                || !captureReceiptRef.equals(expectedCapture.receiptRef())
                || !new MediaArtifactVersionReference(expectedCaption.sourceArtifactId(),
                        expectedCaption.sourceArtifactVersionId()).equals(expectedCapture.exactArtifactVersionRef())
                || !captions.version(reader.tenantId(), reader.principalId(), expectedCaption.captionVersionId())
                        .filter(expectedCaption::equals).isPresent()
                || !sourceAllowed(reader, expectedCapture.exactArtifactVersionRef(), use.purposeRef())
                || !sourceAllowed(reader, MediaArtifactVersionReference.from(exactCaption), use.purposeRef())) {
            return false;
        }
        return true;
    }

    private Optional<CaptureFinalizationReceipt> findTimelineCapture(AuthenticatedPrincipal reader,
            TimelineSnapshot timeline, MediaArtifactVersionReference exactSource, String receiptRef, String purpose) {
        var trackKinds = timeline.graph().tracks().stream().collect(java.util.stream.Collectors.toMap(
                track -> track.trackId(), track -> track.kind()));
        List<CaptureFinalizationReceipt> matches = new ArrayList<>();
        for (Clip clip : timeline.graph().clips()) {
            var provenance = clip.videoSourceProvenance();
            if (trackKinds.get(clip.trackId()) != TrackKind.VIDEO || provenance == null
                    || provenance.captureAttempt() == null || !receiptRef.equals(provenance.captureFinalizationReceiptRef())
                    || !clip.source().artifactId().equals(exactSource.artifactId())
                    || !clip.source().artifactVersionId().equals(exactSource.versionId())) continue;
            findCaptureReceipt(provenance.captureAttempt(), receiptRef, exactSource, reader, purpose)
                    .ifPresent(matches::add);
        }
        List<CaptureFinalizationReceipt> distinct = matches.stream().distinct().toList();
        return distinct.size() == 1 ? Optional.of(distinct.getFirst()) : Optional.empty();
    }

    private static boolean captionClipMatches(TimelineSnapshot timeline, String clipId, MediaArtifact exactCaption) {
        var trackKinds = timeline.graph().tracks().stream().collect(java.util.stream.Collectors.toMap(
                track -> track.trackId(), track -> track.kind()));
        return timeline.graph().clips().stream().anyMatch(clip -> clip.clipId().equals(clipId)
                && trackKinds.get(clip.trackId()) == TrackKind.CAPTION
                && clip.source().artifactId().equals(exactCaption.artifactId())
                && clip.source().artifactVersionId().equals(exactCaption.versionId()));
    }

    private boolean sourceAllowed(AuthenticatedPrincipal reader, MediaArtifactVersionReference exactVersion,
            String purpose) {
        try {
            return runtime.resolveRecorderSourceRights(reader, exactVersion, purpose, rendererVersion.get()).status()
                    == com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.ALLOWED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean sameArtifact(MediaArtifact current, MediaArtifact expected) {
        return current != null && current.tenantId().equals(expected.tenantId())
                && current.principalId().equals(expected.principalId())
                && current.artifactId().equals(expected.artifactId()) && current.versionId().equals(expected.versionId())
                && current.sha256().equals(expected.sha256()) && current.sizeBytes() == expected.sizeBytes()
                && current.contentType().equals(expected.contentType()) && current.metadata().equals(expected.metadata());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> lineage(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String text(Object value) { return value instanceof String text && !text.isBlank() ? text : null; }

    private static MediaCaptureFinalReceiptReader loadCaptureReader() {
        List<MediaCaptureFinalReceiptReader> readers = new ArrayList<>();
        try {
            for (var candidate : ServiceLoader.load(MediaCaptureFinalReceiptReader.class)) readers.add(candidate);
            if (readers.size() != 1) {
                closeAll(readers);
                return null;
            }
            return readers.getFirst();
        } catch (RuntimeException | ServiceConfigurationError unavailable) {
            closeAll(readers);
            return null;
        }
    }

    private static MediaRecorderFileNarrationApprovalReader loadFileNarrationApprovalReader() {
        List<MediaRecorderFileNarrationApprovalReader> readers = new ArrayList<>();
        try {
            for (var candidate : ServiceLoader.load(MediaRecorderFileNarrationApprovalReader.class)) {
                readers.add(candidate);
                if (readers.size() > 1) break;
            }
            if (readers.size() != 1 || !readers.getFirst().ready()) {
                closeAllNarrationReaders(readers);
                return null;
            }
            return readers.getFirst();
        } catch (RuntimeException | ServiceConfigurationError unavailable) {
            closeAllNarrationReaders(readers);
            return null;
        }
    }

    private static void closeAllNarrationReaders(List<MediaRecorderFileNarrationApprovalReader> readers) {
        for (MediaRecorderFileNarrationApprovalReader reader : readers) {
            try { reader.close(); } catch (RuntimeException ignored) { }
        }
    }

    private static void closeAll(List<MediaCaptureFinalReceiptReader> readers) {
        for (MediaCaptureFinalReceiptReader reader : readers) {
            try { reader.close(); } catch (RuntimeException ignored) { }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (captureReader != null) captureReader.close();
            } finally {
                if (fileNarrationApprovalReader != null) fileNarrationApprovalReader.close();
            }
        }
    }
}
