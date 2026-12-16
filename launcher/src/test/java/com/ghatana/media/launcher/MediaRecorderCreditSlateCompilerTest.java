package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevCompositeRenderHttpTest.RecorderPublication;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddAuthoredText;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RegisteredCreditUse;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextSegment;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RegisteredCreditSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.VideoProvenanceClass;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.VideoSourceProvenance;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import org.testcontainers.utility.DockerImageName;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status;
import com.ghatana.media.runtime.internal.MediaCaptureFinalReceiptReader;
import static org.mockito.Mockito.*;

import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.launcher.MediaRecorderCreditSlateCompiler.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

class MediaRecorderCreditSlateCompilerTest {
    private static final String FONT_DIGEST = "b4c632e3cdf9acc7f28758fb5a323c8524d7fc6660d46904d9b6cbe2809c419c";
    private static final Typography FONT = new Typography(
            new MediaArtifactVersionReference("credit-test-font", "exact-font-version"), FONT_DIGEST, "DejaVu Sans");
    private static final Toolchain TOOLS = new Toolchain(
            new ToolIdentity("test-platform-rasterizer", "a".repeat(64)),
            new ToolIdentity("test-platform-encoder", "b".repeat(64)));
    private static final MediaCanonicalJobSubmitRequest.ProjectRevisionRef REVISION =
            new MediaCanonicalJobSubmitRequest.ProjectRevisionRef("tenant-a", "project-a", "revision-a");

    @Test
    void rendersFinalizedCaptureAndExactCreditThroughDurableOwners(@TempDir Path work) throws Exception {
        renderRecorderChain(work, RecorderPublication.PUBLISH);
    }

    @Test
    void rollsBackPartialRecorderPublicationAndReconcilesAfterRestart(@TempDir Path work) throws Exception {
        renderRecorderChain(work, RecorderPublication.ROLLBACK);
    }

    @Test
    void currentSourceRevokedAtPublicationWithholdsBothRecorderOutputs(@TempDir Path work) throws Exception {
        renderRecorderChain(work, RecorderPublication.REVOKE);
    }

