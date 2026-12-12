package com.ghatana.media.production.timeline;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StoryboardPlannerTest {
    private static final Actor OWNER = new Actor("tenant-a", "principal-a");
    private static final SourceVersion SOURCE_A = new SourceVersion("artifact-a", "version-4");
    private static final SourceVersion SOURCE_B = new SourceVersion("artifact-b", "version-2");

    @Test
    void preparationIsRepeatableHonorsDeclaredSceneShotOrderAndRetainsExactStoryTimeAndSources() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.AuthoredBrief brief = brief(List.of(SOURCE_B));
        StoryboardPlanner.AuthoredScene laterOrder = scene("a-scene", 1, 0, List.of(
                shot("a-shot", 1, 2, List.of(SOURCE_A)),
                shot("z-shot", 0, 5, List.of(SOURCE_B))));
        StoryboardPlanner.AuthoredScene firstOrder = scene("z-scene", 0, 12, List.of(
                shot("a-shot-2", 1, 15, List.of()), shot("z-shot-2", 0, 18, List.of(SOURCE_A))));

        StoryboardPlanner.ScenePlan first = planner.prepare(OWNER, "project-1", "head-8", "plan-1", "v1",
                brief, List.of(laterOrder, firstOrder));
        StoryboardPlanner.ScenePlan repeated = planner.prepare(OWNER, "project-1", "head-8", "plan-1", "v1",
                brief, List.of(firstOrder, laterOrder));

        assertThat(first).isEqualTo(repeated);
        assertThat(first.scenes()).extracting(StoryboardPlanner.PlannedScene::sceneId)
                .containsExactly("z-scene", "a-scene");
        assertThat(first.scenes().getFirst().shots()).extracting(StoryboardPlanner.PlannedShot::shotId)
                .containsExactly("z-shot-2", "a-shot-2");
        assertThat(first.scenes().get(1).shots()).extracting(StoryboardPlanner.PlannedShot::shotId)
                .containsExactly("z-shot", "a-shot");
        assertThat(first.scenes().getFirst().storyStart()).isEqualTo(story(12));
        assertThat(first.scenes().get(1).storyStart()).isEqualTo(story(0));
        assertThat(first.scenes().get(1).shots().getFirst().storyStart()).isEqualTo(story(5));
        assertThat(first.exactSources()).containsExactly(SOURCE_A, SOURCE_B);
        assertThat(first.disposition()).isEqualTo(StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE);
        assertThat(first.state()).isEqualTo(StoryboardPlanner.EditionState.LOCAL_DRAFT);
        assertThat(rights.calls()).isEqualTo(4); // unique source refs per prepare: A and B
    }

    @Test
    void authoredAndPreparedPlanReferenceCollectionsAreImmutableSnapshots() {
        List<SourceVersion> briefReferences = new java.util.ArrayList<>(List.of(SOURCE_B));
        List<SourceVersion> shotReferences = new java.util.ArrayList<>(List.of(SOURCE_A));
        List<StoryboardPlanner.ShotInput> shotInputs = new java.util.ArrayList<>(List.of(
                shot("snapshot-shot", 0, 0, shotReferences)));
        List<StoryboardPlanner.AuthoredScene> authoredScenes = new java.util.ArrayList<>(List.of(
                scene("snapshot-scene", 0, 0, shotInputs)));
        StoryboardPlanner.AuthoredBrief brief = brief(briefReferences);

        StoryboardPlanner.ScenePlan plan = new StoryboardPlanner(new CountingRights()).prepare(OWNER,
                "project-snapshot", "head-snapshot", "plan-snapshot", "v1", brief, authoredScenes);

        briefReferences.clear();
        shotReferences.clear();
        shotInputs.clear();
        authoredScenes.clear();

        assertThat(brief.exactReferences()).containsExactly(SOURCE_B);
        assertThat(plan.scenes()).hasSize(1);
        assertThat(plan.scenes().getFirst().shots()).hasSize(1);
        assertThat(plan.exactSources()).containsExactly(SOURCE_A, SOURCE_B);
        assertThatThrownBy(() -> plan.scenes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> plan.scenes().getFirst().shots().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> plan.exactSources().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void sourceReferenceSnapshotStopsAtLocalSafetyLimitEvenWhenListUnderreportsSize() {
        AtomicInteger consumed = new AtomicInteger();
        List<SourceVersion> underreported = new java.util.AbstractList<>() {
            @Override public SourceVersion get(int index) { throw new AssertionError("must use bounded iterator"); }
            @Override public int size() { return 1; }
            @Override public java.util.Iterator<SourceVersion> iterator() {
                return new java.util.Iterator<>() {
                    @Override public boolean hasNext() { return true; }
                    @Override public SourceVersion next() {
                        return new SourceVersion("artifact-" + consumed.getAndIncrement(), "version-1");
                    }
                };
            }
        };

        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredBrief(
                "brief-bounded-sources", "b1", "personal-project", "An authored story", underreported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("4096-item safety limit");
        assertThat(consumed).hasValue(StoryboardPlanner.MAX_SOURCES_PER_COLLECTION);
    }

    @Test
    void planWideSourceReferenceLimitRejectsAmplificationBeforeRightsInspection() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        List<StoryboardPlanner.ShotInput> shots = java.util.stream.IntStream.range(0, 5)
                .mapToObj(shotIndex -> shot("aggregate-source-shot-" + shotIndex, shotIndex, shotIndex,
                        java.util.stream.IntStream.range(0, StoryboardPlanner.MAX_SOURCES_PER_COLLECTION)
                                .mapToObj(sourceIndex -> new SourceVersion(
                                        "aggregate-source-" + (shotIndex * StoryboardPlanner.MAX_SOURCES_PER_COLLECTION
                                                + sourceIndex),
                                        "version-1"))
                                .toList()))
                .toList();
        StoryboardPlanner.AuthoredScene scene = scene("aggregate-source-scene", 0, 0, shots);

        assertThatThrownBy(() -> planner.prepare(OWNER, "project-source-bound", "head-source-bound",
                "plan-source-bound", "v1", brief(List.of()), List.of(scene)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16384 total source-reference safety limit");
        assertThat(rights.calls()).isZero();
    }

    @Test
    void publicPlanBoundaryAllowsAggregateSourcesAcrossMultipleBoundedCollections() {
        List<SourceVersion> briefSources = sourceRange("brief", 3_000);
        List<SourceVersion> shotSources = sourceRange("shot", 3_000);
        StoryboardPlanner.AuthoredBrief brief = new StoryboardPlanner.AuthoredBrief(
                "brief-aggregate", "b1", "personal-project", "An authored story", briefSources);
        StoryboardPlanner.PlannedShot shot = new StoryboardPlanner.PlannedShot(
                "shot-aggregate", 0, "shot intent", story(0), story(1), shotSources);
        StoryboardPlanner.PlannedScene scene = new StoryboardPlanner.PlannedScene(
                "scene-aggregate", 0, "scene intent", story(0), story(2), List.of(shot));
        List<SourceVersion> aggregateSources = new java.util.ArrayList<>(briefSources);
        aggregateSources.addAll(shotSources);

        StoryboardPlanner.ScenePlan plan = new StoryboardPlanner.ScenePlan("tenant-a", "principal-a",
                "project-aggregate", "plan-aggregate", "v1", "head-aggregate", brief, List.of(scene),
                aggregateSources, StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE);

        assertThat(plan.exactSources()).hasSize(6_000);
        assertThat(plan.exactSources()).containsAll(briefSources).containsAll(shotSources);
    }

    @Test
    void reviewIsASeparateImmutableReceiptForTheExactSavedEditionAndRechecksRights() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-6", "plan-review", "v1",
                brief(List.of(SOURCE_B)), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of(SOURCE_A))))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        StoryboardPlanner.SavedPlan saved = planner.save(OWNER, plan, null, "save-review", new MutableAuthority("head-6"));
        AtomicInteger reviewCalls = new AtomicInteger();
        StoryboardPlanner.ScenePlanReviewAuthority reviewAuthority = (reviewer, exact, revision, request) -> {
            reviewCalls.incrementAndGet();
            assertThat(exact).isEqualTo(saved);
            assertThat(revision).isEqualTo("head-6");
            assertThat(request).isEqualTo("review-1");
            return new StoryboardPlanner.ReviewedPlan(exact, reviewer, revision, "review-receipt-1",
                    StoryboardPlanner.EditionState.REVIEWED);
        };

        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-stale", "review-stale", reviewAuthority))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class);
        assertThat(reviewCalls).hasValue(0);
        StoryboardPlanner.ReviewedPlan reviewed = planner.review(OWNER, saved, "head-6", "review-1", reviewAuthority);
        assertThat(reviewed.state()).isEqualTo(StoryboardPlanner.EditionState.REVIEWED);
        assertThat(reviewed.savedPlan()).isSameAs(saved);
        assertThat(reviewed.reviewReceipt()).isEqualTo("review-receipt-1");
        assertThat(saved.state()).isEqualTo(StoryboardPlanner.EditionState.PERSISTED_DRAFT);
        assertThat(reviewCalls).hasValue(1);

        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.REVOKED);
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-6", "review-2", reviewAuthority))
                .isInstanceOf(StoryboardPlanner.SourceRightsDeniedException.class);
        assertThat(reviewCalls).hasValue(1);
    }

    @Test
    void publicReviewedPlanConstructionEnforcesProjectRevisionOpaqueIdBoundary() {
        StoryboardPlanner.ScenePlan plan = new StoryboardPlanner(new CountingRights()).prepare(OWNER,
                "project-review-identity", "head-review-identity", "plan-review-identity", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of())))));
        StoryboardPlanner.SavedPlan saved = new StoryboardPlanner.SavedPlan(plan, "owner-receipt");
        String maximumOpaqueId = "r" + "x".repeat(127);

        StoryboardPlanner.ReviewedPlan reviewed = new StoryboardPlanner.ReviewedPlan(saved, OWNER,
                maximumOpaqueId, "review-receipt", StoryboardPlanner.EditionState.REVIEWED);
        assertThat(reviewed.projectRevisionId()).isEqualTo(maximumOpaqueId);

        for (String invalid : List.of("", " ", ":starts-with-punctuation", "contains/slash", "x".repeat(129))) {
            assertThatThrownBy(() -> new StoryboardPlanner.ReviewedPlan(saved, OWNER, invalid,
                    "review-receipt", StoryboardPlanner.EditionState.REVIEWED))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("projectRevisionId")
                    .hasMessageContaining("owner opaque-ID format");
        }
    }

    @Test
    void freshRightsAreRecheckedAtAppendAndMissingStaleRevokedOrUnknownSourcesFailClosed() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-1", "plan-2", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0, List.of(shot("shot", 0, 0, List.of(SOURCE_A))))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        MutableAuthority authority = new MutableAuthority("head-1");
        planner.save(OWNER, plan, null, "save-1", authority);
        assertThat(rights.calls()).isEqualTo(2); // once for candidate preparation and once immediately before append

        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.MISSING);
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-1", "plan-missing", "v1",
                brief(List.of()), List.of(scene("scene-missing", 0, 0, List.of(shot("shot-missing", 0, 0, List.of(SOURCE_A)))))))
                .isInstanceOf(StoryboardPlanner.SourceReferenceMissingException.class);
        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.STALE);
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-1", "plan-stale", "v1",
                brief(List.of()), List.of(scene("scene-stale", 0, 0, List.of(shot("shot-stale", 0, 0, List.of(SOURCE_A)))))))
                .isInstanceOf(StoryboardPlanner.StaleSourceVersionException.class);
        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.REVOKED);
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-1", "plan-revoked", "v1",
                brief(List.of()), List.of(scene("scene-revoked", 0, 0, List.of(shot("shot-revoked", 0, 0, List.of(SOURCE_A)))))))
                .isInstanceOf(StoryboardPlanner.SourceRightsDeniedException.class);
        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.UNKNOWN);
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-1", "plan-unknown", "v1",
                brief(List.of()), List.of(scene("scene-unknown", 0, 0, List.of(shot("shot-unknown", 0, 0, List.of(SOURCE_A)))))))
                .isInstanceOf(StoryboardPlanner.SourceAuthorityUnavailableException.class);
    }

    @Test
    void revokedOrUnknownSourceBetweenPreparationAndSaveBlocksAppend() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-revoke", "plan-revoke", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of(SOURCE_A))))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        MutableAuthority authority = new MutableAuthority("head-revoke");

        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.REVOKED);
        assertThatThrownBy(() -> planner.save(OWNER, plan, null, "save-revoked", authority))
                .isInstanceOf(StoryboardPlanner.SourceRightsDeniedException.class);
        assertThat(authority.saved).isEmpty();

        rights.decision(SOURCE_A, StoryboardPlanner.SourceDecision.UNKNOWN);
        assertThatThrownBy(() -> planner.save(OWNER, plan, null, "save-unknown", authority))
                .isInstanceOf(StoryboardPlanner.SourceAuthorityUnavailableException.class);
        assertThat(authority.saved).isEmpty();
    }

    @Test
    void forgedAppendReceiptForAnotherEditionIsRejected() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-receipt", "plan-receipt", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan otherUnbound = planner.prepare(OWNER, "project-1", "head-receipt", "plan-other", "v1",
                brief(List.of()), List.of(scene("other-scene", 0, 0,
                        List.of(shot("other-shot", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        StoryboardPlanner.ScenePlan other = bound(otherUnbound);
        StoryboardPlanner.ScenePlanAuthority forged = (actor, requested, head, parent, requestId) ->
                new StoryboardPlanner.SavedPlan(other, "controlled-test-receipt");

        assertThatThrownBy(() -> planner.save(OWNER, plan, null, "save-forged", forged))
                .isInstanceOf(StoryboardPlanner.ScenePlanAuthorityProtocolException.class)
                .hasMessageContaining("exact draft edition");
    }

    @Test
    void missingDurablePlanAndReviewAuthoritiesFailClosed() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-unavailable", "plan-unavailable", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        NotAdmittedStoryboardAuthority unavailable = new NotAdmittedStoryboardAuthority();

        assertThatThrownBy(() -> planner.save(OWNER, plan, null, "save-unavailable", unavailable))
                .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class)
                .satisfies(error -> {
                    var notAdmitted = (com.ghatana.media.runtime.MediaCapabilityNotAdmittedException) error;
                    assertThat(notAdmitted.reason()).isEqualTo(
                            com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED);
                    assertThat(notAdmitted.modality()).isEqualTo("STORYBOARD_PLAN_STORE");
                });

        StoryboardPlanner.SavedPlan saved = new StoryboardPlanner.SavedPlan(plan, "controlled-owner-receipt");
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-unavailable", "review-unavailable", unavailable))
                .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class)
                .satisfies(error -> assertThat(((com.ghatana.media.runtime.MediaCapabilityNotAdmittedException) error)
                        .modality()).isEqualTo("STORYBOARD_REVIEW_AUTHORITY"));
    }

    @Test
    void staleProjectHeadPlanParentAndDuplicateVersionAreConflictsWithoutReplacingPriorEdition() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        MutableAuthority authority = new MutableAuthority("head-3");
        StoryboardPlanner.ScenePlan firstUnbound = planner.prepare(OWNER, "project-1", "head-3", "plan-3", "v1",
                brief(List.of()), List.of(scene("scene-1", 0, 0, List.of(shot("shot-1", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan first = bound(firstUnbound);
        StoryboardPlanner.SavedPlan saved = planner.save(OWNER, first, null, "save-2", authority);
        assertThat(saved.plan().semanticVersion()).isEqualTo("v1");
        assertThatThrownBy(() -> planner.save(OWNER, first, null, "save-3", authority))
                .isInstanceOf(StoryboardPlanner.DuplicateScenePlanVersionException.class);

        StoryboardPlanner.ScenePlan successorUnbound = planner.prepare(OWNER, "project-1", "head-3", "plan-3", "v2",
                brief(List.of()), List.of(scene("scene-2", 0, 1, List.of(shot("shot-2", 0, 1, List.of())))));
        StoryboardPlanner.ScenePlan successor = bound(successorUnbound);
        assertThatThrownBy(() -> planner.save(OWNER, successor, "wrong-parent", "save-4", authority))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("plan parent");

        authority.projectHead = "head-4";
        assertThatThrownBy(() -> planner.save(OWNER, successor, "v1", "save-5", authority))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("project head");
        assertThat(authority.saved).containsKey("plan-3/v1");
        assertThat(authority.saved).doesNotContainKey("plan-3/v2");
    }

    @Test
    void blankParentSemanticVersionCannotBeSilentlyReinterpretedAsNoParent() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-parent", "plan-parent", "v1",
                brief(List.of(SOURCE_A)), List.of(scene("scene-parent", 0, 0,
                        List.of(shot("shot-parent", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        MutableAuthority authority = new MutableAuthority("head-parent");
        int rightsReadsBeforeSave = rights.calls();

        assertThatThrownBy(() -> planner.save(OWNER, plan, "  ", "save-blank-parent", authority))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedParentSemanticVersion must not be blank");
        for (String invalidParent : List.of(":starts-with-punctuation", "bad_parent", "contains/slash", "x".repeat(129))) {
            assertThatThrownBy(() -> planner.save(OWNER, plan, invalidParent, "save-invalid-parent", authority))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("expectedParentSemanticVersion")
                    .hasMessageContaining("owner version format");
        }
        assertThat(rights.calls()).isEqualTo(rightsReadsBeforeSave);
        assertThat(authority.saved).isEmpty();

        StoryboardPlanner.SavedPlan initialEdition = planner.save(OWNER, plan, null, "save-no-parent", authority);
        assertThat(initialEdition.plan()).isEqualTo(plan);
        assertThat(authority.saved).containsKey("plan-parent/v1");
    }

    @Test
    void scenePlanIdentityUsesOwnerOpaqueIdsBeforeRightsAndAtPublicConstructionBoundary() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        StoryboardPlanner.AuthoredBrief brief = brief(List.of(SOURCE_A));
        List<StoryboardPlanner.AuthoredScene> scenes = List.of(scene("scene", 0, 0,
                List.of(shot("shot", 0, 0, List.of()))));

        String maximumOpaqueId = "a" + "x".repeat(127);
        StoryboardPlanner.ScenePlan plan = planner.prepare(OWNER, maximumOpaqueId, "head-identity",
                maximumOpaqueId, "v1", brief, scenes);
        assertThat(plan.projectId()).isEqualTo(maximumOpaqueId);
        assertThat(plan.scenePlanId()).isEqualTo(maximumOpaqueId);
        int rightsCallsAfterValidIdentity = rights.calls();
        assertThat(rightsCallsAfterValidIdentity).isEqualTo(1);

        String maximumVersion = "v" + "x".repeat(127);
        StoryboardPlanner.ScenePlan maximumVersionPlan = planner.prepare(OWNER, "project", "head-version",
                "plan-version", maximumVersion, brief(List.of()), scenes);
        assertThat(maximumVersionPlan.semanticVersion()).isEqualTo(maximumVersion);
        int rightsCallsAfterValidVersion = rights.calls();
        assertThat(rightsCallsAfterValidVersion).isEqualTo(rightsCallsAfterValidIdentity);

        for (String invalid : List.of("", " ", ":starts-with-punctuation", "contains/slash", "x".repeat(129))) {
            assertThatThrownBy(() -> planner.prepare(OWNER, invalid, "head-identity", "plan", "v1", brief, scenes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("owner opaque-ID format");
            assertThatThrownBy(() -> planner.prepare(OWNER, "project", "head-identity", invalid, "v1", brief, scenes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("owner opaque-ID format");
        }
        for (String invalidVersion : List.of("", " ", ":starts-with-punctuation", "has_underbar", "contains/slash",
                "x".repeat(129))) {
            assertThatThrownBy(() -> planner.prepare(OWNER, "project", "head-version", "plan", invalidVersion,
                    brief(List.of(SOURCE_A)), scenes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("semanticVersion")
                    .hasMessageContaining("owner version format");
        }
        assertThat(rights.calls()).isEqualTo(rightsCallsAfterValidVersion);

        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan("tenant-a", "principal-a", "bad/project", "plan",
                "v1", "head-1", brief, plan.scenes(), plan.exactSources(),
                StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("projectId")
                .hasMessageContaining("owner opaque-ID format");
        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan("tenant-a", "principal-a", "project", "bad/plan",
                "v1", "head-1", brief, plan.scenes(), plan.exactSources(),
                StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scenePlanId")
                .hasMessageContaining("owner opaque-ID format");
        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan("tenant-a", "principal-a", "project", "plan",
                "bad_version", "head-1", brief, plan.scenes(), plan.exactSources(),
                StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("semanticVersion")
                .hasMessageContaining("owner version format");
    }

    @Test
    void authoredBriefIdentityUsesOwnerSceneBriefOpaqueIdAndSemanticVersionScalars() {
        String maximumId = "b" + "x".repeat(127);
        String maximumVersion = "v" + "x".repeat(127);
        StoryboardPlanner.AuthoredBrief maximum = new StoryboardPlanner.AuthoredBrief(
                maximumId, maximumVersion, "personal-project", "An authored story", List.of());
        assertThat(maximum.briefId()).isEqualTo(maximumId);
        assertThat(maximum.semanticVersion()).isEqualTo(maximumVersion);

        for (String invalidId : List.of("", " ", ":brief", "brief/1", "x".repeat(129), "brïef")) {
            assertThatThrownBy(() -> new StoryboardPlanner.AuthoredBrief(
                    invalidId, "v1", "personal-project", "An authored story", List.of()))
                    .as("scene brief ID %s", invalidId)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("briefId")
                    .hasMessageContaining("owner opaque-ID format");
        }
        for (String invalidVersion : List.of("", " ", ":v1", "bad_version", "v/1", "x".repeat(129))) {
            assertThatThrownBy(() -> new StoryboardPlanner.AuthoredBrief(
                    "brief-valid", invalidVersion, "personal-project", "An authored story", List.of()))
                    .as("scene brief semantic version %s", invalidVersion)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("semanticVersion")
                    .hasMessageContaining("owner version format");
        }
    }

    @Test
    void projectRevisionIdentityIsBoundedAndValidatedBeforeRightsOrReviewAuthority() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        List<StoryboardPlanner.AuthoredScene> scenes = List.of(scene("scene", 0, 0,
                List.of(shot("shot", 0, 0, List.of(SOURCE_A)))));
        int initialRightsCalls = rights.calls();

        for (String invalidRevision : List.of("", " ", ":starts-with-punctuation", "contains/slash", "x".repeat(129))) {
            assertThatThrownBy(() -> planner.prepare(OWNER, "project", invalidRevision, "plan", "v1",
                    brief(List.of()), scenes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("expectedProjectRevisionId")
                    .hasMessageContaining("owner opaque-ID format");
        }
        assertThat(rights.calls()).isEqualTo(initialRightsCalls);

        StoryboardPlanner.ScenePlan plan = planner.prepare(OWNER, "project", "head-valid", "plan", "v1",
                brief(List.of()), scenes);
        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan("tenant-a", "principal-a", "project", "plan",
                "v1", "head/invalid", brief(List.of()), plan.scenes(), plan.exactSources(),
                StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedProjectRevisionId")
                .hasMessageContaining("owner opaque-ID format");

        StoryboardPlanner.SavedPlan saved = new StoryboardPlanner.SavedPlan(plan, "owner-receipt");
        AtomicInteger reviewCalls = new AtomicInteger();
        StoryboardPlanner.ScenePlanReviewAuthority reviewAuthority = (reviewer, exact, revision, request) -> {
            reviewCalls.incrementAndGet();
            return new StoryboardPlanner.ReviewedPlan(exact, reviewer, revision, "review-receipt",
                    StoryboardPlanner.EditionState.REVIEWED);
        };
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head/invalid", "review-invalid", reviewAuthority))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedProjectRevisionId")
                .hasMessageContaining("owner opaque-ID format");
        assertThat(reviewCalls).hasValue(0);
    }

    @Test
    void ownerSceneReferenceLimitIsEnforcedBeforeRightsOrAuthorityEffects() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        List<StoryboardPlanner.AuthoredScene> withinLimit = java.util.stream.IntStream.range(0, 256)
                .mapToObj(index -> scene("scene-" + index, index, index,
                        List.of(shot("shot-" + index, 0, index, List.of()))))
                .toList();

        StoryboardPlanner.ScenePlan plan = planner.prepare(OWNER, "project-1", "head-limit", "plan-limit", "v1",
                brief(List.of(SOURCE_A)), withinLimit);
        assertThat(plan.scenes()).hasSize(256);
        assertThat(rights.calls()).isEqualTo(1);

        List<StoryboardPlanner.AuthoredScene> overLimit = java.util.stream.IntStream.range(0, 257)
                .mapToObj(index -> scene("over-scene-" + index, index, index,
                        List.of(shot("over-shot-" + index, 0, index, List.of()))))
                .toList();
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-limit", "plan-over", "v1",
                brief(List.of(SOURCE_A)), overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 scene-reference limit");
        assertThat(rights.calls()).isEqualTo(1);
    }

    @Test
    void ownerSceneReferenceLimitUsesBoundedIteratorRatherThanUntrustedListSize() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        List<StoryboardPlanner.AuthoredScene> actual = java.util.stream.IntStream.range(0, 257)
                .mapToObj(index -> scene("dishonest-scene-" + index, index, index,
                        List.of(shot("dishonest-shot-" + index, 0, index, List.of()))))
                .toList();
        List<StoryboardPlanner.AuthoredScene> inaccurateSize = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.AuthoredScene get(int index) { return actual.get(index); }
            @Override public int size() { return 1; }
            @Override public java.util.Iterator<StoryboardPlanner.AuthoredScene> iterator() {
                return actual.iterator();
            }
        };

        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-limit", "plan-inaccurate-size", "v1",
                brief(List.of(SOURCE_A)), inaccurateSize))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 scene-reference limit");
        assertThat(rights.calls()).isZero();
    }

    @Test
    void directScenePlanConstructionRejectsDeclaredOversizeBeforeIteration() {
        AtomicInteger iteratorCalls = new AtomicInteger();
        List<StoryboardPlanner.PlannedScene> oversized = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.PlannedScene get(int index) { return plannedScene(index); }
            @Override public int size() { return StoryboardPlanner.MAX_SCENES + 1; }
            @Override public java.util.Iterator<StoryboardPlanner.PlannedScene> iterator() {
                iteratorCalls.incrementAndGet();
                return List.<StoryboardPlanner.PlannedScene>of().iterator();
            }
        };

        assertThatThrownBy(() -> directPlan(oversized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 scene-reference limit");
        assertThat(iteratorCalls).hasValue(0);
    }

    @Test
    void directScenePlanConstructionBoundsUnderreportedIteratorAtItem257() {
        List<StoryboardPlanner.PlannedScene> actual = java.util.stream.IntStream.range(0, 257)
                .mapToObj(StoryboardPlannerTest::plannedScene).toList();
        AtomicInteger consumed = new AtomicInteger();
        List<StoryboardPlanner.PlannedScene> underreported = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.PlannedScene get(int index) { return actual.get(index); }
            @Override public int size() { return 1; }
            @Override public java.util.Iterator<StoryboardPlanner.PlannedScene> iterator() {
                java.util.Iterator<StoryboardPlanner.PlannedScene> delegate = actual.iterator();
                return new java.util.Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public StoryboardPlanner.PlannedScene next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> directPlan(underreported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 scene-reference limit");
        assertThat(consumed).hasValue(StoryboardPlanner.MAX_SCENES);
    }

    @Test
    void directScenePlanConstructionPreservesNormalPlanAndStableSort() {
        StoryboardPlanner.ScenePlan plan = directPlan(List.of(plannedScene(1), plannedScene(0)));

        assertThat(plan.scenes()).extracting(StoryboardPlanner.PlannedScene::sceneId)
                .containsExactly("planned-scene-0", "planned-scene-1");
        assertThat(plan.exactSources()).isEmpty();
    }

    @Test
    void bindingPreservesPositionOrderAndRequiresExactPlanSceneAndRevisionTimelineReferences() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights(), timelineEngine(OWNER,
                "project-binding", "revision-binding", List.of(
                new TimelineSnapshot("timeline-semantic-v7", Graph.empty("timeline-main")),
                new TimelineSnapshot("timeline-semantic-v8", Graph.empty("timeline-alt")))));
        StoryboardPlanner.ScenePlan draft = planner.prepare(OWNER, "project-binding", "revision-binding",
                "plan-binding", "v3", brief(List.of()), List.of(
                        scene("scene-later-order", 1, 0, List.of(shot("shot-b", 0, 0, List.of()))),
                        scene("scene-first-order", 0, 30, List.of(shot("shot-a", 0, 30, List.of())))));
        StoryboardPlanner.ScenePlanRef planRef = new StoryboardPlanner.ScenePlanRef(
                "tenant-a", "project-binding", "plan-binding", "v3");
        StoryboardPlanner.SceneGraphRef firstRef = new StoryboardPlanner.SceneGraphRef(
                "tenant-a", "project-binding", "graph-authored-first", "graph-v5");
        StoryboardPlanner.SceneGraphRef secondRef = new StoryboardPlanner.SceneGraphRef(
                "tenant-a", "project-binding", "graph-authored-second", "graph-v2");
        List<StoryboardPlanner.SceneGraphRef> orderedRefs = List.of(firstRef, secondRef);
        StoryboardPlanner.TimelineRef timelineRef = new StoryboardPlanner.TimelineRef(
                "tenant-a", "project-binding", "timeline-main", "timeline-semantic-v7");

        StoryboardPlanner.ScenePlan bound = planner.bind(OWNER, draft, "revision-binding", planRef, orderedRefs, timelineRef);

        assertThat(bound.binding().scenePlanRef()).isEqualTo(planRef);
        assertThat(bound.scenes()).extracting(StoryboardPlanner.PlannedScene::sceneId)
                .containsExactly("scene-first-order", "scene-later-order");
        assertThat(bound.binding().sceneRefs()).containsExactly(firstRef, secondRef);
        assertThat(bound.binding().expectedProjectRevisionId()).isEqualTo("revision-binding");
        assertThat(bound.binding().timelineRef()).isEqualTo(timelineRef);
        assertThat(bound.binding().timelineSnapshotSemanticVersionId()).isEqualTo("timeline-semantic-v7");
        assertThat(bound.binding().sceneRefs().getFirst().sceneGraphId()).isNotEqualTo(bound.scenes().getFirst().sceneId());

        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef, List.of(firstRef), timelineRef))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly one reference per ordered planned scene");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef,
                List.of(firstRef, secondRef, new StoryboardPlanner.SceneGraphRef(
                        "tenant-a", "project-binding", "graph-extra", "graph-v1")), timelineRef))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly one reference per ordered planned scene");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef,
                List.of(firstRef, firstRef), timelineRef))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unique");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef,
                List.of(firstRef, new StoryboardPlanner.SceneGraphRef(
                        "tenant-b", "project-binding", "graph-foreign-tenant", "graph-v1")), timelineRef))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("plan tenant and project");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding",
                new StoryboardPlanner.ScenePlanRef("tenant-a", "project-binding", "other-plan", "v3"),
                orderedRefs, timelineRef))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact prepared plan edition");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-newer", planRef, orderedRefs, timelineRef))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("expected ProjectRevision");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef, orderedRefs,
                new StoryboardPlanner.TimelineRef("tenant-a", "project-binding", "timeline-absent", "timeline-semantic-v7")))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("not contained in the expected ProjectRevision");
        assertThatThrownBy(() -> planner.bind(OWNER, draft, "revision-binding", planRef, orderedRefs,
                new StoryboardPlanner.TimelineRef("tenant-a", "project-binding", "timeline-main", "timeline-semantic-v8")))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("does not match the snapshot");
        assertThatThrownBy(() -> planner.bind(OWNER, bound, "revision-binding", planRef, orderedRefs, timelineRef))
                .isInstanceOf(StoryboardPlanner.ScenePlanAuthorityProtocolException.class)
                .hasMessageContaining("cannot be rebound");

        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan(bound.tenantId(), bound.ownerPrincipalId(),
                bound.projectId(), bound.scenePlanId(), bound.semanticVersion(), bound.expectedProjectRevisionId(),
                new StoryboardPlanner.AuthoredBrief("brief-1", "b1", "personal-project", "changed brief", List.of()),
                bound.scenes(), bound.exactSources(), bound.disposition(), bound.binding()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact prepared storyboard payload");
        StoryboardPlanner.PlannedScene originalScene = bound.scenes().getFirst();
        StoryboardPlanner.PlannedScene changedScene = new StoryboardPlanner.PlannedScene(originalScene.sceneId(),
                originalScene.authoredOrder(), "changed scene intent", originalScene.storyStart(),
                originalScene.storyDuration(), originalScene.shots());
        assertThatThrownBy(() -> new StoryboardPlanner.ScenePlan(bound.tenantId(), bound.ownerPrincipalId(),
                bound.projectId(), bound.scenePlanId(), bound.semanticVersion(), bound.expectedProjectRevisionId(),
                bound.brief(), List.of(changedScene, bound.scenes().get(1)), bound.exactSources(),
                bound.disposition(), bound.binding()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact prepared storyboard payload");
    }

    @Test
    void authoredStoryTimebaseSceneSourcesAndVersionedAdjacentTransitionSurviveBinding() {
        StoryboardPlanner.StoryTimebase timebase = new StoryboardPlanner.StoryTimebase(
                "story-clock-a", "story-stream-a", "story-origin-a", -4, 24, 1);
        StoryboardPlanner.SceneGraphRef first = new StoryboardPlanner.SceneGraphRef(
                OWNER.tenantId(), "project-story-timebase", "graph-a", "graph-v1");
        StoryboardPlanner.SceneGraphRef second = new StoryboardPlanner.SceneGraphRef(
                OWNER.tenantId(), "project-story-timebase", "graph-b", "graph-v2");
        StoryboardPlanner.TransitionSpec transition = new StoryboardPlanner.TransitionSpec(
                "transition-a", "transition-v1", first, second, story(1).plus(story(0)),
                StoryboardPlanner.TransitionKind.DISSOLVE);
        StoryboardPlanner.AuthoredScene sceneA = new StoryboardPlanner.AuthoredScene("scene-a", 0, "first",
                story(0), story(1), List.of(shot("shot-a", 0, 0, List.of(SOURCE_A))), List.of(SOURCE_A),
                StoryboardPlanner.ContinuityDisposition.NEEDS_REVIEW);
        StoryboardPlanner.AuthoredScene sceneB = new StoryboardPlanner.AuthoredScene("scene-b", 1, "second",
                story(1), story(1), List.of(shot("shot-b", 0, 1, List.of(SOURCE_B))), List.of(SOURCE_B),
                StoryboardPlanner.ContinuityDisposition.UNKNOWN);
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights(), timelineEngine(OWNER,
                "project-story-timebase", "revision-story-timebase", List.of(
                        new TimelineSnapshot("timeline-v1", Graph.empty("timeline-main")))));

        StoryboardPlanner.ScenePlan draft = planner.prepare(OWNER, "project-story-timebase",
                "revision-story-timebase", "plan-story-timebase", "edition-v1", brief(List.of()),
                List.of(sceneA, sceneB), timebase, List.of(transition));
        StoryboardPlanner.ScenePlan bound = planner.bind(OWNER, draft, "revision-story-timebase",
                new StoryboardPlanner.ScenePlanRef(OWNER.tenantId(), "project-story-timebase",
                        "plan-story-timebase", "edition-v1"), List.of(first, second),
                new StoryboardPlanner.TimelineRef(OWNER.tenantId(), "project-story-timebase",
                        "timeline-main", "timeline-v1"));

        assertThat(bound.storyTimebase()).isEqualTo(timebase);
        assertThat(bound.transitions()).containsExactly(transition);
        assertThat(bound.scenes()).extracting(StoryboardPlanner.PlannedScene::authoredOrder).containsExactly(0, 1);
        assertThat(bound.scenes()).extracting(StoryboardPlanner.PlannedScene::continuityDisposition)
                .containsExactly(StoryboardPlanner.ContinuityDisposition.NEEDS_REVIEW,
                        StoryboardPlanner.ContinuityDisposition.UNKNOWN);
        assertThat(bound.exactSources()).containsExactly(SOURCE_A, SOURCE_B);

        StoryboardPlanner.TransitionSpec nonAdjacent = new StoryboardPlanner.TransitionSpec(
                "transition-b", "transition-v1", second, first, story(1), StoryboardPlanner.TransitionKind.CUT);
        StoryboardPlanner.ScenePlan withInvalidTransition = planner.prepare(OWNER, "project-story-timebase",
                "revision-story-timebase", "plan-story-timebase-other", "edition-v1", brief(List.of()),
                List.of(sceneA, sceneB), timebase, List.of(nonAdjacent));
        assertThatThrownBy(() -> planner.bind(OWNER, withInvalidTransition, "revision-story-timebase",
                new StoryboardPlanner.ScenePlanRef(OWNER.tenantId(), "project-story-timebase",
                        "plan-story-timebase-other", "edition-v1"), List.of(first, second),
                new StoryboardPlanner.TimelineRef(OWNER.tenantId(), "project-story-timebase",
                        "timeline-main", "timeline-v1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("adjacent exact ordered SceneGraph");

        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredScene("scene-validated", 0, "claimed",
                story(0), story(1), List.of(shot("shot-validated", 0, 0, List.of(SOURCE_A))), List.of(SOURCE_A),
                StoryboardPlanner.ContinuityDisposition.VALIDATED))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be marked validated");
    }

    @Test
    void unboundLocalDraftCannotBeAppendedOrReviewed() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.ScenePlan plan = planner.prepare(OWNER, "project-unbound", "revision-unbound",
                "plan-unbound", "v1", brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlanRef planRef = new StoryboardPlanner.ScenePlanRef(
                "tenant-a", "project-unbound", "plan-unbound", "v1");
        StoryboardPlanner.SceneGraphRef sceneRef = new StoryboardPlanner.SceneGraphRef(
                "tenant-a", "project-unbound", "graph-unbound", "v1");
        StoryboardPlanner.TimelineRef timelineRef = new StoryboardPlanner.TimelineRef(
                "tenant-a", "project-unbound", "timeline-unbound", "v1");
        assertThatThrownBy(() -> planner.bind(OWNER, plan, "revision-unbound", planRef,
                List.of(sceneRef), timelineRef))
                .isInstanceOf(StoryboardPlanner.ScenePlanAuthorityProtocolException.class)
                .hasMessageContaining("ProjectTimelineEngine is required");
        AtomicInteger appendCalls = new AtomicInteger();
        StoryboardPlanner.ScenePlanAuthority authority = (actor, requested, revision, parent, requestId) -> {
            appendCalls.incrementAndGet();
            return new StoryboardPlanner.SavedPlan(requested, "receipt");
        };

        assertThatThrownBy(() -> planner.save(OWNER, plan, null, "save-unbound", authority))
                .isInstanceOf(StoryboardPlanner.ScenePlanAuthorityProtocolException.class)
                .hasMessageContaining("must be bound");
        assertThat(appendCalls).hasValue(0);
        StoryboardPlanner.SavedPlan fabricatedSaved = new StoryboardPlanner.SavedPlan(plan, "receipt");
        assertThatThrownBy(() -> planner.review(OWNER, fabricatedSaved, "revision-unbound", "review-unbound",
                (reviewer, saved, revision, requestId) -> {
                    throw new AssertionError("unbound draft must not reach review authority");
                }))
                .isInstanceOf(StoryboardPlanner.ScenePlanAuthorityProtocolException.class)
                .hasMessageContaining("must be bound");
    }

    @Test
    void changedOrderedSceneRefsUnderSameRequestIdentityAreAReplayConflict() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.ScenePlan draft = planner.prepare(OWNER, "project-replay", "revision-replay",
                "plan-replay", "v1", brief(List.of()), List.of(
                        scene("scene-a", 0, 0, List.of(shot("shot-a", 0, 0, List.of()))),
                        scene("scene-b", 1, 10, List.of(shot("shot-b", 0, 10, List.of())))));
        StoryboardPlanner.ScenePlanRef planRef = new StoryboardPlanner.ScenePlanRef(
                "tenant-a", "project-replay", "plan-replay", "v1");
        StoryboardPlanner.SceneGraphRef graphA = new StoryboardPlanner.SceneGraphRef(
                "tenant-a", "project-replay", "graph-a", "graph-v1");
        StoryboardPlanner.SceneGraphRef graphB = new StoryboardPlanner.SceneGraphRef(
                "tenant-a", "project-replay", "graph-b", "graph-v1");
        TimelineSnapshot snapshot = new TimelineSnapshot("timeline-v1", Graph.empty("timeline-replay"));
        StoryboardPlanner bindingPlanner = new StoryboardPlanner(new CountingRights(),
                timelineEngine(OWNER, "project-replay", "revision-replay", List.of(snapshot)));
        StoryboardPlanner.TimelineRef timelineRef = new StoryboardPlanner.TimelineRef(
                "tenant-a", "project-replay", "timeline-replay", "timeline-v1");
        StoryboardPlanner.ScenePlan firstOrder = bindingPlanner.bind(OWNER, draft, "revision-replay", planRef,
                List.of(graphA, graphB), timelineRef);
        StoryboardPlanner.ScenePlan changedOrder = bindingPlanner.bind(OWNER, draft, "revision-replay", planRef,
                List.of(graphB, graphA), timelineRef);
        Map<String, StoryboardPlanner.ScenePlan> receipts = new HashMap<>();
        StoryboardPlanner.ScenePlanAuthority authority = (actor, requested, head, parent, requestId) -> {
            StoryboardPlanner.ScenePlan prior = receipts.putIfAbsent(requestId, requested);
            if (prior != null && !prior.equals(requested)) {
                throw new StoryboardPlanner.ScenePlanConflictException(
                        "storyboard save requestId was already used with a different ordered payload");
            }
            if (prior != null) return new StoryboardPlanner.SavedPlan(prior, "original-receipt");
            return new StoryboardPlanner.SavedPlan(requested, "original-receipt");
        };

        StoryboardPlanner.SavedPlan first = planner.save(OWNER, firstOrder, null, "same-request", authority);
        assertThat(first.plan().binding().sceneRefs()).containsExactly(graphA, graphB);
        assertThatThrownBy(() -> planner.save(OWNER, changedOrder, null, "same-request", authority))
                .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                .hasMessageContaining("different ordered payload");
    }

    @Test
    void storyboardSaveRequestIdsFollowOwnerActionWireShapeAndReviewRequiresAnIdentity() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.ScenePlan unboundPlan = planner.prepare(OWNER, "project-1", "head-request", "plan-request", "v1",
                brief(List.of()), List.of(scene("scene", 0, 0,
                        List.of(shot("shot", 0, 0, List.of())))));
        StoryboardPlanner.ScenePlan plan = bound(unboundPlan);
        AtomicInteger saveCalls = new AtomicInteger();
        StoryboardPlanner.ScenePlanAuthority saveAuthority = (actor, requested, head, parent, requestId) -> {
            saveCalls.incrementAndGet();
            return new StoryboardPlanner.SavedPlan(requested, "receipt-" + requestId);
        };

        for (String invalid : List.of(":starts-with-punctuation", "contains spaces", "x".repeat(129))) {
            assertThatThrownBy(() -> planner.save(OWNER, plan, null, invalid, saveAuthority))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("owner-action format");
        }
        assertThat(saveCalls).hasValue(0);
        assertThat(planner.save(OWNER, plan, null, "save:owner-action.v1_1", saveAuthority).ownerReceipt())
                .isEqualTo("receipt-save:owner-action.v1_1");
        assertThat(saveCalls).hasValue(1);

        StoryboardPlanner.SavedPlan saved = new StoryboardPlanner.SavedPlan(plan, "existing-receipt");
        AtomicInteger reviewCalls = new AtomicInteger();
        StoryboardPlanner.ScenePlanReviewAuthority reviewAuthority = (reviewer, exact, revision, requestId) -> {
            reviewCalls.incrementAndGet();
            return new StoryboardPlanner.ReviewedPlan(exact, reviewer, revision, "review-" + requestId,
                    StoryboardPlanner.EditionState.REVIEWED);
        };
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-request", " ", reviewAuthority))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owner-action format");
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-request", ":starts-with-punctuation", reviewAuthority))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owner-action format");
        assertThatThrownBy(() -> planner.review(OWNER, saved, "head-request", "r".repeat(129), reviewAuthority))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owner-action format");
        assertThat(reviewCalls).hasValue(0);
        assertThat(reviewCalls).hasValue(0);
        assertThat(planner.review(OWNER, saved, "head-request", "review:owner-action.v1", reviewAuthority)
                .reviewReceipt()).isEqualTo("review-review:owner-action.v1");
        assertThat(reviewCalls).hasValue(1);
    }

    @Test
    void malformedOrDuplicateSceneAndShotIdentitiesAndNonStoryTimeAreRejected() {
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights());
        StoryboardPlanner.AuthoredScene first = scene("scene-1", 0, 0, List.of(shot("shot-1", 0, 0, List.of())));
        StoryboardPlanner.AuthoredScene duplicateShot = scene("scene-2", 1, 3, List.of(shot("shot-1", 0, 3, List.of())));
        assertThatThrownBy(() -> planner.prepare(OWNER, "project-1", "head-1", "plan-4", "v1",
                brief(List.of()), List.of(first, duplicateShot)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate storyboard shot");
        assertThatThrownBy(() -> new StoryboardPlanner.ShotInput("bad-time", 0, "intent",
                new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 24, 1, Clock.STORY), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("story-clock");
    }

    @Test
    void authoredShotIntervalsMustStayInsideTheirScene() {
        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredScene("scene", 0, "scene intent",
                story(10), story(5), List.of(shot("before", 0, 9, List.of()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contained by its scene");
        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredScene("scene", 0, "scene intent",
                story(10), story(5), List.of(shot("after", 0, 15, List.of()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contained by its scene");

        // Mixed exact rates are compared as rational story time, without rounding to frame ticks.
        assertThat(new StoryboardPlanner.AuthoredScene("scene", 0, "scene intent",
                story(10), story(5), List.of(new StoryboardPlanner.ShotInput("inside", 0, "shot intent",
                        new RationalTime(21, 2, 1, Clock.STORY), new RationalTime(1, 2, 1, Clock.STORY), List.of()))))
                .isNotNull();

        // The immutable planned value is also a public construction boundary; callers must not
        // bypass the authored-input interval check and then persist an invalid plan.
        assertThatThrownBy(() -> new StoryboardPlanner.PlannedScene("planned", 0, "scene intent",
                story(10), story(5), List.of(new StoryboardPlanner.PlannedShot("outside", 0, "shot intent",
                        story(9), story(1), List.of()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("planned shot story interval must be contained by its scene");
        assertThat(new StoryboardPlanner.PlannedScene("planned", 0, "scene intent", story(10), story(5),
                List.of(new StoryboardPlanner.PlannedShot("inside", 0, "shot intent",
                        new RationalTime(21, 2, 1, Clock.STORY), new RationalTime(1, 2, 1, Clock.STORY), List.of()))))
                .isNotNull();
    }

    @Test
    void unrepresentableExactStoryIntervalEndIsRejectedAsInvalidInput() {
        RationalTime start = new RationalTime(1, Long.MAX_VALUE, 1, Clock.STORY);
        RationalTime duration = new RationalTime(1, Long.MAX_VALUE - 1, 1, Clock.STORY);

        assertThatThrownBy(() -> new StoryboardPlanner.ShotInput(
                "shot-overflow", 0, "shot intent", start, duration, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shot story interval end is not exactly representable")
                .hasCauseInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredScene(
                "scene-overflow", 0, "scene intent", start, duration, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scene story interval end is not exactly representable")
                .hasCauseInstanceOf(ArithmeticException.class);
    }

    @Test
    void authoredAndPlannedShotListsAreBoundedByActualTraversal() {
        List<StoryboardPlanner.ShotInput> actual = java.util.stream.IntStream.range(0,
                StoryboardPlanner.MAX_SHOTS_PER_SCENE + 1)
                .mapToObj(index -> shot("bounded-shot-" + index, index, 0, List.of())).toList();
        AtomicInteger consumed = new AtomicInteger();
        List<StoryboardPlanner.ShotInput> underreported = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.ShotInput get(int index) { return actual.get(index); }
            @Override public int size() { return 1; }
            @Override public java.util.Iterator<StoryboardPlanner.ShotInput> iterator() {
                java.util.Iterator<StoryboardPlanner.ShotInput> delegate = actual.iterator();
                return new java.util.Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public StoryboardPlanner.ShotInput next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> new StoryboardPlanner.AuthoredScene(
                "scene-shot-bound", 0, "scene intent", story(0), story(20), underreported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1024 shot-per-scene safety limit");
        assertThat(consumed).hasValue(StoryboardPlanner.MAX_SHOTS_PER_SCENE);

        AtomicInteger plannedIterations = new AtomicInteger();
        List<StoryboardPlanner.PlannedShot> declaredOversize = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.PlannedShot get(int index) {
                throw new AssertionError("declared oversize list must be rejected before traversal");
            }
            @Override public int size() { return StoryboardPlanner.MAX_SHOTS_PER_SCENE + 1; }
            @Override public java.util.Iterator<StoryboardPlanner.PlannedShot> iterator() {
                plannedIterations.incrementAndGet();
                return List.<StoryboardPlanner.PlannedShot>of().iterator();
            }
        };
        assertThatThrownBy(() -> new StoryboardPlanner.PlannedScene(
                "planned-scene-shot-bound", 0, "scene intent", story(0), story(20), declaredOversize))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1024 shot-per-scene safety limit");
        assertThat(plannedIterations).hasValue(0);
    }

    @Test
    void authoredAndDirectPlansRejectMoreThanTheTotalShotSafetyLimitBeforeRightsOrPersistence() {
        CountingRights rights = new CountingRights();
        StoryboardPlanner planner = new StoryboardPlanner(rights);
        List<StoryboardPlanner.AuthoredScene> authored = authoredScenesWithShotCount(
                StoryboardPlanner.MAX_TOTAL_SHOTS + 1);

        assertThatThrownBy(() -> planner.prepare(OWNER, "project-shot-total", "head-shot-total",
                "plan-shot-total", "v1", brief(List.of()), authored))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10000 total-shot safety limit");
        assertThat(rights.calls()).isZero();

        List<StoryboardPlanner.PlannedScene> planned = authored.stream().map(scene ->
                new StoryboardPlanner.PlannedScene(scene.sceneId(), scene.order(), scene.intent(),
                        scene.storyStart(), scene.storyDuration(), scene.shots().stream().map(shot ->
                        new StoryboardPlanner.PlannedShot(shot.shotId(), shot.order(), shot.intent(),
                                shot.storyStart(), shot.storyDuration(), shot.exactSources())).toList())).toList();
        List<StoryboardPlanner.PlannedScene> withUnvisitedSentinel = new java.util.ArrayList<>(planned);
        withUnvisitedSentinel.add(plannedScene(999));
        AtomicInteger consumedScenes = new AtomicInteger();
        List<StoryboardPlanner.PlannedScene> underreported = new java.util.AbstractList<>() {
            @Override public StoryboardPlanner.PlannedScene get(int index) {
                throw new AssertionError("bounded plan copy must use the iterator");
            }
            @Override public int size() { return 1; }
            @Override public java.util.Iterator<StoryboardPlanner.PlannedScene> iterator() {
                java.util.Iterator<StoryboardPlanner.PlannedScene> delegate = withUnvisitedSentinel.iterator();
                return new java.util.Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public StoryboardPlanner.PlannedScene next() {
                        consumedScenes.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };
        assertThatThrownBy(() -> directPlan(underreported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10000 total-shot safety limit");
        assertThat(consumedScenes).hasValue(planned.size());
    }

    private static StoryboardPlanner.AuthoredBrief brief(List<SourceVersion> refs) {
        return new StoryboardPlanner.AuthoredBrief("brief-1", "b1", "personal-project", "An authored story", refs);
    }

    private static List<SourceVersion> sourceRange(String prefix, int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(index -> new SourceVersion(prefix + "-source-" + index, "version-1"))
                .toList();
    }

    private static StoryboardPlanner.ScenePlan directPlan(List<StoryboardPlanner.PlannedScene> scenes) {
        return new StoryboardPlanner.ScenePlan("tenant-a", "principal-a", "project-1", "plan-1", "v1",
                "head-1", brief(List.of()), scenes, List.of(), StoryboardPlanner.DraftDisposition.LOCAL_DRAFT_CANDIDATE);
    }

    private static StoryboardPlanner.ScenePlan bound(StoryboardPlanner.ScenePlan draft) {
        Actor actor = new Actor(draft.tenantId(), draft.ownerPrincipalId());
        TimelineSnapshot timeline = new TimelineSnapshot("timeline-test-v1", Graph.empty("timeline-test"));
        StoryboardPlanner planner = new StoryboardPlanner(new CountingRights(), timelineEngine(actor,
                draft.projectId(), draft.expectedProjectRevisionId(), List.of(timeline)));
        StoryboardPlanner.ScenePlanRef planRef = new StoryboardPlanner.ScenePlanRef(draft.tenantId(),
                draft.projectId(), draft.scenePlanId(), draft.semanticVersion());
        List<StoryboardPlanner.SceneGraphRef> sceneRefs = java.util.stream.IntStream.range(0, draft.scenes().size())
                .mapToObj(index -> new StoryboardPlanner.SceneGraphRef(draft.tenantId(), draft.projectId(),
                        "graph-test-" + index, "graph-test-v1"))
                .toList();
        StoryboardPlanner.TimelineRef timelineRef = new StoryboardPlanner.TimelineRef(draft.tenantId(),
                draft.projectId(), timeline.timelineId(), timeline.semanticVersionId());
        return planner.bind(actor, draft, draft.expectedProjectRevisionId(), planRef, sceneRefs, timelineRef);
    }

    private static ProjectTimelineEngine timelineEngine(Actor actor, String projectId, String revisionId,
                                                         List<TimelineSnapshot> timelines) {
        InMemoryProjectTimelineStore store = new InMemoryProjectTimelineStore();
        String parentRevisionId = "parent-" + revisionId;
        store.create(actor, "workspace-test", "Storyboard test", "create-" + revisionId,
                projectId, parentRevisionId);
        store.commit(actor, projectId, parentRevisionId, revisionId, timelines);
        return new ProjectTimelineEngine(store);
    }

    private static StoryboardPlanner.PlannedScene plannedScene(int index) {
        return new StoryboardPlanner.PlannedScene("planned-scene-" + index, index, "scene intent",
                story(index), story(20), List.of(new StoryboardPlanner.PlannedShot("planned-shot-" + index,
                0, "shot intent", story(index), story(1), List.of())));
    }

    private static StoryboardPlanner.AuthoredScene scene(String id, int order, long startSeconds,
                                                          List<StoryboardPlanner.ShotInput> shots) {
        return new StoryboardPlanner.AuthoredScene(id, order, "scene intent", story(startSeconds), story(20), shots);
    }

    private static List<StoryboardPlanner.AuthoredScene> authoredScenesWithShotCount(int count) {
        java.util.ArrayList<StoryboardPlanner.AuthoredScene> scenes = new java.util.ArrayList<>();
        int remaining = count;
        int sceneIndex = 0;
        while (remaining > 0) {
            int sceneShots = Math.min(remaining, StoryboardPlanner.MAX_SHOTS_PER_SCENE);
            int currentSceneIndex = sceneIndex;
            List<StoryboardPlanner.ShotInput> shots = java.util.stream.IntStream.range(0, sceneShots)
                    .mapToObj(index -> shot("total-shot-" + currentSceneIndex + "-" + index,
                            index, 0, List.of()))
                    .toList();
            scenes.add(scene("total-scene-" + sceneIndex, sceneIndex, 0, shots));
            remaining -= sceneShots;
            sceneIndex++;
        }
        return List.copyOf(scenes);
    }

    private static StoryboardPlanner.ShotInput shot(String id, int order, long startSeconds, List<SourceVersion> refs) {
        return new StoryboardPlanner.ShotInput(id, order, "shot intent", story(startSeconds), story(1), refs);
    }

    private static RationalTime story(long seconds) {
        return new RationalTime(seconds * 24, 24, 1, Clock.STORY);
    }

    private static final class CountingRights implements StoryboardPlanner.CurrentSourceRights {
        private final Map<SourceVersion, StoryboardPlanner.SourceDecision> decisions = new HashMap<>();
        private final AtomicInteger calls = new AtomicInteger();
        @Override public StoryboardPlanner.SourceDecision inspect(Actor actor, SourceVersion source, String purpose) {
            calls.incrementAndGet();
            return decisions.getOrDefault(source, StoryboardPlanner.SourceDecision.ELIGIBLE);
        }
        void decision(SourceVersion source, StoryboardPlanner.SourceDecision decision) { decisions.put(source, decision); }
        int calls() { return calls.get(); }
    }

    private static final class MutableAuthority implements StoryboardPlanner.ScenePlanAuthority {
        private String projectHead;
        private String planHead;
        private final Map<String, StoryboardPlanner.ScenePlan> saved = new HashMap<>();
        private MutableAuthority(String projectHead) { this.projectHead = projectHead; }

        @Override public StoryboardPlanner.SavedPlan append(Actor actor, StoryboardPlanner.ScenePlan plan,
                String expectedProjectHeadRevisionId, String expectedParentSemanticVersion, String requestId) {
            if (!projectHead.equals(expectedProjectHeadRevisionId)) {
                throw new StoryboardPlanner.ScenePlanConflictException("project head changed before append");
            }
            String key = plan.scenePlanId() + "/" + plan.semanticVersion();
            if (saved.containsKey(key)) throw new StoryboardPlanner.DuplicateScenePlanVersionException();
            if (!Objects.equals(planHead, expectedParentSemanticVersion)) {
                throw new StoryboardPlanner.ScenePlanConflictException("plan parent changed before append");
            }
            saved.put(key, plan);
            planHead = plan.semanticVersion();
            return new StoryboardPlanner.SavedPlan(plan, "receipt-" + requestId);
        }
    }
}
