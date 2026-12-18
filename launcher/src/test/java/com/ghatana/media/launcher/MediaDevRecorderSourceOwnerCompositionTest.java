package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevRecorderSourceOwnerProvider.CaptionSourceUse;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.internal.MediaCaptureFinalReceiptReader;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Approval;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Record;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Revocation;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Store;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MediaDevRecorderSourceOwnerCompositionTest {
    private static final AtomicInteger LOADED_PORTS = new AtomicInteger();
    private static final CaptionSourceUse EXACT_CAPTION_USE = new CaptionSourceUse(
            "project", "revision", "timeline", "semantic-version", "clip", "recorder-render-purpose");
    private static final MediaDevRecorderSourceOwnerProvider.CaptureReceipts NO_CAPTURE =
            (attempt, receipt, artifact, principal, purpose) -> Optional.empty();
    private static final MediaCaptureFinalReceiptReader READY_CAPTURE_READER = new MediaCaptureFinalReceiptReader() {
        @Override public Optional<CaptureFinalizationReceipt> findFinalReceipt(CaptureAttemptIdentity attempt,
                String receiptRef, MediaArtifactVersionReference artifact, AuthenticatedPrincipal reader,
                String purposeRef, CurrentReaderRights currentRights) { return Optional.empty(); }
        @Override public boolean ready() { return true; }
        @Override public void close() { }
    };

    @Test
    void installedCompositionRequiresOneReadyProviderAndCurrentRuntimePolicy(@TempDir Path root) throws Exception {
        var currentPolicy = new AtomicBoolean(false);
        var authority = mock(Authority.class);
        when(authority.ready()).thenAnswer(invocation -> currentPolicy.get());
        LOADED_PORTS.set(0);
        try (var projects = new MediaDevProjectTimelineRuntime(new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
             var runtime = runtime(root, authority)) {
            Map<String, String> environment = Map.of(
                    MediaDevProjectRenderRuntime.FFMPEG_ENV, root.resolve("fixture-ffmpeg").toString(),
                    MediaDevProjectRenderRuntime.FFPROBE_ENV, root.resolve("fixture-ffprobe").toString(),
                    MediaDevCompositeRenderRuntime.TEMP_ROOT_ENV, root.toString());

            var policyUnavailable = compose(root.resolve("policy-unavailable"), runtime, projects, environment, Ready.class);
            assertThat(LOADED_PORTS.get()).isZero();
            assertUnbound(policyUnavailable);

            currentPolicy.set(true);
            assertUnbound(compose(root.resolve("absent"), runtime, projects, environment));
            assertUnbound(compose(root.resolve("unavailable"), runtime, projects, environment, Unavailable.class));
            assertUnbound(compose(root.resolve("multiple"), runtime, projects, environment, Ready.class, Unavailable.class));
            assertThat(LOADED_PORTS.get()).isZero();

            var installed = compose(root.resolve("installed"), runtime, projects, environment, Ready.class);
            assertThat(LOADED_PORTS.get()).isOne();
            assertThatThrownBy(() -> installed.bindRecorderSourceOwners(NO_CAPTURE::find, null, null, null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("bound once");
            var reader = new AuthenticatedPrincipal("tenant", "principal", Instant.now(), AssuranceSource.DEV_ISSUED);
            var caption = mock(MediaArtifact.class);
            when(caption.metadata()).thenReturn(Map.of("recorderCaption", true));
            when(caption.artifactId()).thenReturn("registered-caption");
            installed.requireRecorderCaptionBinding(reader, EXACT_CAPTION_USE, "tenant", "principal", caption);
            var foreignRevision = new CaptionSourceUse("project", "different-revision", "timeline",
                    "semantic-version", "clip", "recorder-render-purpose");
            assertThatThrownBy(() -> installed.requireRecorderCaptionBinding(
                    reader, foreignRevision, "tenant", "principal", caption))
                    .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class);

        }
    }

    @Test
    void productionOwnerAdapterKeepsFileNarrationDeniedWithoutCurrentOwnerReadAndClosesCaptureReaderOnce(
            @TempDir Path root) {
        var authority = mock(Authority.class);
        when(authority.ready()).thenReturn(true);
        var closed = new AtomicBoolean();
        MediaCaptureFinalReceiptReader capture = new MediaCaptureFinalReceiptReader() {
            @Override public Optional<CaptureFinalizationReceipt> findFinalReceipt(CaptureAttemptIdentity attempt,
                    String receiptRef, MediaArtifactVersionReference artifact, AuthenticatedPrincipal reader,
                    String purposeRef, CurrentReaderRights currentRights) { return Optional.empty(); }
            @Override public boolean ready() { return true; }
            @Override public void close() { closed.set(true); }
        };
        try (var projects = new MediaDevProjectTimelineRuntime(new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
             var runtime = runtime(root, authority)) {
            var provider = new MediaRuntimeRecorderSourceOwnerProvider(runtime, projects, null,
                    () -> "ffmpeg version 8.1.2", capture);
            assertThat(provider.ready()).isTrue();
            var reader = new AuthenticatedPrincipal("tenant", "principal", Instant.now(), AssuranceSource.DEV_ISSUED);
            assertThat(provider.ports().narration().permits(reader, "workspace", "project", "revision", "timeline-version",
                    "recorder-render-purpose", null, null, null, Instant.now())).isFalse();
            provider.close();
            provider.close();
            assertThat(closed).isTrue();
        }
    }

    @Test
    void fileNarrationUsesCurrentExactOwnerReadbackAndFailsClosedForNonCurrentOutcomes(@TempDir Path root)
            throws Exception {
        var fixture = narrationFixture(root);
        var expected = approvalTuple(fixture);
        try (fixture; var loader = approvalLoader(root, FixtureApprovalReader.class)) {
            CurrentApprovalFixture.expected = expected;
            CurrentApprovalFixture.outcome = ApprovalOutcome.CURRENT;
            CurrentApprovalFixture.ready = true;
            CurrentApprovalFixture.calls.set(0);
            CurrentApprovalFixture.closed.set(0);
            Thread caller = Thread.currentThread();
            ClassLoader original = caller.getContextClassLoader();
            try {
                caller.setContextClassLoader(loader);
                var provider = new MediaRuntimeRecorderSourceOwnerProvider(fixture.runtime(), fixture.projects(), null,
                        () -> "ffmpeg version 8.1.2", READY_CAPTURE_READER);
                try (provider) {
                    var narration = provider.ports(admittedVoiceRights(fixture)).narration();
                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isTrue();
                    assertThat(CurrentApprovalFixture.calls).hasValue(1);

                    var wrongRightsRef = provider.ports(admittedVoiceRights(fixture, "different-voice-rights-ref"))
                            .narration();
                    assertThat(wrongRightsRef.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isFalse();
                    assertThat(CurrentApprovalFixture.calls).hasValue(1);

                    CurrentApprovalFixture.ready = false;
                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isFalse();
                    assertThat(CurrentApprovalFixture.calls).hasValue(1);
                    CurrentApprovalFixture.ready = true;

                    for (ApprovalOutcome outcome : List.of(ApprovalOutcome.MISSING, ApprovalOutcome.STALE,
                            ApprovalOutcome.REVOKED, ApprovalOutcome.UNKNOWN)) {
                        CurrentApprovalFixture.outcome = outcome;
                        assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                                fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                                fixture.audio(), Instant.now())).as(outcome.name()).isFalse();
                    }
                    CurrentApprovalFixture.outcome = ApprovalOutcome.CURRENT;
                    CurrentApprovalFixture.expected = new ApprovalTuple(fixture.actor(), approvalTuple(fixture).workspaceId(),
                            fixture.projectId(), "different-revision", fixture.timelineVersion(), fixture.purpose(),
                            fixture.clip(), fixture.script(), fixture.audio());
                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isFalse();
                    CurrentApprovalFixture.expected = expected;
                    CurrentApprovalFixture.throwOnRead = true;
                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isFalse();
                    CurrentApprovalFixture.throwOnRead = false;

                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), fixture.audio().expiresAt())).isFalse();
                    assertThat(narration.permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(), "unknown-revision",
                            fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(),
                            fixture.audio(), Instant.now())).isFalse();
                }
            } finally {
                caller.setContextClassLoader(original);
            }
        }
        assertThat(CurrentApprovalFixture.closed).hasValue(1);
    }

    @Test
    void absentOrMultipleNarrationReadersAndRevokedSourceRightsDeny(@TempDir Path root) throws Exception {
        var fixture = narrationFixture(root);
        try (fixture) {
            CurrentApprovalFixture.ready = true;
            CurrentApprovalFixture.throwOnRead = false;
            try (var loader = approvalLoaderWithoutProviders(root.resolve("absent"))) {
                Thread caller = Thread.currentThread();
                ClassLoader original = caller.getContextClassLoader();
                try {
                    caller.setContextClassLoader(loader);
                    var noReader = new MediaRuntimeRecorderSourceOwnerProvider(fixture.runtime(), fixture.projects(),
                            null, () -> "ffmpeg version 8.1.2", READY_CAPTURE_READER);
                    try (noReader) {
                        assertThat(noReader.ports(admittedVoiceRights(fixture)).narration().permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(),
                                fixture.revisionId(), fixture.timelineVersion(), fixture.purpose(), fixture.clip(),
                                fixture.script(), fixture.audio(), Instant.now())).isFalse();
                    }
                } finally {
                    caller.setContextClassLoader(original);
                }
            }

            CurrentApprovalFixture.calls.set(0);
            CurrentApprovalFixture.closed.set(0);
            try (var loader = approvalLoader(root.resolve("multiple"), FixtureApprovalReader.class,
                    SecondaryFixtureApprovalReader.class)) {
                Thread caller = Thread.currentThread();
                ClassLoader original = caller.getContextClassLoader();
                try {
                    caller.setContextClassLoader(loader);
                    var ambiguous = new MediaRuntimeRecorderSourceOwnerProvider(fixture.runtime(), fixture.projects(),
                            null, () -> "ffmpeg version 8.1.2", READY_CAPTURE_READER);
                    try (ambiguous) {
                        assertThat(ambiguous.ports(admittedVoiceRights(fixture)).narration().permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(),
                                fixture.revisionId(), fixture.timelineVersion(), fixture.purpose(), fixture.clip(),
                                fixture.script(), fixture.audio(), Instant.now())).isFalse();
                    }
                } finally {
                    caller.setContextClassLoader(original);
                }
            }
            assertThat(CurrentApprovalFixture.calls).hasValue(0);
            assertThat(CurrentApprovalFixture.closed).hasValue(2);

            CurrentApprovalFixture.expected = approvalTuple(fixture);
            CurrentApprovalFixture.outcome = ApprovalOutcome.CURRENT;
            CurrentApprovalFixture.throwOnRead = false;
            try (var loader = approvalLoader(root.resolve("revoked"), FixtureApprovalReader.class)) {
                Thread caller = Thread.currentThread();
                ClassLoader original = caller.getContextClassLoader();
                try {
                    caller.setContextClassLoader(loader);
                    var provider = new MediaRuntimeRecorderSourceOwnerProvider(fixture.runtime(), fixture.projects(),
                            null, () -> "ffmpeg version 8.1.2", READY_CAPTURE_READER);
                    try (provider) {
                        fixture.rights().revokeSource(MediaArtifactVersionReference.from(fixture.audio()));
                        assertThat(provider.ports(admittedVoiceRights(fixture)).narration().permits(fixture.actor(), approvalTuple(fixture).workspaceId(), fixture.projectId(),
                                fixture.revisionId(), fixture.timelineVersion(), fixture.purpose(), fixture.clip(),
                                fixture.script(), fixture.audio(), Instant.now())).isFalse();
                    }
                } finally {
                    caller.setContextClassLoader(original);
                }
            }
            assertThat(CurrentApprovalFixture.calls).hasValue(0);
        }
    }

    @Test
    void fileNarrationUsesProcessingPurposeAndRejectsWrongPurposeOrOwner(@TempDir Path root) throws Exception {
        try (var fixture = narrationFixture(root)) {
            var actor = fixture.actor();
            var projects = fixture.projects();
            var workspace = projects.workspaceId(actor.tenantId(), actor.principalId());
            var revision = projects.revision(actor.tenantId(), actor.principalId(), fixture.projectId(), fixture.revisionId());
            var timeline = revision.timelines().getFirst();
            var authority = mock(MediaRecorderFileNarrationAuthority.class);
            when(authority.permits(actor, workspace, fixture.projectId(), fixture.revisionId(), fixture.timelineVersion(),
                    fixture.purpose(), fixture.clip())).thenReturn(true);
            assertThat(MediaCanonicalRecorderRenderPlanResolver.registeredNarrationBindings(actor, workspace, revision,
                    timeline, fixture.purpose(), authority, false)).hasSize(1);
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.registeredNarrationBindings(actor,
                    workspace, revision, timeline, "purpose-render", authority, false))
                    .hasMessageContaining("FILE narration performance authority");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.registeredNarrationBindings(actor,
                    "foreign-workspace", revision, timeline, fixture.purpose(), authority, false))
                    .hasMessageContaining("FILE narration performance authority");
            assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.registeredNarrationBindings(actor,
                    workspace, revision, timeline, fixture.purpose(), null, false))
                    .hasMessageContaining("FILE narration performance authority");
        }
    }

    @Test
    void currentUseRequiresTheSameUnrevokedApprovalAfterConsentLookup(@TempDir Path root) throws Exception {
        try (var fixture = narrationFixture(root)) {
            var actor = fixture.actor();
            var selection = fixture.clip().fileNarrationSource();
            Instant now = Instant.now();
            var approval = new Approval(actor.tenantId(), selection.performanceApprovalRef(),
                    approvalTuple(fixture).workspaceId(), fixture.projectId(), fixture.revisionId(),
                    fixture.timelineVersion(), fixture.clip().clipId(), selection.narrationId(),
                    fixture.script().artifactId(), fixture.script().versionId(), fixture.script().sha256(),
                    fixture.audio().artifactId(), fixture.audio().versionId(), fixture.audio().sha256(),
                    selection.locale(), fixture.purpose(), selection.voiceRightsRef(), selection.timeMapRef(),
                    actor.principalId(), now, now.plusSeconds(30));
            var original = new Record(approval, null);
            var revoked = new Record(approval, new Revocation(actor.principalId(), now, "withdrawn"));
            var store = mock(Store.class);
            when(store.ready()).thenReturn(true);
            when(store.find(actor.tenantId(), approval.performanceApprovalRef())).thenReturn(Optional.of(original));
            var rights = mock(MediaDevRightsRuntime.class);
            when(rights.resolver()).thenReturn(admittedVoiceRights(fixture));
            try (var approvals = new MediaDevFileNarrationApprovalRuntime(fixture.runtime(), fixture.projects(), rights,
                    store, java.time.Clock.systemUTC(), "ffmpeg version 8.1.2")) {
                assertThat(approvals.currentlyAdmitted(actor, original)).isTrue();
                assertThatThrownBy(() -> approvals.revoke(actor, approval.performanceApprovalRef(), "withdrawn"))
                        .isInstanceOf(IllegalStateException.class);
                when(store.find(actor.tenantId(), approval.performanceApprovalRef())).thenReturn(Optional.of(revoked));
                assertThat(approvals.currentlyAdmitted(actor, original)).isFalse();
                when(store.find(actor.tenantId(), "wrong-reference")).thenReturn(Optional.of(original));
                assertThatThrownBy(() -> approvals.find(actor, "wrong-reference"))
                        .isInstanceOf(MediaDevFileNarrationApprovalRuntime.RefusedException.class);
            }
        }
    }

    private static NarrationFixture narrationFixture(Path root) throws Exception {
        var actor = new AuthenticatedPrincipal("tenant-narration", "principal-narration", Instant.now(),
                AssuranceSource.DEV_ISSUED);
        var artifacts = new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts"));
        MediaArtifact script = register(artifacts, actor, "approved-script.json", "application/json",
                "{\"script\":\"fixture\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MediaArtifact audio = register(artifacts, actor, "approved-audio.wav", "audio/wav",
                new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'});
        String purpose = "media.recording.render";
        var narration = new FileNarrationSource("fixture-narration", MediaArtifactVersionReference.from(script),
                "en-US", purpose, audio.sha256(), "fixture-performance-approval", "fixture-voice-rights",
                "fixture-time-map");
        var clip = new Clip("narration-clip", "scene", "narration-track",
                new SourceVersion(audio.artifactId(), audio.versionId()),
                new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY),
                null, null, narration);
        var rights = new MediaRecorderHostRightsFixture(artifacts, actor, List.of(
                new RenderSourceArtifactVersionRef(actor.tenantId(), script.artifactId(), script.versionId()),
                new RenderSourceArtifactVersionRef(actor.tenantId(), audio.artifactId(), audio.versionId())));
        var projects = new MediaDevProjectTimelineRuntime(new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        var created = projects.createProject(actor.tenantId(), actor.principalId(),
                projects.workspaceId(actor.tenantId(), actor.principalId()), "Narration fixture", "narration-project");
        String projectId = created.project().projectId();
        var timelineRevision = projects.createTimeline(actor.tenantId(), actor.principalId(), projectId,
                created.initialRevision().revisionId(), "narration-timeline");
        var committed = projects.editTimeline(actor.tenantId(), actor.principalId(), projectId,
                "narration-timeline", timelineRevision.revisionId(), List.of(
                        new AddScene(new Scene("scene", 0)),
                        new AddTrack(new Track("narration-track", "scene", TrackKind.AUDIO, 0)),
                        new PutClip(clip)), "narration-clip-edit");
        String timelineVersion = committed.timelines().getFirst().semanticVersionId();
        var runtime = runtime(root.resolve("runtime"), rights, artifacts);
        return new NarrationFixture(actor, projectId, committed.revisionId(), timelineVersion, purpose, clip,
                script, audio, rights, projects, runtime);
    }

    private static RightsConsentResolver admittedVoiceRights(NarrationFixture fixture) {
        return admittedVoiceRights(fixture, fixture.clip().fileNarrationSource().voiceRightsRef());
    }

    private static RightsConsentResolver admittedVoiceRights(NarrationFixture fixture, String rightsRef) {
        return new RightsConsentResolver() {
            @Override public String resolverId() { return "file-narration-test-rights"; }
            @Override public boolean ready() { return true; }
            @Override public Resolution resolve(ResolutionRequest request) {
                if (request.tenantId().equals(fixture.actor().tenantId())
                        && request.artifactId().equals(fixture.audio().artifactId())
                        && request.artifactVersion().equals(fixture.audio().versionId())
                        && request.contentSha256().equals(fixture.audio().sha256())
                        && request.purpose().equals(fixture.purpose())
                        && request.scope() == Scope.VOICE_OR_LIKENESS_USE) {
                    return new Resolution(Verdict.ADMITTED, java.util.Set.of(), List.of(rightsRef), resolverId());
                }
                return new Resolution(Verdict.DENIED, java.util.Set.of(), List.of(), resolverId());
            }
        };
    }

    private static MediaArtifact register(MediaArtifactStore artifacts, AuthenticatedPrincipal actor, String name,
            String contentType, byte[] bytes) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var upload = new UploadRequest(actor.tenantId(), actor.principalId(), name, contentType, bytes.length,
                digest, "INTERNAL", Duration.ofHours(1), Map.of());
        var session = artifacts.begin(upload, "fixture-narration-" + name);
        artifacts.append(actor.tenantId(), actor.principalId(), session.uploadId(), 0, bytes);
        return artifacts.complete(actor.tenantId(), actor.principalId(), session.uploadId());
    }

    private static URLClassLoader approvalLoader(Path root, Class<?>... providers) throws Exception {
        Files.createDirectories(root.resolve("META-INF/services"));
        String service = "META-INF/services/" + MediaRecorderFileNarrationApprovalReader.class.getName();
        Files.writeString(root.resolve(service),
                Arrays.stream(providers).map(Class::getName).collect(Collectors.joining("\n")));
        return new URLClassLoader(new URL[]{root.toUri().toURL()},
                MediaDevRecorderSourceOwnerCompositionTest.class.getClassLoader()) {
            @Override public java.util.Enumeration<URL> getResources(String name) throws java.io.IOException {
                if (service.equals(name)) return findResources(name);
                return super.getResources(name);
            }
        };
    }

    private static URLClassLoader approvalLoaderWithoutProviders(Path root) throws Exception {
        Files.createDirectories(root);
        String service = "META-INF/services/" + MediaRecorderFileNarrationApprovalReader.class.getName();
        return new URLClassLoader(new URL[0], MediaDevRecorderSourceOwnerCompositionTest.class.getClassLoader()) {
            @Override public java.util.Enumeration<URL> getResources(String name) throws java.io.IOException {
                if (service.equals(name)) return java.util.Collections.emptyEnumeration();
                return super.getResources(name);
            }
        };
    }

    private static void assertUnbound(MediaDevCompositeRenderRuntime composite) {
        composite.bindRecorderSourceOwners(NO_CAPTURE::find, null, null, null);
    }

    private static MediaDevCompositeRenderRuntime compose(Path serviceRoot, MediaRuntime runtime,
            MediaDevProjectTimelineRuntime projects, Map<String, String> environment, Class<?>... providers) throws Exception {
        if (providers.length > 0) {
            Path services = Files.createDirectories(serviceRoot.resolve("META-INF/services"));
            Files.writeString(services.resolve(MediaDevRecorderSourceOwnerProvider.class.getName()),
                    Arrays.stream(providers).map(Class::getName).collect(Collectors.joining("\n")));
        }
        Thread caller = Thread.currentThread();
        ClassLoader original = caller.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{serviceRoot.toUri().toURL()}, original)) {
            caller.setContextClassLoader(loader);
            return MediaDevCompositeRenderRuntime.compose(runtime, projects, environment, null, MediaDevRequestLedger.inMemory());
        } finally {
            caller.setContextClassLoader(original);
        }
    }

    private static MediaRuntime runtime(Path root, Authority authority) {
        return runtime(root, authority, new LocalMediaRuntimeSupport.FileArtifactStore(root));
    }

    private static MediaRuntime runtime(Path root, Authority authority, MediaArtifactStore artifacts) {
        var config = new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                Duration.ofSeconds(2), 2, "", "", true, false, root, 0, 4, 4);
        return new MediaRuntime(config, artifacts,
                new LocalMediaRuntimeSupport.JobStore(false), new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(), List.of(), List.of(), authority, null, java.time.Clock.systemUTC());
    }

    private record NarrationFixture(AuthenticatedPrincipal actor, String projectId, String revisionId,
            String timelineVersion, String purpose, Clip clip, MediaArtifact script, MediaArtifact audio,
            MediaRecorderHostRightsFixture rights, MediaDevProjectTimelineRuntime projects, MediaRuntime runtime)
            implements AutoCloseable {
        @Override public void close() {
            runtime.close();
            projects.close();
        }
    }

    private record ApprovalTuple(AuthenticatedPrincipal actor, String workspaceId, String projectId, String revisionId,
            String timelineVersion, String purpose, Clip clip, MediaArtifact script, MediaArtifact audio) { }

    private enum ApprovalOutcome { CURRENT, MISSING, STALE, REVOKED, UNKNOWN }

    private static final class CurrentApprovalFixture {
        static volatile ApprovalTuple expected;
        static volatile ApprovalOutcome outcome = ApprovalOutcome.UNKNOWN;
        static volatile boolean ready = true;
        static volatile boolean throwOnRead;
        static final AtomicInteger calls = new AtomicInteger();
        static final AtomicInteger closed = new AtomicInteger();
    }

    public static class FixtureApprovalReader implements MediaRecorderFileNarrationApprovalReader {
        public FixtureApprovalReader() { }
        @Override public boolean ready() { return CurrentApprovalFixture.ready; }
        @Override public boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId, String revisionId,
                String timelineVersion, String purpose, Clip clip, MediaArtifact script, MediaArtifact audio,
                Instant observedAt) {
            CurrentApprovalFixture.calls.incrementAndGet();
            if (CurrentApprovalFixture.throwOnRead) throw new IllegalStateException("fixture owner unavailable");
            return CurrentApprovalFixture.outcome == ApprovalOutcome.CURRENT
                    && new ApprovalTuple(actor, workspaceId, projectId, revisionId, timelineVersion, purpose, clip, script, audio)
                            .equals(CurrentApprovalFixture.expected)
                    && observedAt != null && script.expiresAt().isAfter(observedAt)
                    && audio.expiresAt().isAfter(observedAt);
        }
        @Override public void close() { CurrentApprovalFixture.closed.incrementAndGet(); }
    }

    private static ApprovalTuple approvalTuple(NarrationFixture fixture) {
        String workspaceId = fixture.projects().project(fixture.actor().tenantId(), fixture.actor().principalId(),
                fixture.projectId()).workspaceId();
        return new ApprovalTuple(fixture.actor(), workspaceId, fixture.projectId(), fixture.revisionId(),
                fixture.timelineVersion(), fixture.purpose(), fixture.clip(), fixture.script(), fixture.audio());
    }

    public static final class SecondaryFixtureApprovalReader extends FixtureApprovalReader {
        public SecondaryFixtureApprovalReader() { }
    }

    public static final class Ready implements MediaDevRecorderSourceOwnerProvider {
        @Override public boolean ready() { return true; }
        @Override public Ports ports() {
            LOADED_PORTS.incrementAndGet();
            return new Ports(NO_CAPTURE, null, null, (reader, use, caption) ->
                    "tenant".equals(reader.tenantId()) && "principal".equals(reader.principalId())
                            && EXACT_CAPTION_USE.equals(use) && "registered-caption".equals(caption.artifactId()));
        }
    }

    public static final class Unavailable implements MediaDevRecorderSourceOwnerProvider {
        @Override public boolean ready() { return false; }
        @Override public Ports ports() {
            throw new AssertionError("unavailable user authority cannot supply recorder ports");
        }
    }
}
