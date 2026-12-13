package com.ghatana.media.runtime;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Typed identities and immutable values for a revisioned Media project timeline set. */
public final class MediaProjectTimelineContracts {
    private MediaProjectTimelineContracts() { }

    public enum Clock { SOURCE_PRESENTATION, STORY }
    public enum TrackKind { VIDEO, AUDIO, CAPTION, OVERLAY }
    public enum TrackSemanticRole { CREDIT }
    public enum SourceEligibility { ELIGIBLE, REVOKED, UNKNOWN }

    /** Exact non-negative time point. Rates are ticks per second and are normalized. */
    public record RationalTime(long ticks, long rateNumerator, long rateDenominator, Clock clock)
            implements Comparable<RationalTime> {
        public RationalTime {
            if (ticks < 0 || rateNumerator < 1 || rateDenominator < 1) {
                throw new IllegalArgumentException("time and rate must be non-negative and positive respectively");
            }
            Objects.requireNonNull(clock, "clock");
            long gcd = gcd(rateNumerator, rateDenominator);
            rateNumerator /= gcd;
            rateDenominator /= gcd;
        }

        @Override
        public int compareTo(RationalTime other) {
            Objects.requireNonNull(other, "other");
            if (clock != other.clock) throw new IllegalArgumentException("cannot compare different timeline clocks");
            BigInteger left = BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(rateDenominator))
                    .multiply(BigInteger.valueOf(other.rateNumerator));
            BigInteger right = BigInteger.valueOf(other.ticks).multiply(BigInteger.valueOf(other.rateDenominator))
                    .multiply(BigInteger.valueOf(rateNumerator));
            return left.compareTo(right);
        }