    private void renderRecorderChain(Path work, RecorderPublication publication) throws Exception {
        byte[] font = testFont();
        try (var database = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
             var localstack = new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.8")).withServices(S3)) {
            database.start();
            localstack.start();
            Map<String, String> timelineEnvironment = Map.of(
                    MediaDevProjectTimelineRuntime.ENABLED, "true",
                    "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                    "MEDIA_DEV_IDENTITY_ENABLED", "true",
                    "MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", database.getJdbcUrl(),
                    "MEDIA_PROJECT_TIMELINE_SCHEMA", "media_dev_credit_compile",
                    "MEDIA_PROJECT_TIMELINE_POSTGRES_USER", database.getUsername(),
                    "MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_PASSWORD",
                    "MEDIA_CREDIT_TEST_PASSWORD", database.getPassword());
            Map<String, String> environment = artifactEnvironment(timelineEnvironment, localstack);
            MediaRecorderHostRightsFixture.addNativeFeedSettings(environment);
            Instant now = Instant.now();
            var actor = new AuthenticatedPrincipal("tenant-a", "principal-a", now);
            var capture = finalizeBlueCapture(environment, actor, work);
            var video = capture.exactArtifactVersionRef();
            MediaRecorderNarrationFixture.Prepared narration;
            try (var hosted = installArtifactFixture(environment); var owner = artifactOwner()) {
                narration = MediaRecorderNarrationFixture.register(owner, actor, work);
            }
            String timelineId = "timeline-credits";
            var lowerCredit = new AuthoredTextSegment("credit-first", "lower", AuthoredTextKind.CREDITS,
                    "text-version-first", "en-US", time(5), time(5), "layout-v1", "typography-v1", List.of("rights-first"));
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef committedRef;
            MediaRecorderCaptionFixture.Binding caption;
            try (var author = MediaDevProjectTimelineRuntime.compose(environment)) {
                var project = author.createProject(actor.tenantId(), actor.principalId(),
                        author.workspaceId(actor.tenantId(), actor.principalId()), "Credit compiler", "project-create");
                String projectId = project.project().projectId();
                var created = author.createTimeline(actor.tenantId(), actor.principalId(), projectId,
                        project.initialRevision().revisionId(), timelineId);
                var committed = author.editTimeline(actor.tenantId(), actor.principalId(), projectId, timelineId,
                        created.revisionId(), List.of(
                                new AddScene(new Scene("scene", 0)),
                                new AddTrack(new Track("video", "scene", TrackKind.VIDEO, 0)),
                                new AddTrack(new Track("lower", "scene", TrackKind.OVERLAY, 1, TrackSemanticRole.CREDIT)),
                                new PutClip(new Clip("video-clip", "scene", "video",
                                        new SourceVersion(video.artifactId(), video.versionId()),
                                        new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                                        new RationalTime(10, 1, 1, Clock.SOURCE_PRESENTATION), time(0), time(10),
                                        new VideoSourceProvenance(VideoProvenanceClass.RECORDER_CAPTURE,
                                                capture.attempt().attemptIdentity(), capture.receiptRef()))),
                                new AddTrack(new Track(MediaRecorderNarrationFixture.TRACK, "scene", TrackKind.AUDIO, 3)),
                                new PutClip(narration.clip()), new AddAuthoredText(lowerCredit)));
                var captionTarget = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                        actor.tenantId(), projectId, committed.revisionId());
                try (var hosted = installArtifactFixture(environment); var owner = artifactOwner()) {
                    caption = MediaRecorderCaptionFixture.register(owner, actor, capture, captionTarget);
                }
                var captionRevision = author.editTimeline(actor.tenantId(), actor.principalId(),
                        projectId, timelineId, committed.revisionId(), List.of(
                                new AddTrack(new Track("caption", "scene", TrackKind.CAPTION, 2)),
                                new PutClip(new Clip("caption-clip", "scene", "caption",
                                        new SourceVersion(caption.artifact().artifactId(), caption.artifact().versionId()),
                                        new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                                        new RationalTime(10, 1, 1, Clock.SOURCE_PRESENTATION), time(0), time(10)))));
                committedRef = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                        actor.tenantId(), projectId, captionRevision.revisionId());
            }
            Map<String, ApprovedText> fixtureApprovedText = Map.of(
                    "credit-first", new ApprovedText("text-version-first", "en-US", "Sound", "approval-first",
                            List.of("rights-first")));
            var approval = new ApprovedCompilation(committedRef, actor.principalId(), timelineId, "test-purpose",
                    PROFILE_ID, PROFILE_VERSION, "layout-v1", "typography-v1", 640, 360,
                    now.plusSeconds(60), fixtureApprovedText, FONT, TOOLS, TOOLS);

