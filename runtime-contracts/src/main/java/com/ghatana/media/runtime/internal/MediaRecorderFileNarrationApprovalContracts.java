package com.ghatana.media.runtime.internal;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Durable owner-issued FILE narration performance approval records. */
public final class MediaRecorderFileNarrationApprovalContracts {
    private MediaRecorderFileNarrationApprovalContracts() { }

    /** Exact immutable approval scope. The reference is selected by the timeline and is never self-authenticating. */
    public record Approval(
            String tenantId,
            String performanceApprovalRef,
            String workspaceId,
            String projectId,
            String revisionId,
            String timelineVersion,
            String clipId,
            String narrationId,
            String scriptArtifactId,
            String scriptVersionId,
            String scriptSha256,
            String audioArtifactId,
            String audioVersionId,
            String audioSha256,
            String locale,
            String purposeRef,
            String voiceRightsRef,
            String timeMapRef,
            String approvedByPrincipalId,
            Instant approvedAt,
            Instant expiresAt) {
        public Approval {
            tenantId = required(tenantId, "tenantId");
            performanceApprovalRef = opaqueRef(performanceApprovalRef);
            workspaceId = required(workspaceId, "workspaceId");
            projectId = required(projectId, "projectId");
            revisionId = required(revisionId, "revisionId");
            timelineVersion = required(timelineVersion, "timelineVersion");
            clipId = required(clipId, "clipId");
            narrationId = required(narrationId, "narrationId");
            scriptArtifactId = required(scriptArtifactId, "scriptArtifactId");
            scriptVersionId = opaqueRef(scriptVersionId);
            scriptSha256 = digest(scriptSha256, "scriptSha256");
            audioArtifactId = required(audioArtifactId, "audioArtifactId");
            audioVersionId = opaqueRef(audioVersionId);
            audioSha256 = digest(audioSha256, "audioSha256");
            locale = required(locale, "locale");
            purposeRef = opaqueRef(purposeRef);
            voiceRightsRef = opaqueRef(voiceRightsRef);
            timeMapRef = opaqueRef(timeMapRef);
            approvedByPrincipalId = required(approvedByPrincipalId, "approvedByPrincipalId");
            Objects.requireNonNull(approvedAt, "approvedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(approvedAt)) throw new IllegalArgumentException("expiresAt must follow approvedAt");
        }

        public boolean matches(AuthenticatedPrincipal actor, String workspace, String project,
                String revision, String timeline,
                String purpose, Clip clip, MediaArtifact script, MediaArtifact audio, Instant observedAt) {
            if (actor == null || workspace == null || project == null || revision == null || timeline == null || purpose == null
                    || clip == null || script == null || audio == null || observedAt == null
                    || clip.fileNarrationSource() == null) return false;
            var source = clip.fileNarrationSource();
            return tenantId.equals(actor.tenantId())
                    && approvedByPrincipalId.equals(actor.principalId())
                    && workspaceId.equals(workspace) && projectId.equals(project)
                    && revisionId.equals(revision) && timelineVersion.equals(timeline)
                    && clipId.equals(clip.clipId()) && narrationId.equals(source.narrationId())
                    && performanceApprovalRef.equals(source.performanceApprovalRef())
                    && purposeRef.equals(purpose) && purposeRef.equals(source.purposeRef())
                    && voiceRightsRef.equals(source.voiceRightsRef()) && timeMapRef.equals(source.timeMapRef())
                    && source.approvedScript().equals(MediaArtifactVersionReference.from(script))
                    && new MediaArtifactVersionReference(clip.source().artifactId(), clip.source().artifactVersionId())
                            .equals(MediaArtifactVersionReference.from(audio))
                    && source.contentSha256().equals(audio.sha256()) && "audio/wav".equals(audio.contentType())
                    && actor.tenantId().equals(script.tenantId()) && actor.principalId().equals(script.principalId())
                    && actor.tenantId().equals(audio.tenantId()) && actor.principalId().equals(audio.principalId())
                    && locale.equals(source.locale())
                    && scriptArtifactId.equals(script.artifactId()) && scriptVersionId.equals(script.versionId())
                    && scriptSha256.equals(script.sha256()) && audioArtifactId.equals(audio.artifactId())
                    && audioVersionId.equals(audio.versionId()) && audioSha256.equals(audio.sha256())
                    && observedAt.isBefore(expiresAt) && script.expiresAt().isAfter(observedAt)
                    && audio.expiresAt().isAfter(observedAt);
        }
    }

    public record Revocation(String revokedByPrincipalId, Instant revokedAt, String reason) {
        public Revocation {
            revokedByPrincipalId = required(revokedByPrincipalId, "revokedByPrincipalId");
            Objects.requireNonNull(revokedAt, "revokedAt");
            reason = required(reason, "reason", 2000);
        }
    }

    public record Record(Approval approval, Revocation revocation) {
        public Record { Objects.requireNonNull(approval, "approval"); }
        public boolean activeAt(Instant instant) {
            return revocation == null && !instant.isBefore(approval.approvedAt())
                    && instant.isBefore(approval.expiresAt());
        }
    }

    /** Durable append-only owner port. Approval updates are new refs; revocation is a separate immutable event. */
    public interface Store extends AutoCloseable {
        boolean ready();
        void append(Approval approval);
        Optional<Record> find(String tenantId, String performanceApprovalRef);
        Revocation revoke(String tenantId, String performanceApprovalRef, String principalId,
                Instant revokedAt, String reason);
        @Override default void close() { }
    }

    public interface StoreFactory {
        String factoryId();
        Store createDevOnly(Map<String, String> environment);
    }

    private static String required(String value, String field) {
        return required(value, field, 512);
    }

    private static String required(String value, String field, int maxLength) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || !value.equals(value.strip()) || value.length() > maxLength
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be bounded and have no outer whitespace");
        }
        return value;
    }

    private static String digest(String value, String field) {
        String result = required(value, field).toLowerCase(java.util.Locale.ROOT);
        if (!result.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(field + " must be a SHA-256 digest");
        return result;
    }

    private static String opaqueRef(String value) {
        return new com.ghatana.media.runtime.MediaArtifactVersionReference("narration-approval", value).versionId();
    }
}