        /** Rational-time equality is based on the exact instant, not its chosen tick rate. */
        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof RationalTime time) || clock != time.clock) return false;
            return exactSeconds().equals(time.exactSeconds());
        }

        @Override
        public int hashCode() {
            return Objects.hash(clock, exactSeconds());
        }

        private ExactFraction exactSeconds() {
            BigInteger numerator = BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(rateDenominator));
            BigInteger denominator = BigInteger.valueOf(rateNumerator);
            BigInteger gcd = numerator.gcd(denominator);
            return new ExactFraction(numerator.divide(gcd), denominator.divide(gcd));
        }

        private record ExactFraction(BigInteger numerator, BigInteger denominator) { }

        /** Adds exact elapsed time in the same clock domain; unrepresentable results fail instead of rounding. */
        public RationalTime plus(RationalTime duration) {
            Objects.requireNonNull(duration, "duration");
            if (clock != duration.clock) throw new IllegalArgumentException("cannot add different timeline clocks");
            if (rateNumerator == duration.rateNumerator && rateDenominator == duration.rateDenominator) {
                return new RationalTime(Math.addExact(ticks, duration.ticks), rateNumerator, rateDenominator, clock);
            }
            BigInteger left = BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(rateDenominator))
                    .multiply(BigInteger.valueOf(duration.rateNumerator));
            BigInteger right = BigInteger.valueOf(duration.ticks).multiply(BigInteger.valueOf(duration.rateDenominator))
                    .multiply(BigInteger.valueOf(rateNumerator));
            BigInteger numerator = left.add(right);
            BigInteger denominator = BigInteger.valueOf(rateNumerator).multiply(BigInteger.valueOf(duration.rateNumerator));
            BigInteger gcd = numerator.gcd(denominator);
            return new RationalTime(numerator.divide(gcd).longValueExact(), denominator.divide(gcd).longValueExact(),
                    1, clock);
        }

        private static long gcd(long left, long right) {
            while (right != 0) {
                long remainder = left % right;
                left = right;
                right = remainder;
            }
            return left;
        }
    }

    /** An exact immutable artifact version; a digest is never used as version identity. */
    public record SourceVersion(String artifactId, String artifactVersionId) {
        public SourceVersion {
            artifactId = requiredOpaqueId(artifactId, "artifactId");
            artifactVersionId = requiredOpaqueVersionId(artifactVersionId, "artifactVersionId");
        }
    }

    public record Scene(String sceneId, int order) {
        public Scene {
            sceneId = requiredOpaqueId(sceneId, "sceneId");
            if (order < 0) throw new IllegalArgumentException("scene order must be non-negative");
        }
    }

    public record Track(String trackId, String sceneId, TrackKind kind, int order, TrackSemanticRole semanticRole) {
        public Track(String trackId, String sceneId, TrackKind kind, int order) {
            this(trackId, sceneId, kind, order, null);
        }

        public Track {
            trackId = requiredOpaqueId(trackId, "trackId");
            sceneId = requiredOpaqueId(sceneId, "sceneId");
            Objects.requireNonNull(kind, "kind");
            if (order < 0) throw new IllegalArgumentException("track order must be non-negative");
            if (semanticRole != null && kind != TrackKind.OVERLAY) {
                throw new IllegalArgumentException("track semanticRole is supported only on OVERLAY tracks");
            }
        }
    }

    public enum VideoProvenanceClass { RECORDER_CAPTURE, OTHER_REGISTERED_VIDEO }

    /** Trusted project-owner values. The containing clip binds the exact artifact version and occurrence. */
    public record VideoSourceProvenance(
            VideoProvenanceClass provenanceClass,
            MediaCaptureSourceContracts.CaptureAttemptIdentity captureAttempt,
            String captureFinalizationReceiptRef) {
        public VideoSourceProvenance {
            Objects.requireNonNull(provenanceClass, "provenanceClass");
            if (provenanceClass == VideoProvenanceClass.RECORDER_CAPTURE) {
                Objects.requireNonNull(captureAttempt, "captureAttempt");
                captureFinalizationReceiptRef = requiredOpaqueId(captureFinalizationReceiptRef, "captureFinalizationReceiptRef");
            } else if (captureAttempt != null || captureFinalizationReceiptRef != null) {
                throw new IllegalArgumentException("other registered VIDEO cannot contain capture receipt selectors");
            }
        }
    }

    /** Selectors only. The trusted artifact and rights owner must validate the exact registration join. */
    public record RegisteredCreditSource(String authoredRevisionId, String candidateSha256,
                                         String registrationRequestId, String registrationReceiptRef) {
        public RegisteredCreditSource {
            authoredRevisionId = requiredOpaqueId(authoredRevisionId, "authoredRevisionId");
            if (candidateSha256 == null || !candidateSha256.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("credit candidate SHA-256 is required");
            }
            registrationRequestId = requireRequestId(registrationRequestId);
            registrationReceiptRef = requiredOpaqueVersionId(registrationReceiptRef, "registrationReceiptRef");
        }
    }

    /** FILE narration selectors recorded in the owner's immutable timeline. They do not grant performance use. */
    public record FileNarrationSource(String narrationId, MediaArtifactVersionReference approvedScript,
                                      String locale, String purposeRef, String contentSha256,
                                      String performanceApprovalRef, String voiceRightsRef, String timeMapRef) {
        public FileNarrationSource {
            requiredOpaqueId(narrationId, "narrationId");
            Objects.requireNonNull(approvedScript, "approvedScript");
            if (locale == null || !locale.matches("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")
                    || contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("FILE narration needs exact locale and audio digest");
            }
            requiredOpaqueVersionId(purposeRef, "purposeRef");
            requiredOpaqueVersionId(performanceApprovalRef, "performanceApprovalRef");
            requiredOpaqueVersionId(voiceRightsRef, "voiceRightsRef");
            requiredOpaqueVersionId(timeMapRef, "timeMapRef");
        }
    }

    public record Clip(
            String clipId,
            String sceneId,
            String trackId,
            SourceVersion source,
            RationalTime sourceIn,
            RationalTime sourceOut,
            RationalTime storyStart,
            RationalTime storyDuration,
            VideoSourceProvenance videoSourceProvenance,
            RegisteredCreditSource registeredCreditSource,
            FileNarrationSource fileNarrationSource) {
        public Clip(String clipId, String sceneId, String trackId, SourceVersion source,
                    RationalTime sourceIn, RationalTime sourceOut, RationalTime storyStart, RationalTime storyDuration,
                    VideoSourceProvenance videoSourceProvenance, RegisteredCreditSource registeredCreditSource) {
            this(clipId, sceneId, trackId, source, sourceIn, sourceOut, storyStart, storyDuration,
                    videoSourceProvenance, registeredCreditSource, null);
        }

        public Clip(String clipId, String sceneId, String trackId, SourceVersion source,
                    RationalTime sourceIn, RationalTime sourceOut, RationalTime storyStart, RationalTime storyDuration,
                    VideoSourceProvenance videoSourceProvenance) {
            this(clipId, sceneId, trackId, source, sourceIn, sourceOut, storyStart, storyDuration,
                    videoSourceProvenance, null);
        }

        public Clip(String clipId, String sceneId, String trackId, SourceVersion source,
                    RationalTime sourceIn, RationalTime sourceOut, RationalTime storyStart, RationalTime storyDuration) {
            this(clipId, sceneId, trackId, source, sourceIn, sourceOut, storyStart, storyDuration, null);
        }

        public Clip {
            clipId = requiredOpaqueId(clipId, "clipId");
            sceneId = requiredOpaqueId(sceneId, "sceneId");
            trackId = requiredOpaqueId(trackId, "trackId");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(sourceIn, "sourceIn");
            Objects.requireNonNull(sourceOut, "sourceOut");
            Objects.requireNonNull(storyStart, "storyStart");
            Objects.requireNonNull(storyDuration, "storyDuration");
            if (sourceIn.clock() != Clock.SOURCE_PRESENTATION || sourceOut.clock() != Clock.SOURCE_PRESENTATION
                    || storyStart.clock() != Clock.STORY || storyDuration.clock() != Clock.STORY) {
                throw new IllegalArgumentException("clip source and story times must use their declared clock domains");
            }
            if (sourceIn.compareTo(sourceOut) >= 0 || storyDuration.ticks() == 0) {
                throw new IllegalArgumentException("clip source interval and story duration must be positive");
            }
            try {
                storyStart.plus(storyDuration);
            } catch (ArithmeticException unrepresentableEnd) {
                throw new IllegalArgumentException("clip story interval end is not representable", unrepresentableEnd);
            }
        }

        public RationalTime storyEnd() { return storyStart.plus(storyDuration); }
    }

    public enum AuthoredTextKind { TITLE, CREDITS }

    /** Exact references recorded by the project owner. Current rights are evaluated by their consumer. */
    public record AuthoredTextSegment(String editOperationId, String layerRef, AuthoredTextKind kind,
                                      String approvedTextVersionRef, String locale, RationalTime storyStart,
                                      RationalTime storyDuration, String layoutRef, String typographyRef,
                                      List<String> sourceRightsDecisionRefs) {
        public AuthoredTextSegment {
            editOperationId = requiredOpaqueId(editOperationId, "editOperationId");
            layerRef = requiredOpaqueId(layerRef, "layerRef");
            Objects.requireNonNull(kind, "kind");
            approvedTextVersionRef = requiredOpaqueVersionId(approvedTextVersionRef, "approvedTextVersionRef");
            if (locale == null || locale.length() > 64) throw new IllegalArgumentException("locale is required");
            new java.util.Locale.Builder().setLanguageTag(locale);
            Objects.requireNonNull(storyStart, "storyStart");
            Objects.requireNonNull(storyDuration, "storyDuration");
            if (storyStart.clock() != Clock.STORY || storyDuration.clock() != Clock.STORY
                    || storyDuration.ticks() == 0) {
                throw new IllegalArgumentException("authored text requires a positive STORY interval");
            }
            storyStart.plus(storyDuration);
            layoutRef = requiredOpaqueVersionId(layoutRef, "layoutRef");
            typographyRef = requiredOpaqueVersionId(typographyRef, "typographyRef");
            sourceRightsDecisionRefs = List.copyOf(sourceRightsDecisionRefs);
            if (sourceRightsDecisionRefs.isEmpty()) throw new IllegalArgumentException("source rights references are required");
            for (String reference : sourceRightsDecisionRefs) requiredOpaqueVersionId(reference, "sourceRightsDecisionRef");
            if (sourceRightsDecisionRefs.stream().distinct().count() != sourceRightsDecisionRefs.size()) {
                throw new IllegalArgumentException("duplicate source rights reference");
            }
        }
    }

    /** Complete immutable graph snapshot. A caller cannot smuggle detached nodes into a revision. */
    public record Graph(String timelineId, List<Scene> scenes, List<Track> tracks, List<Clip> clips,
                        List<AuthoredTextSegment> authoredTextSegments) {
        public Graph(String timelineId, List<Scene> scenes, List<Track> tracks, List<Clip> clips) {
            this(timelineId, scenes, tracks, clips, List.of());
        }

        public Graph {
            timelineId = requiredOpaqueId(timelineId, "timelineId");
            scenes = List.copyOf(scenes == null ? List.of() : scenes);
            tracks = List.copyOf(tracks == null ? List.of() : tracks);
            clips = List.copyOf(clips == null ? List.of() : clips);
            unique(scenes.stream().map(Scene::sceneId).toList(), "sceneId");
            unique(tracks.stream().map(Track::trackId).toList(), "trackId");
            unique(clips.stream().map(Clip::clipId).toList(), "clipId");
            unique(scenes.stream().map(Scene::order).toList(), "scene order");
            unique(tracks.stream().map(t -> new TrackOrder(t.sceneId(), t.order())).toList(), "track order within scene");
            java.util.Set<String> sceneIds = scenes.stream().map(Scene::sceneId).collect(java.util.stream.Collectors.toSet());
            java.util.Set<String> trackIds = tracks.stream().map(Track::trackId).collect(java.util.stream.Collectors.toSet());
            java.util.Map<String, Track> trackById = tracks.stream().collect(java.util.stream.Collectors.toMap(Track::trackId, t -> t));
            for (Track track : tracks) {
                if (!sceneIds.contains(track.sceneId())) throw new IllegalArgumentException("track references a missing scene");
            }
            for (Clip clip : clips) {
                Track track = trackById.get(clip.trackId());
                if (track == null || !sceneIds.contains(clip.sceneId()) || !track.sceneId().equals(clip.sceneId())) {
                    throw new IllegalArgumentException("clip scene and track must belong to the same graph scene");
                }
                if (clip.videoSourceProvenance() != null && track.kind() != TrackKind.VIDEO) {
                    throw new IllegalArgumentException("video source provenance requires a VIDEO clip");
                }
                if (clip.registeredCreditSource() != null && track.semanticRole() != TrackSemanticRole.CREDIT) {
                    throw new IllegalArgumentException("registered credit source requires a CREDIT clip");
                }
                if (clip.fileNarrationSource() != null && track.kind() != TrackKind.AUDIO) {
                    throw new IllegalArgumentException("FILE narration source requires an AUDIO clip");
                }
            }
            java.util.Map<String, Integer> sceneOrder = scenes.stream()
                    .collect(java.util.stream.Collectors.toMap(Scene::sceneId, Scene::order));
            java.util.Map<String, Integer> trackOrder = tracks.stream()
                    .collect(java.util.stream.Collectors.toMap(Track::trackId, Track::order));
            scenes = scenes.stream().sorted(java.util.Comparator.comparingInt(Scene::order)
                    .thenComparing(Scene::sceneId)).toList();
            tracks = tracks.stream().sorted(java.util.Comparator.comparingInt((Track track) -> sceneOrder.get(track.sceneId()))
                    .thenComparingInt(Track::order).thenComparing(Track::trackId)).toList();
            clips = clips.stream().sorted(java.util.Comparator.comparingInt((Clip clip) -> sceneOrder.get(clip.sceneId()))
                    .thenComparingInt(clip -> trackOrder.get(clip.trackId()))
                    .thenComparing(Clip::storyStart).thenComparing(Clip::clipId)).toList();
            authoredTextSegments = List.copyOf(authoredTextSegments == null ? List.of() : authoredTextSegments);
            unique(authoredTextSegments.stream()
                    .map(segment -> new TextSegmentKey(segment.editOperationId(), segment.layerRef())).toList(),
                    "authored text edit and layer");
            for (AuthoredTextSegment segment : authoredTextSegments) {
                Track layer = trackById.get(segment.layerRef());
                if (layer == null || layer.kind() != TrackKind.OVERLAY) {
                    throw new IllegalArgumentException("authored text requires an existing OVERLAY layer");
                }
            }
            authoredTextSegments = authoredTextSegments.stream()
                    .sorted(java.util.Comparator.comparingInt((AuthoredTextSegment segment) ->
                                    sceneOrder.get(trackById.get(segment.layerRef()).sceneId()))
                            .thenComparingInt(segment -> trackOrder.get(segment.layerRef()))
                            .thenComparing(AuthoredTextSegment::storyStart)).toList();
            AuthoredTextSegment previous = null;
            for (AuthoredTextSegment segment : authoredTextSegments) {
                if (previous != null && previous.layerRef().equals(segment.layerRef())
                        && previous.storyStart().plus(previous.storyDuration()).compareTo(segment.storyStart()) > 0) {
                    throw new IllegalArgumentException("authored text intervals overlap within a layer");
                }
                previous = segment;
            }
        }

        public static Graph empty(String timelineId) { return new Graph(timelineId, List.of(), List.of(), List.of()); }

        private static void unique(List<?> values, String label) {
            if (values.stream().distinct().count() != values.size()) throw new IllegalArgumentException("duplicate " + label);
        }
    }

    /** One stable timeline's graph at an opaque immutable semantic version. */
    public record TimelineSnapshot(String semanticVersionId, Graph graph) {
        public TimelineSnapshot {
            semanticVersionId = requiredOpaqueVersionId(semanticVersionId, "semanticVersionId");
            Objects.requireNonNull(graph, "graph");
        }
        public String timelineId() { return graph.timelineId(); }
    }

    public record Actor(String tenantId, String principalId) {
        public Actor {
            tenantId = requiredOpaqueId(tenantId, "tenantId");
            principalId = requiredOpaqueId(principalId, "principalId");
        }
    }

    /**
     * Host-resolved identity and membership binding for the canonical PXD-294 project-list query.
     * The host must validate check time and expiry on each page before constructing or using this value;
     * those refreshed observation times are intentionally excluded from the stable query fingerprint.
     */
    public record CanonicalProjectListContext(
            String tenantId,
            String principalId,
            String workspaceId,
            long identityEpoch,
            String delegationRef,
            String requestedScope,
            String membershipRevision,
            Instant membershipCheckedAt,
            Instant membershipExpiresAt) {
        public static final String DIRECT_DELEGATION_REF = "media.delegation.none.v1";
        public static final String LIST_PROJECTS_SCOPE = "media.operation-slice.list-projects.v1";

        public CanonicalProjectListContext {
            tenantId = requiredOpaqueId(tenantId, "tenantId");
            principalId = requiredOpaqueId(principalId, "principalId");
            workspaceId = requireSelectedWorkspaceId(workspaceId);
            if (identityEpoch < 0) throw new IllegalArgumentException("identityEpoch must not be negative");
            delegationRef = required(delegationRef, "delegationRef");
            requestedScope = required(requestedScope, "requestedScope");
            membershipRevision = required(membershipRevision, "membershipRevision");
            membershipCheckedAt = Objects.requireNonNull(membershipCheckedAt, "membershipCheckedAt");
            membershipExpiresAt = Objects.requireNonNull(membershipExpiresAt, "membershipExpiresAt");
            if (!membershipExpiresAt.isAfter(membershipCheckedAt)) {
                throw new IllegalArgumentException("membershipExpiresAt must be after membershipCheckedAt");
            }
        }

        public Actor actor() { return new Actor(tenantId, principalId); }
    }

    public record Project(String tenantId, String projectId, String workspaceId, String ownerPrincipalId,
                          String title, String headRevisionId) {
        public Project {
            tenantId = requiredOpaqueId(tenantId, "tenantId");
            projectId = requiredOpaqueId(projectId, "projectId");
            workspaceId = requiredOpaqueId(workspaceId, "workspaceId");
            ownerPrincipalId = requiredOpaqueId(ownerPrincipalId, "ownerPrincipalId");
            title = requiredProjectTitle(title);
            headRevisionId = requiredOpaqueId(headRevisionId, "headRevisionId");
        }
    }

    public record Revision(String tenantId, String projectId, String revisionId, String parentRevisionId,
                           List<TimelineSnapshot> timelines) {
        public Revision {
            tenantId = requiredOpaqueId(tenantId, "tenantId");
            projectId = requiredOpaqueId(projectId, "projectId");
            revisionId = requiredOpaqueId(revisionId, "revisionId");
            parentRevisionId = parentRevisionId == null ? null : requiredOpaqueId(parentRevisionId, "parentRevisionId");
            timelines = List.copyOf(Objects.requireNonNull(timelines, "timelines"));
            if (timelines.stream().map(TimelineSnapshot::timelineId).distinct().count() != timelines.size()) {
                throw new IllegalArgumentException("duplicate timelineId");
            }
            for (TimelineSnapshot timeline : timelines) {
                if (timeline.semanticVersionId().equals(revisionId)) {
                    throw new IllegalArgumentException("timeline semanticVersionId must differ from project revisionId");
                }
                for (Clip clip : timeline.graph().clips()) {
                    var provenance = clip.videoSourceProvenance();
                    if (provenance != null && provenance.captureAttempt() != null
                            && !tenantId.equals(provenance.captureAttempt().tenantId())) {
                        throw new IllegalArgumentException("capture source provenance must belong to the project tenant");
                    }
                }
            }
            timelines = timelines.stream().sorted(java.util.Comparator.comparing(TimelineSnapshot::timelineId)).toList();
        }
    }

    public record Created(Project project, Revision initialRevision, boolean createdNow) { }

    /** One metadata-only row in a bounded, point-in-time project observation. */
    public record ProjectListRecord(String projectId, String workspaceId, String title,
                                    String projectState, String headRevisionId) {
        public ProjectListRecord {
            projectId = requiredOpaqueId(projectId, "projectId");
            workspaceId = requiredOpaqueId(workspaceId, "workspaceId");
            title = requiredProjectTitle(title);
            projectState = required(projectState, "projectState");
            if (!"ACTIVE".equals(projectState) && !"ARCHIVED".equals(projectState)) {
                throw new IllegalArgumentException("projectState must be ACTIVE or ARCHIVED");
            }
            headRevisionId = requiredOpaqueVersionId(headRevisionId, "headRevisionId");
        }
    }

    /** Trusted, exact request identity passed to a store after the engine computes its fingerprint. */
    public record ProjectListQuery(Actor actor, String workspaceId, String pageToken, String queryFingerprint,
                                   String nextPageTokenCandidate, String nextPageTokenQueryFingerprint) {
        public ProjectListQuery {
            Objects.requireNonNull(actor, "actor");
            workspaceId = requireSelectedWorkspaceId(workspaceId);
            if (pageToken != null) {
                if (!pageToken.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}")) {
                    throw new IllegalArgumentException("pageToken must be a bounded opaque identifier");
                }
            }
            if (queryFingerprint == null || !queryFingerprint.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("queryFingerprint must be a SHA-256 fingerprint");
            }
            nextPageTokenCandidate = requiredOpaqueId(nextPageTokenCandidate, "nextPageTokenCandidate");
            if (nextPageTokenQueryFingerprint == null
                    || !nextPageTokenQueryFingerprint.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("nextPageTokenQueryFingerprint must be a SHA-256 fingerprint");
            }
        }
    }

    public sealed interface ProjectListResult permits ProjectListObserved, ProjectListUnknown { }

    /** Exact PDP-1 OBSERVED response; snapshots describe metadata at one point in time only. */
    public record ProjectListObserved(String operationRef, String outcome, String tenantId, String principalId,
                                      String workspaceId, String queryFingerprint, String snapshotRef,
                                      String observedAt, List<ProjectListRecord> records, String nextPageToken)
            implements ProjectListResult {
        public ProjectListObserved {
            if (!"media.operation-slice.list-projects".equals(operationRef) || !"OBSERVED".equals(outcome)) {
                throw new IllegalArgumentException("project-list observation identity is invalid");
            }
            tenantId = requiredOpaqueId(tenantId, "tenantId");
            principalId = requiredOpaqueId(principalId, "principalId");
            workspaceId = requireSelectedWorkspaceId(workspaceId);
            if (queryFingerprint == null || !queryFingerprint.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("queryFingerprint must be a SHA-256 fingerprint");
            }
            snapshotRef = requiredOpaqueId(snapshotRef, "snapshotRef");
            if (snapshotRef.length() > 256) throw new IllegalArgumentException("snapshotRef exceeds 256 characters");
            observedAt = required(observedAt, "observedAt");
            try {
                java.time.Instant parsed = java.time.Instant.parse(observedAt);
                if (!observedAt.equals(parsed.toString())) {
                    throw new IllegalArgumentException("observedAt must use canonical UTC formatting");
                }
            }
            catch (java.time.format.DateTimeParseException invalid) {
                throw new IllegalArgumentException("observedAt must be a canonical RFC 3339 UTC timestamp", invalid);
            }
            records = List.copyOf(Objects.requireNonNull(records, "records"));
            if (records.size() > 1000) throw new IllegalArgumentException("project-list page exceeds 1000 rows");
            for (ProjectListRecord record : records) {
                if (!workspaceId.equals(record.workspaceId())) {
                    throw new IllegalArgumentException("project-list record is outside the requested workspace");
                }
            }
            if (nextPageToken != null) {
                nextPageToken = requiredOpaqueId(nextPageToken, "nextPageToken");
                if (nextPageToken.length() > 2048) throw new IllegalArgumentException("nextPageToken exceeds 2048 characters");
            }
        }
    }

    /** Exact PDP-1 UNKNOWN_OBSERVATION response; it carries no rows or continuation token. */
    public record ProjectListUnknown(String operationRef, String outcome, String reason) implements ProjectListResult {
        public ProjectListUnknown {
            if (!"media.operation-slice.list-projects".equals(operationRef)
                    || !"UNKNOWN_OBSERVATION".equals(outcome)
                    || !List.of("AUTHORITY_UNAVAILABLE", "SNAPSHOT_UNAVAILABLE", "PAGE_TOKEN_INVALID",
                            "QUERY_UNAVAILABLE").contains(reason)) {
                throw new IllegalArgumentException("project-list unknown observation is invalid");
            }
        }
    }

    /** One-writer mutation boundary for the project revision aggregate and its timeline snapshots. */
    public interface ProjectTimelineStore {
        Created create(Actor actor, String workspaceId, String title, String requestId,
                       String projectId, String initialRevisionId);
        Project project(Actor actor, String projectId);
        Revision revision(Actor actor, String projectId, String revisionId);
        /**
         * Commits one immutable successor using expected-head CAS. Repeating the same new revision identity,
         * parent and timeline snapshots returns that exact stored revision without moving the project head;
         * reusing the identity with different content is rejected.
         */
        Revision commit(Actor actor, String projectId, String expectedHeadRevisionId,
                       String newRevisionId, List<TimelineSnapshot> timelines);

        /** Returns one bounded metadata page or a typed unknown with no partial rows. */
        default ProjectListResult listProjects(ProjectListQuery query) {
            return new ProjectListUnknown("media.operation-slice.list-projects", "UNKNOWN_OBSERVATION",
                    "QUERY_UNAVAILABLE");
        }

        /** Reads an immutable request receipt before head CAS so a replay remains resolvable after later edits. */
        default Revision replayCommand(Actor actor, String projectId, String canonicalOperationRef,
                                       String requestId, String requestFingerprint) {
            throw commandIdempotencyUnavailable();
        }

        /** Atomically commits one successor revision and its tenant/principal/operation/request receipt. */
        default Revision commitCommand(Actor actor, String projectId, String expectedHeadRevisionId,
                                       String canonicalOperationRef, String requestId, String requestFingerprint,
                                       String newRevisionId, List<TimelineSnapshot> timelines) {
            throw commandIdempotencyUnavailable();
        }

        private static MediaCapabilityNotAdmittedException commandIdempotencyUnavailable() {
            return new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "PROJECT_TIMELINE_COMMAND_IDEMPOTENCY_STORE");
        }
    }

    /** Host-owned live authority read. UNKNOWN or an unavailable port blocks a rights-dependent effect. */
    @FunctionalInterface
    public interface SourceEligibilityPort {
        SourceEligibility current(Actor actor, SourceVersion exactSourceVersion);
    }

    public static class ProjectNotFoundException extends IllegalArgumentException {
        public ProjectNotFoundException() { super("project is not available in this tenant scope"); }
    }

    public static class ProjectAccessDeniedException extends SecurityException {
        public ProjectAccessDeniedException() { super("principal is not authorized to edit this project"); }
    }

    public static class IdempotencyConflictException extends IllegalStateException {
        public IdempotencyConflictException() { super("requestId was already used for this operation with a different payload"); }
    }

    public static class RevisionConflictException extends IllegalStateException {
        private final String expectedRevisionId;
        private final String currentHeadRevisionId;
        public RevisionConflictException(String expectedRevisionId, String currentHeadRevisionId) {
            super("project revision conflict: expected " + expectedRevisionId + " but current head is " + currentHeadRevisionId);
            this.expectedRevisionId = required(expectedRevisionId, "expectedRevisionId");
            this.currentHeadRevisionId = required(currentHeadRevisionId, "currentHeadRevisionId");
        }
        public String expectedRevisionId() { return expectedRevisionId; }
        public String currentHeadRevisionId() { return currentHeadRevisionId; }
    }

    public static class SourceEligibilityException extends SecurityException {
        private final SourceEligibility observed;

        public SourceEligibilityException() { this(SourceEligibility.UNKNOWN); }

        public SourceEligibilityException(SourceEligibility observed) {
            super("one or more exact source versions are not currently eligible: " + observed);
            this.observed = Objects.requireNonNull(observed, "observed");
            if (observed == SourceEligibility.ELIGIBLE) {
                throw new IllegalArgumentException("eligible source status cannot represent an admission failure");
            }
        }

        public SourceEligibility observed() { return observed; }
    }

    public static String required(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        if (!value.equals(value.strip())) {
            throw new IllegalArgumentException(name + " must not have surrounding whitespace");
        }
        return value;
    }

    /** Validates PDP-1's opaque-id scalar before a development adapter accepts an identity. */
    public static String requiredOpaqueId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque id");
        }
        return value;
    }

    /** Validates PDP-1's opaque-version-id scalar; version identity is distinct from a digest. */
    public static String requiredOpaqueVersionId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque version id");
        }
        return value;
    }

    /** Validates the source-defined Unicode display title without normalizing submitted text. */
    public static String requiredProjectTitle(String title) {
        Objects.requireNonNull(title, "title");
        if (title.isBlank()) throw new IllegalArgumentException("title must not be blank");
        if (title.codePointCount(0, title.length()) > 200) {
            throw new IllegalArgumentException("title exceeds the 200 character project limit");
        }
        return title;
    }

    /** Validates J-01's selected workspace identifier against the owner wire schema. */
    public static String requireSelectedWorkspaceId(String workspaceId) {
        if (workspaceId == null || !workspaceId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("workspaceId must be a 1-128 character opaque id");
        }
        return workspaceId;
    }

    /** Validates the J-01 owner wire-schema replay identity before any store side effect. */
    public static String requireCreateProjectRequestId(String requestId) {
        return requireRequestId(requestId);
    }

    public static String requireRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}")) {
            throw new IllegalArgumentException("requestId must be a 1-128 character ASCII opaque key");
        }
        return requestId;
    }

    public static String requireRequestFingerprint(String requestFingerprint) {
        if (requestFingerprint == null || !requestFingerprint.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("requestFingerprint must be a lowercase SHA-256 digest");
        }
        return requestFingerprint;
    }

    public static String requireCanonicalOperationRef(String canonicalOperationRef) {
        if (canonicalOperationRef == null
                || !canonicalOperationRef.matches("media\\.operation\\.[A-Za-z0-9._:-]{1,200}")) {
            throw new IllegalArgumentException("canonicalOperationRef must be a stable Media operation reference");
        }
        return canonicalOperationRef;
    }

    private record TextSegmentKey(String editOperationId, String layerRef) { }

    private record TrackOrder(String sceneId, int order) { }
}
