package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Approval;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Record;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Store;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.StoreFactory;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/** DEV_ONLY writer and current readback composition for explicit FILE narration approvals. */
final class MediaDevFileNarrationApprovalRuntime implements AutoCloseable {
    static final String FACTORY_ID = "postgresql-dev-file-narration";

    static final class RefusedException extends RuntimeException {
        private final String code;
        RefusedException(String code, String message) { super(message); this.code = code; }
        String code() { return code; }
    }

    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final MediaDevRightsRuntime rights;
    private final Store store;
    private final Clock clock;
    private final String rendererProviderVersion;
    private final AtomicBoolean closed = new AtomicBoolean();

    MediaDevFileNarrationApprovalRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
            MediaDevRightsRuntime rights, Store store, Clock clock, String rendererProviderVersion) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.projects = Objects.requireNonNull(projects, "projects");
        this.rights = Objects.requireNonNull(rights, "rights");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.rendererProviderVersion = Objects.requireNonNull(rendererProviderVersion, "rendererProviderVersion");
    }

    static MediaDevFileNarrationApprovalRuntime compose(Map<String, String> environment, MediaRuntime runtime,
            MediaDevProjectTimelineRuntime projects, MediaDevRightsRuntime rights,
            MediaDevCompositeRenderRuntime composite) {
        if (projects == null || rights == null || composite == null || runtime.config().productionLike()
                || !runtime.recorderSourcePolicyReady()) return null;
        var factories = ServiceLoader.load(StoreFactory.class).stream().map(ServiceLoader.Provider::get)
                .filter(factory -> FACTORY_ID.equals(factory.factoryId())).toList();
        if (factories.size() != 1) return null;
        Store store = factories.getFirst().createDevOnly(Map.copyOf(environment));
        if (store == null || !store.ready()) {
            if (store != null) store.close();
            return null;
        }
        return new MediaDevFileNarrationApprovalRuntime(runtime, projects, rights, store, rights.clock(),
                composite.rendererProviderVersion());
    }

    boolean ready() {
        return !closed.get() && !runtime.config().productionLike() && store.ready()
                && rights.resolver().ready() && runtime.recorderSourcePolicyReady();
    }

    Record approve(AuthenticatedPrincipal actor, String projectId, String revisionId, String timelineVersion,
            String clipId, Instant expiresAt) {
        ensureReady();
        Objects.requireNonNull(actor, "actor");
        Instant now = clock.instant();
        if (expiresAt == null || !expiresAt.isAfter(now)) throw refused("INVALID_EXPIRY", "expiresAt must be in the future");

        var project = projects.project(actor.tenantId(), actor.principalId(), projectId);
        if (!project.tenantId().equals(actor.tenantId()) || !project.projectId().equals(projectId)
                || !project.ownerPrincipalId().equals(actor.principalId())) {
            throw refused("PROJECT_OWNER_REQUIRED", "only the authenticated project owner can issue this approval");
        }
        Revision revision = projects.revision(actor.tenantId(), actor.principalId(), projectId, revisionId);
        if (!revision.tenantId().equals(actor.tenantId()) || !revision.projectId().equals(projectId)
                || !revision.revisionId().equals(revisionId)) {
            throw refused("REVISION_NOT_FOUND", "the exact project revision is unavailable");
        }
        List<TimelineSnapshot> timelines = revision.timelines().stream()
                .filter(value -> value.semanticVersionId().equals(timelineVersion)).toList();
        if (timelines.size() != 1) throw refused("TIMELINE_NOT_CURRENT", "the exact timeline version is unavailable");
        List<Clip> clips = timelines.getFirst().graph().clips().stream()
                .filter(value -> value.clipId().equals(clipId)).toList();
        if (clips.size() != 1 || clips.getFirst().fileNarrationSource() == null) {
            throw refused("FILE_NARRATION_NOT_FOUND", "the exact FILE narration clip is unavailable");
        }
        Clip clip = clips.getFirst();
        var selection = clip.fileNarrationSource();
        MediaArtifact script = exactArtifact(actor, selection.approvedScript());
        MediaArtifact audio = exactArtifact(actor, new MediaArtifactVersionReference(
                clip.source().artifactId(), clip.source().artifactVersionId()));
        if (!"audio/wav".equals(audio.contentType()) || !selection.contentSha256().equals(audio.sha256())
                || !script.expiresAt().isAfter(now) || !audio.expiresAt().isAfter(now)) {
            throw refused("SOURCE_VERSION_STALE", "the exact approved script or audio version is stale");
        }
        Instant scriptRightsExpiry = requireCurrentSourceRights(actor, script, selection.purposeRef());
        Instant audioRightsExpiry = requireCurrentSourceRights(actor, audio, selection.purposeRef());

        var voiceRecord = rights.find(actor.tenantId(), actor.principalId(), selection.voiceRightsRef())
                .orElseThrow(() -> refused("VOICE_RIGHTS_NOT_FOUND", "the selected voice-rights record is unavailable"));
        var attestation = voiceRecord.attestation();
        Scope narrationScope = MediaRecorderStockNarration.rightsScope(audio, selection.purposeRef());
        boolean stockLicense = narrationScope == Scope.PROCESSING;
        if (narrationScope == null || (stockLicense
                ? !MediaRecorderStockNarration.verified(voiceRecord, actor, audio, selection.purposeRef(), now)
                : !attestation.artifactId().equals(audio.artifactId())
                || !attestation.artifactVersion().equals(audio.versionId())
                || !attestation.contentSha256().equals(audio.sha256())
                || !attestation.attestingPrincipalId().equals(actor.principalId())
                || attestation.statementKind() != StatementKind.IDENTIFIABLE_PERSON_CONSENT
                || !voiceRecord.admits(Scope.VOICE_OR_LIKENESS_USE, now))) {
            throw refused("VOICE_RIGHTS_NOT_CURRENT", "the selected exact audio version lacks current narration rights");
        }
        var resolution = rights.resolver().resolve(new ResolutionRequest(actor.tenantId(), audio.artifactId(),
                audio.versionId(), audio.sha256(), narrationScope, selection.purposeRef()));
        if (resolution == null || !resolution.admitted()
                || !resolution.attestationIds().contains(selection.voiceRightsRef())) {
            throw refused("VOICE_RIGHTS_NOT_CURRENT", "the selected voice-rights record no longer admits this use");
        }
        if (attestation.expiresAt() != null && expiresAt.isAfter(attestation.expiresAt())) {
            throw refused("EXPIRY_EXCEEDS_RIGHTS", "approval expiry exceeds the current voice-rights record");
        }
        if (expiresAt.isAfter(script.expiresAt()) || expiresAt.isAfter(audio.expiresAt())
                || expiresAt.isAfter(scriptRightsExpiry) || expiresAt.isAfter(audioRightsExpiry)) {
            throw refused("EXPIRY_EXCEEDS_SOURCE", "approval expiry exceeds an exact source version");
        }

        Approval approval = new Approval(actor.tenantId(), selection.performanceApprovalRef(), project.workspaceId(),
                projectId, revisionId,
                timelineVersion, clip.clipId(), selection.narrationId(), script.artifactId(), script.versionId(),
                script.sha256(), audio.artifactId(), audio.versionId(), audio.sha256(), selection.locale(),
                selection.purposeRef(), selection.voiceRightsRef(), selection.timeMapRef(), actor.principalId(), now,
                expiresAt);
        store.append(approval);
        Record recorded = find(actor, approval.performanceApprovalRef());
        if (!recorded.approval().matches(actor, project.workspaceId(), projectId, revisionId, timelineVersion,
                selection.purposeRef(), clip, script, audio, clock.instant())) {
            throw new IllegalStateException("FILE narration approval append returned a different performance");
        }
        return recorded;
    }

    Record find(AuthenticatedPrincipal actor, String performanceApprovalRef) {
        ensureReady();
        Record record = store.find(actor.tenantId(), performanceApprovalRef)
                .orElseThrow(() -> refused("APPROVAL_NOT_FOUND", "FILE narration approval was not found"));
        if (!record.approval().tenantId().equals(actor.tenantId())
                || !record.approval().performanceApprovalRef().equals(performanceApprovalRef)
                || !record.approval().approvedByPrincipalId().equals(actor.principalId())) {
            throw refused("APPROVAL_NOT_FOUND", "FILE narration approval was not found");
        }
        return record;
    }

    boolean currentlyAdmitted(AuthenticatedPrincipal actor, Record record) {
        if (actor == null || record == null || !record.activeAt(clock.instant())) return false;
        try {
            Approval approval = record.approval();
            var project = projects.project(actor.tenantId(), actor.principalId(), approval.projectId());
            if (!project.tenantId().equals(actor.tenantId()) || !project.projectId().equals(approval.projectId())
                    || !project.ownerPrincipalId().equals(actor.principalId())) return false;
            Revision revision = projects.revision(actor.tenantId(), actor.principalId(), approval.projectId(),
                    approval.revisionId());
            if (!revision.tenantId().equals(actor.tenantId()) || !revision.projectId().equals(approval.projectId())
                    || !revision.revisionId().equals(approval.revisionId())) return false;
            List<TimelineSnapshot> timelines = revision.timelines().stream()
                    .filter(value -> value.semanticVersionId().equals(approval.timelineVersion())).toList();
            if (timelines.size() != 1) return false;
            List<Clip> clips = timelines.getFirst().graph().clips().stream()
                    .filter(value -> value.clipId().equals(approval.clipId())).toList();
            if (clips.size() != 1 || clips.getFirst().fileNarrationSource() == null) return false;
            Clip clip = clips.getFirst();
            MediaArtifact script = exactArtifact(actor, new MediaArtifactVersionReference(
                    approval.scriptArtifactId(), approval.scriptVersionId()));
            MediaArtifact audio = exactArtifact(actor, new MediaArtifactVersionReference(
                    approval.audioArtifactId(), approval.audioVersionId()));
            if (!approval.matches(actor, project.workspaceId(), approval.projectId(), approval.revisionId(),
                    approval.timelineVersion(),
                    approval.purposeRef(), clip, script, audio, clock.instant())) return false;
            Instant scriptExpiry = requireCurrentSourceRights(actor, script, approval.purposeRef());
            Instant audioExpiry = requireCurrentSourceRights(actor, audio, approval.purposeRef());
            Scope narrationScope = MediaRecorderStockNarration.rightsScope(audio, approval.purposeRef());
            if (narrationScope == null) return false;
            if (narrationScope == Scope.PROCESSING && !rights.find(actor.tenantId(), actor.principalId(),
                    approval.voiceRightsRef()).filter(license -> MediaRecorderStockNarration.verified(
                            license, actor, audio, approval.purposeRef(), clock.instant())).isPresent()) return false;
            var consent = rights.resolver().resolve(new ResolutionRequest(actor.tenantId(), audio.artifactId(),
                    audio.versionId(), audio.sha256(), narrationScope, approval.purposeRef()));
            if (consent == null || !consent.admitted() || !consent.attestationIds().contains(approval.voiceRightsRef())) {
                return false;
            }
            // A revoke can race the project, source and consent lookups. Never advertise a stale snapshot as current.
            Record latest = find(actor, approval.performanceApprovalRef());
            Instant observed = clock.instant();
            return record.equals(latest) && latest.activeAt(observed)
                    && scriptExpiry.isAfter(observed) && audioExpiry.isAfter(observed)
                    && script.expiresAt().isAfter(observed) && audio.expiresAt().isAfter(observed);
        } catch (RuntimeException staleOrUnavailable) {
            return false;
        }
    }

    Record revoke(AuthenticatedPrincipal actor, String performanceApprovalRef, String reason) {
        ensureReady();
        Record current = find(actor, performanceApprovalRef);
        if (current.revocation() != null) {
            throw refused("APPROVAL_ALREADY_REVOKED", "FILE narration approval is already revoked");
        }
        store.revoke(actor.tenantId(), performanceApprovalRef, actor.principalId(), clock.instant(), reason);
        Record recorded = find(actor, performanceApprovalRef);
        if (!recorded.approval().equals(current.approval()) || recorded.revocation() == null
                || !actor.principalId().equals(recorded.revocation().revokedByPrincipalId())
                || !reason.equals(recorded.revocation().reason())) {
            throw new IllegalStateException("FILE narration revocation could not be confirmed");
        }
        return recorded;
    }

    private MediaArtifact exactArtifact(AuthenticatedPrincipal actor, MediaArtifactVersionReference reference) {
        return runtime.artifact(actor.tenantId(), actor.principalId(), reference)
                .filter(value -> value.tenantId().equals(actor.tenantId()) && value.principalId().equals(actor.principalId())
                        && value.artifactId().equals(reference.artifactId())
                        && value.versionId().equals(reference.versionId()))
                .orElseThrow(() -> refused("SOURCE_VERSION_NOT_FOUND", "the exact source version is unavailable"));
    }

    private Instant requireCurrentSourceRights(AuthenticatedPrincipal actor, MediaArtifact artifact, String purpose) {
        var decision = runtime.resolveRecorderSourceRights(actor, MediaArtifactVersionReference.from(artifact),
                purpose, rendererProviderVersion);
        if (decision == null || decision.status() != Status.ALLOWED) {
            throw refused("SOURCE_RIGHTS_NOT_CURRENT", "current source rights do not admit this FILE narration use");
        }
        if (decision.evidence() == null || !decision.evidence().expiresAt().isAfter(clock.instant())) {
            throw refused("SOURCE_RIGHTS_NOT_CURRENT", "current source-rights evidence is unavailable or expired");
        }
        return decision.evidence().expiresAt();
    }

    private void ensureReady() {
        if (!ready()) throw refused("APPROVAL_AUTHORITY_UNAVAILABLE", "FILE narration approval authority is unavailable");
    }

    private static RefusedException refused(String code, String message) { return new RefusedException(code, message); }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) store.close();
    }
}