            try (var reader = MediaDevProjectTimelineRuntime.compose(environment)) {
                Candidate compiled = compileCommitted(reader, actor, committedRef, timelineId, "test-purpose",
                        approval, font, now);
                assertThat(compiled.projectRevision()).isEqualTo(committedRef);
                assertCreditRegistration(environment, actor, compiled, capture, caption, narration, publication);
                assertThat(compiled.orderedCredits()).extracting(CreditLineage::editId)
                        .containsExactly("credit-first");
                assertThat(compiled.png()).isEqualTo(compile(
                        List.of(edit("first", "credits", 1, "Sound")), font, TOOLS).png());
                assertThatThrownBy(() -> compileCommitted(reader, actor, committedRef, timelineId, "wrong-purpose",
                        approval, font, now)).isInstanceOf(SecurityException.class);
                assertThatThrownBy(() -> compileCommitted(reader, actor, committedRef, timelineId, "test-purpose",
                        approval, font, now.plusSeconds(60))).isInstanceOf(SecurityException.class);
                var differentRights = new ApprovedCompilation(committedRef, actor.principalId(), timelineId,
                        "test-purpose", PROFILE_ID, PROFILE_VERSION, "layout-v1", "typography-v1", 640, 360,
                        now.plusSeconds(60), Map.of("credit-first", new ApprovedText(
                                "text-version-first", "en-US", "Sound", "approval-first", List.of("rights-other"))),
                        FONT, TOOLS, TOOLS);
                assertThatThrownBy(() -> compileCommitted(reader, actor, committedRef, timelineId, "test-purpose",
                        differentRights, font, now)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("exact approved owner inputs");
            }
        }
    }

    @Test
    void compilesExactPrivatePngAndRespectsDistinctLayerOrder() throws Exception {
        byte[] font = testFont();
        CreditEdit first = edit("first", "credits", 1, "  Sound  ");
        CreditEdit second = edit("second", "credits", 2, "Editing");
        Candidate candidate = compile(List.of(second, first), font, TOOLS);
        Candidate repeated = compile(List.of(first, second), font, TOOLS);
        assertThat(candidate.png()).isEqualTo(repeated.png());
        assertThat(candidate.projectRevision()).isEqualTo(REVISION);
        assertThat(candidate.orderedCredits()).extracting(CreditLineage::editId).containsExactly("first", "second");
        byte[] png = candidate.png();
        assertThat(candidate.sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png)));
        var image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getWidth()).isEqualTo(640);
        assertThat(image.getHeight()).isEqualTo(360);
        assertThat(image.getColorModel().hasAlpha()).isFalse();
        // The row retains its authored leading spaces and uses the next fixed baseline for the second line.
        assertThat(image.getRGB(48, 63)).isEqualTo(0xff000000);
        assertThat(containsWhite(image, 48, 48, 160, 74)).isTrue();
        assertThat(containsWhite(image, 48, 78, 160, 102)).isTrue();
        assertThat(containsWhite(image, 0, 0, 640, 48)).isFalse();
        png[0] = 0;
        assertThat(candidate.png()[0]).isEqualTo((byte) 0x89);
    }

    @Test
    void refusesOutOfSafeAreaInkWithoutCandidate() throws Exception {
        byte[] font = testFont();
        assertThatThrownBy(() -> compile(List.of(edit("wide", "credits", 1, "W".repeat(80))), font, TOOLS))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("safe area");
    }

    @Test
    void refusesUnmatchedToolsMissingFontAndInvalidCommittedRows() {
        byte[] wrongFont = {1, 2, 3};
        CreditEdit valid = edit("good", "credits", 1, "Sound");
        var mismatch = new Toolchain(new ToolIdentity("wrong-tool", "c".repeat(64)), TOOLS.pngEncoder());
        assertThatThrownBy(() -> compile(List.of(valid), wrongFont, mismatch)).hasMessageContaining("measured tools");
        assertThatThrownBy(() -> compile(List.of(valid), wrongFont, TOOLS)).hasMessageContaining("font digest");
        assertThatThrownBy(() -> compile(List.of(valid, edit("duplicate", "credits", 1, "Editing")), wrongFont, TOOLS))
                .hasMessageContaining("distinct layer");
        assertThatThrownBy(() -> compile(List.of(edit("title", "title", 3, "Title")), wrongFont, TOOLS))
                .hasMessageContaining("final five STORY seconds");
        assertThatThrownBy(() -> compile(List.of(edit("non-ascii", "credits", 3, "Crédits")), wrongFont, TOOLS))
                .hasMessageContaining("printable ASCII");
    }

    private static Map<String, String> artifactEnvironment(Map<String, String> timelineEnvironment,
            LocalStackContainer localstack) {
        String bucket = "media-credit-registration";
        try (var s3 = S3Client.builder().endpointOverride(localstack.getEndpointOverride(S3))
                .region(Region.of(localstack.getRegion())).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(localstack.getAccessKey(), localstack.getSecretKey())))
                .build()) {
            s3.createBucket(request -> request.bucket(bucket));
        }
        Map<String, String> environment = new HashMap<>(timelineEnvironment);
        environment.put("MEDIA_POSTGRES_JDBC_URL", timelineEnvironment.get("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL"));
        environment.put("MEDIA_POSTGRES_USER", timelineEnvironment.get("MEDIA_PROJECT_TIMELINE_POSTGRES_USER"));
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_PASSWORD");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", localstack.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", localstack.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_SECRET");
        environment.put("MEDIA_CREDIT_TEST_ACCESS", localstack.getAccessKey());
        environment.put("MEDIA_CREDIT_TEST_SECRET", localstack.getSecretKey());
        return environment;
    }

    private static CaptureFinalizationReceipt finalizeBlueCapture(
            Map<String, String> environment, AuthenticatedPrincipal actor, Path work) throws Exception {
        String ffmpeg = System.getenv(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        assumeTrue(ffmpeg != null && Files.isExecutable(Path.of(ffmpeg)), "Configured FFmpeg required");
        Path input = work.resolve("encoded-capture.mp4");
        Path log = work.resolve("input-encode.log");
        Process encoder = new ProcessBuilder(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
                "-i", "color=c=blue:s=640x360:r=30:d=10", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-vf", "scale=in_color_matrix=bt601:out_color_matrix=bt709:out_range=tv,"
                        + "setparams=range=tv:color_primaries=bt709:color_trc=bt709:colorspace=bt709",
                "-movflags", "+faststart", input.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(encoder.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(encoder.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (encoder.isAlive()) encoder.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        try (var hosted = installArtifactFixture(environment); var owner = artifactOwner()) {
            return MediaRecorderCaptureFixture.finalizeVideo(owner, actor, input);
        }
    }

    private static void assertCreditRegistration(Map<String, String> environment,
            AuthenticatedPrincipal actor, Candidate candidate, CaptureFinalizationReceipt capture,
            MediaRecorderCaptionFixture.Binding caption, MediaRecorderNarrationFixture.Prepared narration,
            RecorderPublication publication) throws Exception {
        var request = registrationRequest(actor, candidate, "credit-register-1", "credit-candidate-1");
        var denied = registrationRequest(actor, candidate, "credit-register-denied", "credit-candidate-denied");
        MediaRecorderCreditRegistration.Authority fixturePolicy = (exact, now) -> request.equals(exact);
        MediaRecorderCreditRegistration.Receipt registered;
        try (var hosted = installArtifactFixture(environment); var owner = artifactOwner()) {
            assertThatThrownBy(() -> registerCommitted(owner, candidate, request, null))
                    .isInstanceOf(SecurityException.class);
            assertThat(owner.findRecorderCreditRegistration(request, fixturePolicy)).isEmpty();
            var policyChecks = new java.util.concurrent.atomic.AtomicInteger();
            assertThatThrownBy(() -> registerCommitted(owner, candidate, denied,
                    (exact, now) -> denied.equals(exact) && policyChecks.incrementAndGet() == 1))
                    .isInstanceOf(SecurityException.class);
            assertThat(policyChecks).hasValue(2);
            assertThat(owner.findRecorderCreditRegistration(denied, (exact, now) -> denied.equals(exact))).isEmpty();
            registered = registerCommitted(owner, candidate, request, fixturePolicy);
        }
        try (var hosted = installArtifactFixture(environment); var reopened = artifactOwner()) {
            assertThat(reopened.findRecorderCreditRegistration(request, fixturePolicy)).contains(registered);
            assertThat(registerCommitted(reopened, candidate, request, fixturePolicy)).isEqualTo(registered);
            var artifact = reopened.artifact(actor.tenantId(), registered.artifact()).orElseThrow();
            assertThat(artifact.sha256()).isEqualTo(candidate.sha256());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertThat(reopened.copyContent(actor.tenantId(), actor.principalId(), artifact.artifactId(),
                    artifact.version(), bytes, candidate.png().length)).isPresent();
            assertThat(bytes.toByteArray()).isEqualTo(candidate.png());
            assertThatThrownBy(() -> reopened.findRecorderCreditRegistration(request, (exact, now) -> false))
                    .isInstanceOf(SecurityException.class);
            var credit = new Clip("slate", "scene", "lower",
                    new SourceVersion(artifact.artifactId(), artifact.versionId()),
                    new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                    new RationalTime(5, 1, 1, Clock.SOURCE_PRESENTATION), time(5), time(5), null,
                    new RegisteredCreditSource(request.revisionId(), "sha256:" + candidate.sha256(),
                            request.requestId(), registered.receiptRef()));
            var attachAuthority = MediaCanonicalRecorderRenderPlanResolver.registeredCreditAuthority(
                    reopened, request, (use, owner, exact, observed) -> (use == RegisteredCreditUse.ATTACH || use == RegisteredCreditUse.RENDER)
                            && owner.tenantId().equals(actor.tenantId())
                            && owner.principalId().equals(actor.principalId()) && fixturePolicy.permits(exact, observed));
            try (var timeline = MediaDevProjectTimelineRuntime.compose(environment)) {
                var successor = timeline.attachRegisteredCredit(actor.tenantId(), actor.principalId(), request.projectId(),
                        request.timelineId(), request.revisionId(), credit, "credit-attachment", attachAuthority);
                assertThat(successor.parentRevisionId()).isEqualTo(request.revisionId());
                assertThat(successor.timelines().getFirst().graph().clips()).contains(credit);
                assertThat(timeline.attachRegisteredCredit(actor.tenantId(), actor.principalId(), request.projectId(),
                        request.timelineId(), request.revisionId(), credit, "credit-attachment", attachAuthority))
                        .isEqualTo(successor);
                verifyProductionCreditOwner(reopened, timeline, actor, request, credit, artifact);
                var successorRef = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                        actor.tenantId(), request.projectId(), successor.revisionId());
                var currentCapture = MediaRecorderCaptureFixture.readCurrent(capture, actor, "fixture-purpose");
                assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRecorderProvenance(
                        successorRef, actor, timeline, "wrong-render-purpose", currentCapture, attachAuthority))
                        .hasMessageContaining("exact current capture receipt");
                var currentNarrationRights = new java.util.concurrent.atomic.AtomicBoolean(false);
                var narrationAuthority = narration.authority(reopened, actor, request.workspaceId(), successor.projectId(),
                        successor.revisionId(), successor.timelines().getFirst().semanticVersionId(), currentNarrationRights);
                assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRecorderNarration(
                        successorRef, actor, timeline, "fixture-purpose", currentCapture, attachAuthority, narrationAuthority))
                        .hasMessageContaining("exact current FILE narration performance authority");
                currentNarrationRights.set(true);
                MediaDevCompositeRenderHttpTest.verifyRegisteredCreditPlayback(reopened, timeline, actor,
                        successorRef, attachAuthority, currentCapture, capture, candidate.png(), caption, narrationAuthority,
                        environment, publication);
            }
        }
    }

    private static void verifyProductionCreditOwner(MediaArtifactStore store, MediaDevProjectTimelineRuntime projects,
            AuthenticatedPrincipal actor, MediaRecorderCreditRegistration.Request request, Clip credit, MediaArtifact output) {
        var runtime = mock(MediaRuntime.class);
        when(runtime.config()).thenReturn(mock(MediaRuntimeConfig.class));
        var captureReader = mock(MediaCaptureFinalReceiptReader.class);
        when(captureReader.ready()).thenReturn(true);
        when(runtime.recorderSourcePolicyReady()).thenReturn(true);
        var version = MediaArtifactVersionReference.from(output);
        var decision = mock(Decision.class);
        when(decision.status()).thenReturn(Status.ALLOWED);
        for (var ref : List.of(version, request.font())) {
            when(runtime.resolveRecorderSourceRights(actor, ref, request.purpose(), "fixture-renderer")).thenReturn(decision);
        }
        var font = new MediaArtifact(actor.tenantId(), actor.principalId(), request.font().artifactId(),
                request.font().versionId(), "fixture.ttf", "font/ttf", 1, request.fontDigest(), "fixture-font",
                "INTERNAL", Instant.now(), request.artifactExpiresAt(), Map.of());
        when(runtime.artifact(actor.tenantId(), actor.principalId(), request.font())).thenReturn(Optional.of(font));
        when(runtime.artifact(actor.tenantId(), actor.principalId(), version)).thenReturn(Optional.of(output));
        when(runtime.findRecorderCreditRegistrationByTimelineSelectors(eq(actor.tenantId()), eq(actor.principalId()),
                eq(credit.registeredCreditSource()), any())).thenAnswer(call ->
                store.findRecorderCreditRegistrationByTimelineSelectors(actor.tenantId(), actor.principalId(),
                        credit.registeredCreditSource(), call.getArgument(3)));
        var base = projects.revision(actor.tenantId(), actor.principalId(), request.projectId(), request.revisionId());
        var authored = base.timelines().getFirst();
        var successor = projects.currentRevision(actor.tenantId(), actor.principalId(), request.projectId());
        try (var provider = new MediaRuntimeRecorderSourceOwnerProvider(runtime, projects, null,
                () -> "fixture-renderer", captureReader)) {
            var owner = provider.ports().credit();
            assertThat(owner.registrationRequest(actor, base, authored, credit)).contains(request);
            assertThat(owner.registrationRequest(actor, successor, successor.timelines().getFirst(), credit)).isEmpty();
            assertThat(owner.permits(RegisteredCreditUse.RENDER, actor, request, credit, version, Instant.now())).isTrue();
            assertThat(owner.permits(RegisteredCreditUse.RENDER, actor, request, credit, request.font(), Instant.now())).isFalse();
            when(decision.status()).thenReturn(Status.DENIED);
            assertThat(owner.registrationRequest(actor, base, authored, credit)).isEmpty();
            assertThat(owner.permits(RegisteredCreditUse.RENDER, actor, request, credit, version, Instant.now())).isFalse();
        }
    }

    private static MediaRecorderCreditRegistration.Request registrationRequest(AuthenticatedPrincipal actor,
            Candidate candidate, String requestId, String candidateRef) {
        var scope = candidate.committedBinding();
        var revision = candidate.projectRevision();
        return new MediaRecorderCreditRegistration.Request(actor.tenantId(), actor.principalId(),
                requestId, scope.workspaceId(), revision.projectId(), revision.revisionId(),
                scope.timelineId(), scope.timelineVersion(), candidateRef, candidate.sha256(),
                candidate.png().length, "fixture-origin", scope.layoutRef(), scope.typographyRef(),
                FONT.exactFont(), FONT.fontSha256(), candidate.orderedCredits().stream().map(text ->
                        new MediaRecorderCreditRegistration.TextInput(text.editId(), text.layerRef(),
                                text.textVersionRef(), text.textApprovalRef())).toList(),
                scope.purpose(), List.of("rights-first", "fixture-font-rights"),
                "fixture-consent", "fixture-retention", "fixture-registration-policy", "INTERNAL",
                Instant.ofEpochMilli(Instant.now().plusSeconds(300).toEpochMilli()));
    }

    private static AutoCloseable installArtifactFixture(Map<String, String> environment) throws Exception {
        var state = Class.forName("com.ghatana.media.provider.aws.MediaAwsPostgresqlRuntimeState");
        var install = state.getDeclaredMethod("installForTesting", Map.class);
        install.setAccessible(true);
        return (AutoCloseable) install.invoke(null, environment);
    }

    private static MediaArtifactStore artifactOwner() {
        return ServiceLoader.load(MediaArtifactStore.class).stream()
                .filter(provider -> provider.type().getSimpleName().equals("S3PostgresqlMediaArtifactStore"))
                .findFirst().orElseThrow().get();
    }

    private static boolean containsWhite(java.awt.image.BufferedImage image, int left, int top, int right, int bottom) {
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                if (image.getRGB(x, y) == 0xffffffff) return true;
            }
        }
        return false;
    }

    private static Candidate compile(List<CreditEdit> edits, byte[] font, Toolchain measured) {
        return MediaRecorderCreditSlateCompiler.compile(REVISION, PROFILE_ID, PROFILE_VERSION, edits,
                time(10), 640, 360, FONT, font, TOOLS, measured);
    }

    private static CreditEdit edit(String id, String kind, int order, String text) {
        return new CreditEdit(id, kind, "layer-" + id, order, time(5), time(5), "en-US", text,
                "text-version-" + id, "approval-" + id);
    }

    private static RationalTime time(long seconds) { return new RationalTime(seconds, 1, 1, Clock.STORY); }

    private static byte[] testFont() throws Exception {
        String configured = System.getenv("MEDIA_RECORDER_CREDIT_TEST_FONT");
        assumeTrue(configured != null && !configured.isBlank(), "Exact test font must be provisioned explicitly");
        return Files.readAllBytes(Path.of(configured));
    }
}
