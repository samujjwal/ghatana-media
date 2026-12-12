package com.ghatana.media.production.timeline;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.requiredOpaqueVersionId;

/**
 * Exact, metadata-only read contract for the SceneGraph versions attached to one saved storyboard plan.
 * This resolver has no write, content-byte, source-rights, review-approval, or render authority.
 */
public final class StoryboardSceneGraphResolver {
    public static final String OPERATION_REF = "media.operation-slice.inspect-storyboard-scene-graphs";
    private static final String OPAQUE_ID = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}";
    private static final String SEMANTIC_VERSION = "[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}";

    private StoryboardSceneGraphResolver() { }

    /** Local owner-scoped read port implemented by the DEV_ONLY project-timeline store. */
    public interface Authority {
        Result resolve(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor, Request request);
    }

    /** Read-only candidate check used before the first immutable ScenePlan append. */
    public interface CandidateAuthority {
        CandidateResult resolveCandidate(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                CandidateRequest request);
    }

    /** Exact ordered graph versions against one immutable ProjectRevision, before a ScenePlan exists. */
    public record CandidateRequest(String projectId, String projectRevisionId, List<SceneGraphSelector> sceneRefs) {
        public CandidateRequest {
            projectId = opaqueId(projectId, "projectId");
            projectRevisionId = opaqueId(projectRevisionId, "projectRevisionId");
            sceneRefs = List.copyOf(Objects.requireNonNull(sceneRefs, "sceneRefs"));
            if (sceneRefs.isEmpty() || sceneRefs.size() > StoryboardPlanner.MAX_SCENES) {
                throw new IllegalArgumentException("sceneRefs must contain 1-256 exact versions");
            }
            for (SceneGraphSelector ref : sceneRefs) {
                Objects.requireNonNull(ref, "sceneRef");
                if (!projectId.equals(ref.projectId())) {
                    throw new IllegalArgumentException("every sceneRef must match the candidate projectId");
                }
            }
            if (sceneRefs.stream().distinct().count() != sceneRefs.size()) {
                throw new IllegalArgumentException("sceneRefs must be unique");
            }
        }
    }

    public record CandidateResult(Resolution resolution, Instant observedAt,
                                  ProjectRevisionRef projectRevisionRef,
                                  List<SceneGraphSnapshot> sceneGraphs) {
        public CandidateResult {
            Objects.requireNonNull(resolution, "resolution");
            Objects.requireNonNull(observedAt, "observedAt");
            sceneGraphs = List.copyOf(Objects.requireNonNull(sceneGraphs, "sceneGraphs"));
            if (resolution == Resolution.RESOLVED_EXACT) {
                Objects.requireNonNull(projectRevisionRef, "projectRevisionRef");
                if (sceneGraphs.isEmpty()) throw new IllegalArgumentException("resolved candidate requires all exact graphs");
            } else if (!sceneGraphs.isEmpty()) {
                throw new IllegalArgumentException("negative candidate result must not contain partial graphs");
            }
        }
    }

    public static CandidateResult candidate(Instant observedAt, ProjectRevisionRef projectRevisionRef,
                                            List<SceneGraphSnapshot> sceneGraphs) {
        return new CandidateResult(Resolution.RESOLVED_EXACT, observedAt, projectRevisionRef, sceneGraphs);
    }

    public static CandidateResult negativeCandidate(Resolution resolution, Instant observedAt) {
        if (resolution == Resolution.RESOLVED_EXACT) {
            throw new IllegalArgumentException("RESOLVED_EXACT requires candidate metadata");
        }
        return new CandidateResult(resolution, observedAt, null, List.of());
    }

    /** Request selectors omit tenantId; the implementation must add it from the verified host Actor. */
    public record Request(String projectId, ScenePlanSelector scenePlanRef,
                          ProjectRevisionSelector projectRevisionRef, TimelineSelector timelineRef,
                          List<SceneGraphSelector> sceneRefs) {
        public Request {
            projectId = opaqueId(projectId, "projectId");
            Objects.requireNonNull(scenePlanRef, "scenePlanRef");
            Objects.requireNonNull(projectRevisionRef, "projectRevisionRef");
            Objects.requireNonNull(timelineRef, "timelineRef");
            if (!projectId.equals(scenePlanRef.projectId())
                    || !projectId.equals(projectRevisionRef.projectId())
                    || !projectId.equals(timelineRef.projectId())) {
                throw new IllegalArgumentException("all request references must match the path projectId");
            }
            sceneRefs = List.copyOf(Objects.requireNonNull(sceneRefs, "sceneRefs"));
            if (sceneRefs.isEmpty() || sceneRefs.size() > StoryboardPlanner.MAX_SCENES) {
                throw new IllegalArgumentException("sceneRefs must contain 1-256 exact versions");
            }
            for (SceneGraphSelector ref : sceneRefs) {
                Objects.requireNonNull(ref, "sceneRef");
                if (!projectId.equals(ref.projectId())) {
                    throw new IllegalArgumentException("every sceneRef must match the path projectId");
                }
            }
            if (sceneRefs.stream().distinct().count() != sceneRefs.size()) {
                throw new IllegalArgumentException("sceneRefs must be unique");
            }
        }
    }

    public record ScenePlanSelector(String projectId, String scenePlanId, String semanticVersion) {
        public ScenePlanSelector {
            projectId = opaqueId(projectId, "scenePlanRef.projectId");
            scenePlanId = opaqueId(scenePlanId, "scenePlanRef.scenePlanId");
            semanticVersion = validateSemanticVersion(semanticVersion, "scenePlanRef.semanticVersion");
        }
    }

    public record ProjectRevisionSelector(String projectId, String revisionId) {
        public ProjectRevisionSelector {
            projectId = opaqueId(projectId, "projectRevisionRef.projectId");
            revisionId = opaqueId(revisionId, "projectRevisionRef.revisionId");
        }
    }

    public record TimelineSelector(String projectId, String timelineId, String semanticVersionId) {
        public TimelineSelector {
            projectId = opaqueId(projectId, "timelineRef.projectId");
            timelineId = opaqueId(timelineId, "timelineRef.timelineId");
            semanticVersionId = validateSemanticVersion(semanticVersionId, "timelineRef.semanticVersionId");
        }
    }

    /** Array position is the plan-scene mapping; no time sorting or implicit identity matching is defined. */
    public record SceneGraphSelector(String projectId, String sceneGraphId, String semanticVersion) {
        public SceneGraphSelector {
            projectId = opaqueId(projectId, "sceneRef.projectId");
            sceneGraphId = opaqueId(sceneGraphId, "sceneRef.sceneGraphId");
            semanticVersion = sceneGraphVersion(semanticVersion, "sceneRef.semanticVersion");
        }
    }

    public record ScenePlanRef(String tenantId, String projectId, String scenePlanId, String semanticVersion) {
        public ScenePlanRef {
            tenantId = opaqueId(tenantId, "scenePlanRef.tenantId");
            projectId = opaqueId(projectId, "scenePlanRef.projectId");
            scenePlanId = opaqueId(scenePlanId, "scenePlanRef.scenePlanId");
            semanticVersion = validateSemanticVersion(semanticVersion, "scenePlanRef.semanticVersion");
        }
    }

    public record ProjectRevisionRef(String tenantId, String projectId, String revisionId) {
        public ProjectRevisionRef {
            tenantId = opaqueId(tenantId, "projectRevisionRef.tenantId");
            projectId = opaqueId(projectId, "projectRevisionRef.projectId");
            revisionId = opaqueId(revisionId, "projectRevisionRef.revisionId");
        }
    }

    public record TimelineRef(String tenantId, String projectId, String timelineId, String semanticVersionId) {
        public TimelineRef {
            tenantId = opaqueId(tenantId, "timelineRef.tenantId");
            projectId = opaqueId(projectId, "timelineRef.projectId");
            timelineId = opaqueId(timelineId, "timelineRef.timelineId");
            semanticVersionId = validateSemanticVersion(semanticVersionId, "timelineRef.semanticVersionId");
        }
    }

    public record SceneGraphRef(String tenantId, String projectId, String sceneGraphId, String semanticVersion) {
        public SceneGraphRef {
            tenantId = opaqueId(tenantId, "sceneGraphRef.tenantId");
            projectId = opaqueId(projectId, "sceneGraphRef.projectId");
            sceneGraphId = opaqueId(sceneGraphId, "sceneGraphRef.sceneGraphId");
            semanticVersion = sceneGraphVersion(semanticVersion, "sceneGraphRef.semanticVersion");
        }
    }

    public record MediaAssetRef(String tenantId, String projectId, String assetId) {
        public MediaAssetRef {
            tenantId = opaqueId(tenantId, "mediaAssetRef.tenantId");
            projectId = opaqueId(projectId, "mediaAssetRef.projectId");
            assetId = opaqueId(assetId, "mediaAssetRef.assetId");
        }
    }

    public record ArtifactVersionRef(String tenantId, String artifactId, String versionId) {
        public ArtifactVersionRef {
            tenantId = opaqueId(tenantId, "artifactVersionRef.tenantId");
            artifactId = opaqueId(artifactId, "artifactVersionRef.artifactId");
            versionId = artifactVersionId(versionId);
        }
    }

    public record AssetVersionRef(MediaAssetRef mediaAssetRef, ArtifactVersionRef artifactVersionRef) {
        public AssetVersionRef {
            Objects.requireNonNull(mediaAssetRef, "mediaAssetRef");
            Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            if (!mediaAssetRef.tenantId().equals(artifactVersionRef.tenantId())) {
                throw new IllegalArgumentException("asset and artifact version must share a tenant");
            }
        }
    }

    public record SceneGraphSnapshot(SceneGraphRef sceneGraphRef, String contentDigest,
                                     List<AssetVersionRef> assetVersionRefs) {
        public SceneGraphSnapshot {
            Objects.requireNonNull(sceneGraphRef, "sceneGraphRef");
            if (contentDigest == null || !contentDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("contentDigest must be an exact sha256 integrity value");
            }
            assetVersionRefs = List.copyOf(Objects.requireNonNull(assetVersionRefs, "assetVersionRefs"));
            if (assetVersionRefs.stream().distinct().count() != assetVersionRefs.size()) {
                throw new IllegalArgumentException("assetVersionRefs must be unique");
            }
        }
    }

    public enum Resolution { RESOLVED_EXACT, NOT_FOUND_IN_CALLER_SCOPE, STALE, UNKNOWN }
    public enum EvidenceDisposition { UNKNOWN }
    public enum RenderAdmission { NOT_ADMITTED }

    public record Result(Resolution resolution, Instant observedAt,
                         ScenePlanRef scenePlanRef, ProjectRevisionRef projectRevisionRef,
                         TimelineRef timelineRef, List<SceneGraphSnapshot> sceneGraphs,
                         EvidenceDisposition sourceRightsDisposition,
                         EvidenceDisposition reviewDisposition,
                         boolean contentBytesReturned, RenderAdmission renderAdmission) {
        public Result {
            Objects.requireNonNull(resolution, "resolution");
            Objects.requireNonNull(observedAt, "observedAt");
            sceneGraphs = List.copyOf(Objects.requireNonNull(sceneGraphs, "sceneGraphs"));
            Objects.requireNonNull(sourceRightsDisposition, "sourceRightsDisposition");
            Objects.requireNonNull(reviewDisposition, "reviewDisposition");
            Objects.requireNonNull(renderAdmission, "renderAdmission");
            if (sourceRightsDisposition != EvidenceDisposition.UNKNOWN
                    || reviewDisposition != EvidenceDisposition.UNKNOWN || contentBytesReturned
                    || renderAdmission != RenderAdmission.NOT_ADMITTED) {
                throw new IllegalArgumentException("resolver cannot assert rights, review, content bytes, or render admission");
            }
            if (resolution == Resolution.RESOLVED_EXACT) {
                Objects.requireNonNull(scenePlanRef, "scenePlanRef");
                Objects.requireNonNull(projectRevisionRef, "projectRevisionRef");
                Objects.requireNonNull(timelineRef, "timelineRef");
                if (sceneGraphs.isEmpty()) throw new IllegalArgumentException("resolved result requires exact scene graphs");
            } else if (scenePlanRef != null || projectRevisionRef != null || timelineRef != null || !sceneGraphs.isEmpty()) {
                throw new IllegalArgumentException("negative resolution cannot return partial graph or snapshot data");
            }
        }
    }

    public static Result negative(Resolution resolution, Instant observedAt) {
        if (resolution == Resolution.RESOLVED_EXACT) {
            throw new IllegalArgumentException("negative result requires a negative resolution");
        }
        return new Result(resolution, observedAt, null, null, null, List.of(),
                EvidenceDisposition.UNKNOWN, EvidenceDisposition.UNKNOWN, false, RenderAdmission.NOT_ADMITTED);
    }

    public static Result resolved(Instant observedAt, ScenePlanRef scenePlanRef,
            ProjectRevisionRef projectRevisionRef, TimelineRef timelineRef, List<SceneGraphSnapshot> sceneGraphs) {
        return new Result(Resolution.RESOLVED_EXACT, observedAt, scenePlanRef, projectRevisionRef,
                timelineRef, sceneGraphs, EvidenceDisposition.UNKNOWN, EvidenceDisposition.UNKNOWN,
                false, RenderAdmission.NOT_ADMITTED);
    }

    private static String opaqueId(String value, String field) {
        if (value == null || !value.matches(OPAQUE_ID)) throw new IllegalArgumentException(field + " is invalid");
        return value;
    }

    private static String validateSemanticVersion(String value, String field) {
        if (value == null || !value.matches(SEMANTIC_VERSION)) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return value;
    }

    private static String artifactVersionId(String value) {
        String versionId = requiredOpaqueVersionId(value, "artifactVersionRef.versionId");
        rejectContentDigest(versionId, "artifactVersionRef.versionId");
        return versionId;
    }

    private static String sceneGraphVersion(String value, String field) {
        String version = validateSemanticVersion(value, field);
        rejectContentDigest(version, field);
        return version;
    }

    private static void rejectContentDigest(String value, String field) {
        if (value.matches("(?i)sha256:[a-f0-9]{64}")) {
            throw new IllegalArgumentException(field + " must not be a content digest");
        }
    }
}
