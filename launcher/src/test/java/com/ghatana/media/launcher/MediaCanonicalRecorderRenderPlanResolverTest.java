package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.Edit;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalRecorderRenderPlanResolverTest {
    private static final String TENANT = "tenant-recorder-plan";
    private static final String PRINCIPAL = "principal-recorder-plan";
    private static final Instant OBSERVED_AT = Instant.parse("2026-12-02T10:30:00Z");

    @Test
    void resolvesCompletePlanProfileOrderedSourcesTypedInputsAndCaptionCompanionFromExactRevision() {
        try (Fixture fixture = fixture(true, true)) {
            var requestRef = revisionRef(fixture);
            var first = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    requestRef, fixture.authenticated(), fixture.projects());
            var again = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    requestRef, fixture.authenticated(), fixture.projects());

            assertThat(first.planVersion()).isEqualTo(again.planVersion());
            assertThat(first.planVersion().tenantId()).isEqualTo(TENANT);
            assertThat(first.planVersion().planId()).startsWith("rp-");
            assertThat(first.planVersion().fingerprint()).matches("sha256:[a-f0-9]{64}");
            assertThat(first.profile().version().profileRef())
                    .isEqualTo(MediaCanonicalRecorderRenderPlanResolver.PROFILE_ID);
            assertThat(first.profile().version().profileVersion()).isEqualTo("1");
            assertThat(first.profile().version().configurationDigest()).matches("sha256:[a-f0-9]{64}");
            Map<String, Object> outputPolicy = object(first.profile().output().get("artifactRegistrationPolicy"));
            assertThat(outputPolicy).containsEntry("appliesTo",
                    "single-required-playable-output-and-any-required-caption-WebVTT-companion")
                    .containsEntry("cap", "30-days; reused-existing-development-artifact-retention-cap");
            assertThat(object(outputPolicy.get("classification"))).containsEntry("floor", "INTERNAL")
                    .containsEntry("rule", "maximum-of-INTERNAL-and-every-exact-source-artifact-classification")
                    .containsEntry("classOrder", List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"))
                    .containsEntry("unknownOrMissing", "reject")
                    .containsEntry("callerClassification",
                            "never-authoritative; any-caller-value-must-equal-the-host-derived-classification-or-be-denied");
            assertThat(object(outputPolicy.get("expiresAt"))).containsEntry("anchor", "host-output-registration-time")
                    .containsEntry("rule", "minimum-of-registration-time-plus-30-days-every-exact-source-artifact-"
                            + "expiresAt-and-every-accepted-current-source-rights-decision-expiresAt")
                    .containsEntry("exactSourceRefs",
                            "every-exact-sourceSnapshot.artifactVersionRef-including-caption-and-credit-sources")
                    .containsEntry("rightsRefs",
                            "every-current-source-rights-decision-bound-to-the-exact-sourceSnapshot-version")
                    .containsEntry("remainingLifetime", "must-be-strictly-positive-at-registration");
            assertThat(outputPolicy).containsEntry("failureCases", List.of(
                    "missing-or-malformed-source-classification",
                    "unknown-source-classification",
                    "caller-classification-downgrade",
                    "source-artifact-expired-at-registration",
                    "source-rights-decision-expired-at-registration",
                    "output-expiry-after-any-source-or-rights-expiry",
                    "output-expiry-after-30-day-cap",
                    "nonpositive-computed-retention"));
            assertThat(object(first.plan().canonicalMaterial().get("outputSlotAndPolicy")))
                    .containsEntry("artifactRegistrationPolicy", outputPolicy);
            assertThat(first.profile().configuration()).containsEntry("durationPolicyRef",
                    "exact-STORY-end-of-the-VIDEO-sequence; required-CREDIT-slate-occupies-only-the-final-five-"
                            + "seconds-and-does-not-extend-duration; duration-at-least-5-seconds-and-at-most-86400-seconds");
            assertThat(first.plan().orderedRoleSources()).extracting(
                    MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource::role)
                    .containsExactly(
                            MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTURE,
                            MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTURE,
                            MediaCanonicalRecorderRenderPlanResolver.SourceRole.NARRATION,
                            MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTION,
                            MediaCanonicalRecorderRenderPlanResolver.SourceRole.CREDIT);
            assertThat(first.plan().orderedSourceVersionRefs()).extracting(
                    ref -> ref.artifactId() + "@" + ref.versionId())
                    .containsExactly(
                            "capture-main@capture-version-1", "capture-main@capture-version-1",
                            "narration-main@narration-version-1", "caption-main@caption-version-1",
                            "credit-main@credit-version-1");
            assertThat(first.typedInputs()).hasSize(5)
                    .containsExactlyElementsOf(first.plan().orderedSourceVersionRefs().stream()
                            .map(ref -> ref.toJsonValue()).toList());
            assertThat(first.requiredCompanionArtifacts()).hasSize(1);
            RequiredCompanionArtifact companion = first.requiredCompanionArtifacts().getFirst();
            assertThat(companion.kind().name()).isEqualTo("CAPTION_WEBVTT_SIDECAR");
            assertThat(companion.expectedOutputSlotRef()).isEqualTo("final-playable-recording");
            assertThat(companion.exactOrderedCaptionSourceVersionRefs()).containsExactly(
                    first.plan().exactOrderedCaptionClipRefs().getFirst().sourceVersion());
            assertThat(first.plan().captionSidecarRequired()).isTrue();
            assertThat(first.plan().persistedMediaRunRefs()).isEmpty();
            assertThat(first.plan().finalDurationFrames()).isEqualTo(300);
            assertThat(first.plan().creditSlate().fullFrame()).isTrue();
            assertThat(first.plan().creditSlate().opaque()).isTrue();
            assertThat(first.plan().creditSlate().storyStart().ticks()).isEqualTo(150);
            assertThat(first.plan().creditSlate().storyEnd())
                    .isEqualTo(new RationalTime(10, 1, 1, Clock.STORY));
            assertThat(first.expectedSourceSnapshotValue()).containsEntry("projectBacked", true);
            assertThat(first.expectedSourceSnapshotValue()).containsKey("snapshotDigest");
        }
    }

    @Test
    void createsHostConfirmationReceiptOnlyAfterOwnerSelectorsMatchAndIgnoresCallerActorOrTime() {
        try (Fixture fixture = fixture(true, true)) {
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects());
            MediaCanonicalJobSubmitRequest request = validRequest(owner, fixture.authenticated(), "render-request-1");

            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(
                    request, fixture.authenticated(), fixture.projects(), OBSERVED_AT);

            assertThat(resolved.immutableInputFingerprint()).matches("sha256:[a-f0-9]{64}");
            assertThat(resolved.confirmationReceipt()).containsEntry("actorPrincipalId", PRINCIPAL)
                    .containsEntry("requestId", "render-request-1")
                    .containsEntry("operationRef", "media.operation.action.submit-render")
                    .containsEntry("observedAt", OBSERVED_AT.toString())
                    .containsEntry("immutableInputFingerprint", resolved.immutableInputFingerprint());
            assertThat(resolved.confirmationReceipt().get("planVersion")).isEqualTo(Map.of(
                    "planId", resolved.planVersion().planId(), "fingerprint", resolved.planVersion().fingerprint()));
            assertThat(resolved.rendererRequest().exactTimelineSnapshot()).isEqualTo(resolved.plan().timelineSnapshot());
            assertThat(resolved.rendererRequest().captionSidecarRequired()).isTrue();
            assertThat(resolved.sourceRightsRequirements().exactOrderedSourceVersionRefs())
                    .containsExactlyElementsOf(resolved.plan().orderedSourceVersionRefs());
            assertThat(resolved.resolvedPurposeFields()).containsEntry("purpose", "media.recording.render")
                    .containsEntry("purposeRef", "purpose-render");
        }
    }

    @Test
    void rejectsCallerPlanSourceProfileOrConfirmationAssertionsThatDifferFromOwnerResults() {
        try (Fixture fixture = fixture(true, true)) {
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects());
            MediaCanonicalJobSubmitRequest valid = validRequest(owner, fixture.authenticated(), "render-request-2");

            Map<String, Object> wrongTarget = mutableObject(valid.directRequestFields());
            wrongTarget.put("exactTargetRefs", List.of(Map.of(
                    "objectType", "media.domain.resolved-plan",
                    "identity", Map.of("tenantId", TENANT, "planId", "caller-plan"),
                    "exactVersion", Map.of("planId", "caller-plan", "fingerprint", "sha256:" + "a".repeat(64)))));
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolve(
                    replaceDirect(valid, wrongTarget), fixture.authenticated(), fixture.projects(), OBSERVED_AT))
                    .isInstanceOf(MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure.class)
                    .satisfies(error -> assertThat(((MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure) error)
                            .errorCode()).isEqualTo("PLAN_UNAVAILABLE"));

            Map<String, Object> wrongSource = mutableObject(valid.directRequestFields());
            Map<String, Object> sourceSnapshot = mutableObject(wrongSource.get("sourceSnapshot"));
            sourceSnapshot.put("snapshotId", "caller-snapshot");
            wrongSource.put("sourceSnapshot", sourceSnapshot);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolve(
                    replaceDirect(valid, wrongSource), fixture.authenticated(), fixture.projects(), OBSERVED_AT))
                    .isInstanceOf(MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure.class)
                    .satisfies(error -> assertThat(((MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure) error)
                            .errorCode()).isEqualTo("SOURCE_UNAVAILABLE"));

            Map<String, Object> wrongProfile = mutableObject(valid.canonicalRequest());
            Map<String, Object> profile = mutableObject(wrongProfile.get("profile"));
            profile.put("configurationDigest", "sha256:" + "c".repeat(64));
            wrongProfile.put("profile", profile);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolve(
                    new MediaCanonicalJobSubmitRequest(wrongProfile), fixture.authenticated(), fixture.projects(), OBSERVED_AT))
                    .isInstanceOf(MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure.class)
                    .satisfies(error -> assertThat(((MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure) error)
                            .errorCode()).isEqualTo("PROFILE_UNAVAILABLE"));

            Map<String, Object> wrongConfirmation = mutableObject(valid.directRequestFields());
            Map<String, Object> confirmation = mutableObject(wrongConfirmation.get("explicitConfirmation"));
            confirmation.put("effectDigest", "sha256:" + "f".repeat(64));
            wrongConfirmation.put("explicitConfirmation", confirmation);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolve(
                    replaceDirect(valid, wrongConfirmation), fixture.authenticated(), fixture.projects(), OBSERVED_AT))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("resolved effect");
        }
    }

    @Test
    void omitsCaptionCompanionWhenNoCaptionSourcesExist() {
        try (Fixture fixture = fixture(false, true)) {
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects());
            assertThat(owner.requiredCompanionArtifacts()).isEmpty();
            assertThat(owner.plan().captionSidecarRequired()).isFalse();
            assertThat(owner.plan().exactOrderedCaptionClipRefs()).isEmpty();
        }
    }

    @Test
    void refusesUnboundOverlayRolesAndNonFrameRepresentableStoryBoundaries() {
        try (Fixture fixture = fixture(false, false)) {
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects()))
                    .isInstanceOf(MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure.class)
                    .hasMessageContaining("without the source-defined CREDIT role");
        }
        try (Fixture fixture = fixtureWithSubFrameCredit()) {
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects()))
                    .isInstanceOf(MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure.class)
                    .hasMessageContaining("not exactly representable at CFR 30");
        }
    }

    private static MediaCanonicalJobSubmitRequest validRequest(
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner,
            AuthenticatedPrincipal authenticated,
            String requestId) {
        Map<String, Object> direct = new LinkedHashMap<>();
        direct.put("exactTargetRefs", List.of(owner.expectedExactTargetRef()));
        direct.put("admittedOperationRef", "media.operation.action.submit-render");
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of("objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", "sha256:" + "0".repeat(64)));
        direct.put("sourceSnapshot", owner.expectedSourceSnapshotValue());
        direct.put("renderProfileRef", owner.profile().version().profileRef());
        direct.put("destinationOptions", List.of());
        Map<String, Object> canonical = canonicalRequest(requestId, direct, owner);
        List<Map<String, Object>> companionValues = owner.requiredCompanionArtifacts().stream()
                .map(RequiredCompanionArtifact::toJsonValue).toList();
        String inputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                canonical, direct, authenticated, companionValues);
        String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                authenticated, requestId, owner.planVersion(), inputFingerprint);
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of("objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", effectDigest));
        return new MediaCanonicalJobSubmitRequest(canonicalRequest(requestId, direct, owner));
    }

    private static Map<String, Object> canonicalRequest(
            String requestId,
            Map<String, Object> direct,
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("operationRef", "media.operation.job.submit.v1");
        canonical.put("operationVersion", 1);
        canonical.put("capabilityRef", "media.job.submit");
        canonical.put("targetOperationRef", "media.operation.action.submit-render");
        canonical.put("targetOperationVersion", 1);
        canonical.put("directRequestFields", direct);
        canonical.put("parameters", Map.of());
        canonical.put("requestId", requestId);
        canonical.put("typedInputs", owner.typedInputs());
        canonical.put("profile", owner.expectedProfileValue());
        canonical.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        canonical.put("deadline", Map.of("maximumDurationMs", 60_000));
        canonical.put("resourceBudget", Map.of(
                "maximumInputBytes", 268_435_456L,
                "maximumOutputBytes", 2_147_483_648L,
                "maximumAttempts", 1,
                "maximumCostUnits", 0));
        canonical.put("purpose", "media.recording.render");
        canonical.put("purposeRef", "purpose-render");
        return canonical;
    }

    private static MediaCanonicalJobSubmitRequest replaceDirect(
            MediaCanonicalJobSubmitRequest request, Map<String, Object> direct) {
        Map<String, Object> canonical = mutableObject(request.canonicalRequest());
        canonical.put("directRequestFields", direct);
        return new MediaCanonicalJobSubmitRequest(canonical);
    }

    private static Fixture fixture(boolean captions, boolean creditRole) {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        String workspace = projects.workspaceId(TENANT, PRINCIPAL);
        var created = projects.createProject(TENANT, PRINCIPAL, workspace, "Recorder plan", "project-create-1");
        var timeline = projects.createTimeline(TENANT, PRINCIPAL, created.project().projectId(),
                created.initialRevision().revisionId(), "timeline-main");
        List<Edit> edits = new ArrayList<>();
        edits.add(new AddScene(new Scene("scene-main", 0)));
        edits.add(new AddTrack(new Track("video-track", "scene-main", TrackKind.VIDEO, 0)));
        edits.add(new AddTrack(new Track("audio-track", "scene-main", TrackKind.AUDIO, 1)));
        if (captions) edits.add(new AddTrack(new Track("caption-track", "scene-main", TrackKind.CAPTION, 2)));
        int creditOrder = captions ? 3 : 2;
        edits.add(new AddTrack(new Track("credit-track", "scene-main", TrackKind.OVERLAY, creditOrder,
                creditRole ? TrackSemanticRole.CREDIT : null)));
        edits.add(new PutClip(clip("video-early", "video-track", "capture-main", "capture-version-1",
                0, 150, 0, 150)));
        edits.add(new PutClip(clip("video-late", "video-track", "capture-main", "capture-version-1",
                0, 150, 150, 150)));
        edits.add(new PutClip(clip("narration", "audio-track", "narration-main", "narration-version-1",
                0, 150, 0, 150)));
        if (captions) edits.add(new PutClip(clip("caption", "caption-track", "caption-main", "caption-version-1",
                0, 150, 150, 150)));
        edits.add(new PutClip(clip("credit", "credit-track", "credit-main", "credit-version-1",
                0, 150, 150, 150)));
        var revision = projects.editTimeline(TENANT, PRINCIPAL, created.project().projectId(),
                "timeline-main", timeline.revisionId(), edits);
        return new Fixture(projects, revision, new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH));
    }

    private static Fixture fixtureWithSubFrameCredit() {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        String workspace = projects.workspaceId(TENANT, PRINCIPAL);
        var created = projects.createProject(TENANT, PRINCIPAL, workspace, "Subframe plan", "project-create-subframe");
        var timeline = projects.createTimeline(TENANT, PRINCIPAL, created.project().projectId(),
                created.initialRevision().revisionId(), "timeline-main");
        var revision = projects.editTimeline(TENANT, PRINCIPAL, created.project().projectId(), "timeline-main",
                timeline.revisionId(), List.of(
                        new AddScene(new Scene("scene-main", 0)),
                        new AddTrack(new Track("video-track", "scene-main", TrackKind.VIDEO, 0)),
                        new AddTrack(new Track("credit-track", "scene-main", TrackKind.OVERLAY, 1,
                                TrackSemanticRole.CREDIT)),
                        new PutClip(new Clip("video", "scene-main", "video-track",
                                new SourceVersion("capture", "capture-v1"),
                                new RationalTime(0, 60, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(599, 60, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(0, 60, 1, Clock.STORY),
                                new RationalTime(599, 60, 1, Clock.STORY))),
                        new PutClip(new Clip("credit", "scene-main", "credit-track",
                                new SourceVersion("credit", "credit-v1"),
                                new RationalTime(0, 60, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(300, 60, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(299, 60, 1, Clock.STORY),
                                new RationalTime(300, 60, 1, Clock.STORY)))));
        return new Fixture(projects, revision, new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH));
    }

    private static Clip clip(String clipId, String trackId, String artifactId, String versionId,
                             long sourceStart, long sourceDuration, long storyStart, long storyDuration) {
        return new Clip(clipId, "scene-main", trackId, new SourceVersion(artifactId, versionId),
                new RationalTime(sourceStart, 30, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(sourceStart + sourceDuration, 30, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(storyStart, 30, 1, Clock.STORY),
                new RationalTime(storyDuration, 30, 1, Clock.STORY));
    }

    private static MediaCanonicalJobSubmitRequest.ProjectRevisionRef revisionRef(Fixture fixture) {
        return new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                TENANT, fixture.revision().projectId(), fixture.revision().revisionId());
    }

    private static Map<String, Object> mutableObject(Map<String, Object> value) {
        return new LinkedHashMap<>(value);
    }

    private static Map<String, Object> mutableObject(Object value) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("expected object");
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, nested) -> copy.put((String) key, nested));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("expected object");
        return (Map<String, Object>) map;
    }

    private record Fixture(
            MediaDevProjectTimelineRuntime projects,
            com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision revision,
            AuthenticatedPrincipal authenticated) implements AutoCloseable {
        @Override public void close() { projects.close(); }
    }
}
