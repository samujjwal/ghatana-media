package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddAuthoredText;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RemoveClip;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RegisteredCreditUse;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.Edit;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureClockMapping;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureInterval;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CompletedCaptureAttempt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.EncodedCaptureOutput;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTimebase;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextSegment;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RegisteredCreditSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.VideoProvenanceClass;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.VideoSourceProvenance;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaCanonicalRecorderRenderPlanResolverTest {
    private static final String TENANT = "tenant-recorder-plan";
    private static final String PRINCIPAL = "principal-recorder-plan";
    private static final Instant OBSERVED_AT = Instant.parse("2026-12-02T10:30:00Z");

    @Test
    void authoredCreditRequiresExactDirectSuccessorAndCurrentOwnerAtResolution() {
        try (Fixture fixture = fixture(false, true)) {
            var projects = fixture.projects();
            String projectId = fixture.revision().projectId();
            String timelineId = "timeline-main";
            var base = projects.editTimeline(TENANT, PRINCIPAL, projectId, timelineId, fixture.revision().revisionId(),
                    List.of(new RemoveClip("credit"), new AddAuthoredText(new AuthoredTextSegment(
                            "credit-edit", "credit-track", AuthoredTextKind.CREDITS, "text-v1", "en-US",
                            new RationalTime(5, 1, 1, Clock.STORY), new RationalTime(5, 1, 1, Clock.STORY),
                            "layout-v1", "type-v1", List.of("rights-v1")))));
            var legacy = clip("credit", "credit-track", "credit-main", "credit-version-1", 0, 150, 150, 150);
            var selectors = new RegisteredCreditSource(base.revisionId(), "sha256:" + "a".repeat(64),
                    "register-credit", "credit-receipt");
            var attachedClip = new Clip(legacy.clipId(), legacy.sceneId(), legacy.trackId(), legacy.source(),
                    legacy.sourceIn(), legacy.sourceOut(), legacy.storyStart(), legacy.storyDuration(), null, selectors);
            var version = new MediaArtifactVersionReference(attachedClip.source().artifactId(),
                    attachedClip.source().artifactVersionId());
            var registration = new MediaRecorderCreditRegistration.Request(TENANT, PRINCIPAL, "register-credit",
                    projects.workspaceId(TENANT, PRINCIPAL), projectId, base.revisionId(), timelineId,
                    base.timelines().getFirst().semanticVersionId(), "credit-candidate", "a".repeat(64), 32,
                    "origin", "layout-v1", "type-v1", new MediaArtifactVersionReference("font", "font-v1"),
                    "b".repeat(64), List.of(new MediaRecorderCreditRegistration.TextInput(
                            "credit-edit", "credit-track", "text-v1", "text-approval-v1")),
                    "test-purpose", List.of("rights-v1"), "consent", "retention", "policy", "INTERNAL",
                    OBSERVED_AT.plusSeconds(60));
            var artifactOwner = mock(MediaArtifactStore.class);
            var artifact = new MediaArtifact(TENANT, PRINCIPAL, version.artifactId(), version.versionId(),
                    "credit.png", "image/png", 32, registration.digest(), "object", "INTERNAL",
                    OBSERVED_AT, registration.artifactExpiresAt(), Map.of());
            var receipt = new MediaRecorderCreditRegistration.Receipt("credit-receipt", registration, version, OBSERVED_AT);
            when(artifactOwner.findRecorderCreditRegistration(eq(registration), any())).thenAnswer(invocation -> {
                MediaRecorderCreditRegistration.Authority current = invocation.getArgument(1);
                return current.permits(registration, OBSERVED_AT) ? Optional.of(receipt) : Optional.empty();
            });
            when(artifactOwner.artifact(TENANT, version)).thenReturn(Optional.of(artifact));
            var attachAuthority = MediaCanonicalRecorderRenderPlanResolver.registeredCreditAuthority(
                    artifactOwner, registration, (use, actor, exact, now) -> use == RegisteredCreditUse.ATTACH);
            var renderAuthority = MediaCanonicalRecorderRenderPlanResolver.registeredCreditAuthority(
                    artifactOwner, registration, (use, actor, exact, now) -> use == RegisteredCreditUse.RENDER);
            assertThatThrownBy(() -> projects.editTimeline(TENANT, PRINCIPAL, projectId, timelineId, base.revisionId(),
                    List.of(new PutClip(attachedClip)))).hasMessageContaining("exact authored base and owner");
            assertThatThrownBy(() -> projects.attachRegisteredCredit(TENANT, PRINCIPAL, projectId, timelineId,
                    base.revisionId(), attachedClip, "attach-credit", renderAuthority))
                    .hasMessageContaining("authority");
            var attached = projects.attachRegisteredCredit(TENANT, PRINCIPAL, projectId, timelineId,
                    base.revisionId(), attachedClip, "attach-credit", attachAuthority);
            var requested = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, projectId, attached.revisionId());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwner(requested,
                    fixture.authenticated(), projects)).hasMessageContaining("successor provenance");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRegisteredCredit(requested,
                    fixture.authenticated(), projects, attachAuthority)).hasMessageContaining("current authority");
            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRegisteredCredit(requested,
                    fixture.authenticated(), projects, renderAuthority);
            assertThat(resolved.workspaceId()).isEqualTo(projects.workspaceId(TENANT, PRINCIPAL));
            var render = MediaCanonicalRecorderRenderPlanResolver.resolve(
                    validRequest(resolved, fixture.authenticated(), "render-attached-credit"),
                    fixture.authenticated(), projects, OBSERVED_AT, renderAuthority);
            assertThat(render.workspaceId()).isEqualTo(resolved.workspaceId());
            assertThat(render.rendererRequest().creditSlate().sourceVersion().versionId())
                    .isEqualTo(version.versionId());
            assertThat(render.rendererRequest().creditSlate().storyStart()).isEqualTo(new RationalTime(5, 1, 1, Clock.STORY));
            when(artifactOwner.artifact(TENANT, version)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRegisteredCredit(requested,
                    fixture.authenticated(), projects, renderAuthority)).hasMessageContaining("current authority");
            assertThat(object(resolved.plan().canonicalMaterial().get("registeredCreditBinding")))
                    .containsEntry("registrationReceiptRef", "credit-receipt")
                    .containsEntry("artifactVersionId", "credit-version-1");
            var next = projects.editTimeline(TENANT, PRINCIPAL, projectId, timelineId, attached.revisionId(),
                    List.of(new AddScene(new Scene("later-scene", 1))));
            var later = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, projectId, next.revisionId());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRegisteredCredit(later,
                    fixture.authenticated(), projects, (use, actor, revision, timeline, clip) -> true))
                    .hasMessageContaining("successor provenance");
        }
    }

    @Test
    void hostRecorderPortsPreserveTheLegacyRegularVideoPlan() {
        try (Fixture fixture = fixture(false, true)) {
            var actor = fixture.authenticated();
            var legacy = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef(fixture), actor, fixture.projects());
            var request = validRequest(legacy, actor, "render-legacy-with-owner-ports");
            var owned = MediaCanonicalRecorderRenderPlanResolver.resolveWithRecorderSourceOwners(
                    request, actor, fixture.projects(), OBSERVED_AT,
                    (attempt, receipt, artifact, reader, purpose) -> {
                        throw new AssertionError("a legacy VIDEO must not use the capture owner");
                    }, (use, reader, revision, timeline, clip) -> {
                        throw new AssertionError("a legacy CREDIT source must not use the authored-credit owner");
                    }, mock(MediaRecorderFileNarrationAuthority.class));
            assertThat(owned.planVersion()).isEqualTo(legacy.planVersion());
            assertThat(owned.plan().canonicalMaterial()).isEqualTo(legacy.plan().canonicalMaterial());
        }
    }

    @Test
    void strictCapturePlanRequiresCommittedProvenanceAndAnExactCurrentlyReadableReceipt() {
        try (Fixture fixture = fixture(false, true)) {
            var legacy = revisionRef(fixture);
            var projects = fixture.projects();
            var reader = fixture.authenticated();
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithVideoProvenance(
                    legacy, reader, projects, "render-purpose", (key, ref, artifact, actor, purpose) -> Optional.empty()))
                    .hasMessageContaining("VIDEO provenance is unresolved");
            var attempt = new CaptureAttemptIdentity(TENANT, "capture-run", "capture-source", "attempt");
            var capture = new VideoSourceProvenance(VideoProvenanceClass.RECORDER_CAPTURE, attempt, "capture-receipt");
            var other = new VideoSourceProvenance(VideoProvenanceClass.OTHER_REGISTERED_VIDEO, null, null);
            var edits = fixture.revision().timelines().getFirst().graph().clips().stream()
                    .filter(clip -> clip.trackId().equals("video-track"))
                    .map(clip -> (Edit) new PutClip(new Clip(clip.clipId(), clip.sceneId(), clip.trackId(), clip.source(),
                            clip.sourceIn(), clip.sourceOut(), clip.storyStart(), clip.storyDuration(),
                            clip.clipId().equals("video-early") ? capture : other)))
                    .toList();
            var revision = projects.editTimeline(TENANT, PRINCIPAL, legacy.projectId(), "timeline-main", legacy.revisionId(), edits);
            var exact = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, revision.projectId(), revision.revisionId());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwner(exact, reader, projects))
                    .hasMessageContaining("legacy render binding");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithVideoProvenance(
                    exact, reader, projects, "render-purpose", (key, ref, artifact, actor, purpose) -> Optional.empty()))
                    .hasMessageContaining("exact current capture receipt");

            var artifact = new MediaArtifactVersionReference("capture-main", "capture-version-1");
            var rate = new MediaTimebase(30, 1);
            var interval = new CaptureInterval(0, 150);
            var clock = new CaptureClockMapping("capture-clock", rate, 0, interval, rate, 0, interval, List.of(), "none", "exact");
            var output = new EncodedCaptureOutput("encoder", "1", "mp4", "h264", 20, "a".repeat(64), clock);
            var completed = new CompletedCaptureAttempt(attempt, "producer", "capture-session", "fence", "adapter",
                    "source-version", "capture-purpose", List.of("source-rights"), output);
            var registration = new UploadReceiptIdentity("upload", "upload-key", "sha256:" + "b".repeat(64));
            var receipt = new CaptureFinalizationReceipt("capture-receipt", completed, artifact, registration);
            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithVideoProvenance(
                    exact, reader, projects, "render-purpose", (key, ref, version, actor, purpose) -> {
                        assertThat(key).isEqualTo(attempt);
                        assertThat(ref).isEqualTo(receipt.receiptRef());
                        assertThat(version).isEqualTo(artifact);
                        assertThat(actor).isEqualTo(reader);
                        assertThat(purpose).isEqualTo("render-purpose");
                        return Optional.of(receipt);
                    });
            assertThat(resolved.plan().canonicalMaterial()).containsEntry("videoProducerBindings", List.of(
                    Map.of("clipId", "video-early", "provenanceClass", "RECORDER_CAPTURE",
                            "captureReceiptRef", receipt.receiptRef(), "exactArtifactVersionRef", artifact.canonicalRef()),
                    Map.of("clipId", "video-late", "provenanceClass", "OTHER_REGISTERED_VIDEO")));
            var substituted = new CaptureFinalizationReceipt("capture-receipt", completed,
                    new MediaArtifactVersionReference(artifact.artifactId(), "other-version"), registration);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithVideoProvenance(
                    exact, reader, projects, "render-purpose", (key, ref, version, actor, purpose) -> Optional.of(substituted)))
                    .hasMessageContaining("exact current capture receipt");
        }
    }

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

            Map<String, Object> wrongOuterTypedInputs = mutableObject(valid.canonicalRequest());
            wrongOuterTypedInputs.put("typedInputs", owner.typedInputs());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolve(
                    new MediaCanonicalJobSubmitRequest(wrongOuterTypedInputs),
                    fixture.authenticated(), fixture.projects(), OBSERVED_AT))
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
    void resolvesJ18OwnerProfileCompositionAndExactRationalTimeline() {
        try (Fixture fixture = j18Fixture()) {
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects(),
                    MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID);
            var withFileOwner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfileWithNarration(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects(),
                    MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID, "purpose-render",
                    mock(MediaRecorderFileNarrationAuthority.class));
            assertThat(withFileOwner.plan().canonicalMaterial()).isEqualTo(owner.plan().canonicalMaterial());

            assertThat(owner.profile().version().profileRef())
                    .isEqualTo(MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID);
            assertThat(owner.profile().version().profileVersion()).isEqualTo("1");
            assertThat(owner.profile().version().configurationDigest()).matches("sha256:[a-f0-9]{64}");
            assertThat(owner.profile().output()).containsKey("companionArtifactPolicy")
                    .containsEntry("artifactRegistrationPolicy",
                            MediaCanonicalRecorderRenderPlanResolver.developmentArtifactRegistrationPolicy())
                    .doesNotContainKey("resultPolicyRef");
            assertThat(object(owner.plan().canonicalMaterial().get("outputSlotAndPolicy")))
                    .containsKey("companionArtifactPolicy")
                    .containsEntry("companionArtifactPolicyRef",
                            owner.profile().output().get("companionArtifactPolicyRef"));
            assertThat(owner.plan().creditSlate()).isNull();
            assertThat(owner.plan().finalDurationFrames()).isEqualTo(250);
            assertThat(owner.plan().orderedRoleSources().stream().map(
                    MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource::role).toList())
                    .contains(MediaCanonicalRecorderRenderPlanResolver.SourceRole.GRAPHIC);
            assertThat(owner.requiredCompanionArtifacts()).hasSize(1);
            assertThat(owner.plan().canonicalMaterial()).doesNotContainKey("registeredCreditBinding");

            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(
                    validRequest(owner, fixture.authenticated(), "render-j18-profile"),
                    fixture.authenticated(), fixture.projects(), OBSERVED_AT);
            var renderer = resolved.rendererRequest();
            assertThat(renderer.frameRateNumerator()).isEqualTo(25);
            assertThat(renderer.frameRateDenominator()).isEqualTo(1);
            assertThat(renderer.compositionSpec()).isEqualTo(new MediaDevCompositePlan.Spec(
                    640, 360, 25, MediaDevCompositePlan.GapPolicy.REFUSE, MediaDevCompositePlan.CaptionMode.BOTH,
                    new MediaDevCompositePlan.Color(0.05, 1.0, 1.0),
                    List.of(new MediaDevCompositePlan.Overlay("ov-1", 20, 100, 1.0)),
                    List.of(new MediaDevCompositePlan.Gain("aud-nar", 0.0),
                            new MediaDevCompositePlan.Gain("aud-mus", -12.0)),
                    MediaDevCompositePlan.AudioPeakPolicy.LIMIT, -1.0));
            assertThat(renderer.creditSlate()).isNull();
            assertThat(renderer.orderedSourceClips().stream().filter(source ->
                    source.role() == MediaCanonicalRecorderRenderPlanResolver.SourceRole.GRAPHIC)
                    .map(MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource::storyStart).toList())
                    .containsExactly(new RationalTime(100, 50, 1, Clock.STORY));
        }
    }

    @Test
    void rejectsJ18MissingDuplicateUnknownControlsStaleRevisionAndOffGridRationals() {
        try (Fixture fixture = j18Fixture()) {
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects(),
                    MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID);
            List<MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource> sources = owner.plan().orderedRoleSources();
            var narrationGain = new MediaDevCompositePlan.Gain("aud-nar", 0.0);
            var musicGain = new MediaDevCompositePlan.Gain("aud-mus", -12.0);
            var graphic = new MediaDevCompositePlan.Overlay("ov-1", 20, 100, 1.0);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain), List.of(graphic), sources)).hasMessageContaining("missing");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain, narrationGain, musicGain), List.of(graphic), sources))
                    .hasMessageContaining("duplicate");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain, musicGain, new MediaDevCompositePlan.Gain("unknown-audio", 0.0)),
                    List.of(graphic), sources)).hasMessageContaining("unknown");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain, musicGain), List.of(), sources)).hasMessageContaining("missing");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain, musicGain), List.of(graphic, graphic), sources))
                    .hasMessageContaining("duplicate");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateJ18CompositionControls(
                    List.of(narrationGain, musicGain), List.of(new MediaDevCompositePlan.Overlay(
                            "unknown-graphic", 20, 100, 1.0)), sources)).hasMessageContaining("unknown");

            var stale = fixture.projects().editTimeline(TENANT, PRINCIPAL, fixture.revision().projectId(),
                    "timeline-main", fixture.revision().revisionId(), List.of(new AddScene(new Scene("later", 1))));
            assertThat(stale.revisionId()).isNotEqualTo(fixture.revision().revisionId());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    revisionRef(fixture), fixture.authenticated(), fixture.projects(),
                    MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID))
                    .hasMessageContaining("current committed project revision");
        }

        try (Fixture fixture = j18Fixture()) {
            Clip alignedOtherDenominator = clipWithRationals("ov-1", "overlay-track", "graphic", "graphic-v1",
                    new RationalTime(0, 25, 1, Clock.SOURCE_PRESENTATION),
                    new RationalTime(100, 25, 1, Clock.SOURCE_PRESENTATION),
                    new RationalTime(1, 50, 1, Clock.STORY),
                    new RationalTime(100, 25, 1, Clock.STORY));
            fixture.projects().editTimeline(TENANT, PRINCIPAL, fixture.revision().projectId(), "timeline-main",
                    fixture.revision().revisionId(), List.of(new PutClip(alignedOtherDenominator)));
            var current = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                    TENANT, fixture.revision().projectId(), fixture.projects().project(TENANT, PRINCIPAL,
                            fixture.revision().projectId()).headRevisionId());
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    current, fixture.authenticated(), fixture.projects(),
                    MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID))
                    .hasMessageContaining("not exactly representable at CFR 25");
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
        return validRequest(owner, authenticated, requestId, "purpose-render");
    }

    static MediaCanonicalJobSubmitRequest validRequest(
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner,
            AuthenticatedPrincipal authenticated, String requestId, String purposeRef) {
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
        canonical.put("purposeRef", purposeRef);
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
        return new MediaCanonicalJobSubmitRequest(canonical);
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
        canonical.put("typedInputs", List.of());
        canonical.put("profile", owner.expectedProfileValue());
        canonical.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        canonical.put("deadline", Map.of("maximumDurationMs", 60_000));
        canonical.put("resourceBudget", Map.of(
                "maximumInputBytes", 268_435_456L,
                "maximumOutputBytes", 32L << 20,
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

    private static Fixture j18Fixture() {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        String workspace = projects.workspaceId(TENANT, PRINCIPAL);
        var created = projects.createProject(TENANT, PRINCIPAL, workspace, "J18 multitrack", "j18-project-create");
        var timeline = projects.createTimeline(TENANT, PRINCIPAL, created.project().projectId(),
                created.initialRevision().revisionId(), "timeline-main");
        var sourceZero = new RationalTime(0, 25, 1, Clock.SOURCE_PRESENTATION);
        var sourceTen = new RationalTime(250, 25, 1, Clock.SOURCE_PRESENTATION);
        var revision = projects.editTimeline(TENANT, PRINCIPAL, created.project().projectId(), "timeline-main",
                timeline.revisionId(), List.of(
                        new AddScene(new Scene("scene-main", 0)),
                        new AddTrack(new Track("video-track", "scene-main", TrackKind.VIDEO, 0)),
                        new AddTrack(new Track("narration-track", "scene-main", TrackKind.AUDIO, 1)),
                        new AddTrack(new Track("music-track", "scene-main", TrackKind.AUDIO, 2)),
                        new AddTrack(new Track("caption-track", "scene-main", TrackKind.CAPTION, 3)),
                        new AddTrack(new Track("overlay-track", "scene-main", TrackKind.OVERLAY, 4)),
                        new PutClip(clipWithRationals("video-main", "video-track", "video", "video-v1",
                                sourceZero, sourceTen, new RationalTime(0, 25, 1, Clock.STORY),
                                new RationalTime(250, 25, 1, Clock.STORY))),
                        new PutClip(clipWithRationals("aud-nar", "narration-track", "narration", "nar-v1",
                                sourceZero, sourceTen, new RationalTime(0, 25, 1, Clock.STORY),
                                new RationalTime(250, 25, 1, Clock.STORY))),
                        new PutClip(clipWithRationals("aud-mus", "music-track", "music", "music-v1",
                                sourceZero, sourceTen, new RationalTime(0, 25, 1, Clock.STORY),
                                new RationalTime(250, 25, 1, Clock.STORY))),
                        new PutClip(clipWithRationals("caption-1", "caption-track", "caption", "caption-v1",
                                sourceZero, new RationalTime(50, 25, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(50, 50, 1, Clock.STORY),
                                new RationalTime(100, 50, 1, Clock.STORY))),
                        new PutClip(clipWithRationals("ov-1", "overlay-track", "graphic", "graphic-v1",
                                sourceZero, new RationalTime(100, 25, 1, Clock.SOURCE_PRESENTATION),
                                new RationalTime(100, 50, 1, Clock.STORY),
                                new RationalTime(200, 50, 1, Clock.STORY)))));
        return new Fixture(projects, revision, new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH));
    }

    private static Clip clipWithRationals(String clipId, String trackId, String artifactId, String versionId,
            RationalTime sourceIn, RationalTime sourceOut, RationalTime storyStart, RationalTime storyDuration) {
        return new Clip(clipId, "scene-main", trackId, new SourceVersion(artifactId, versionId),
                sourceIn, sourceOut, storyStart, storyDuration);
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
