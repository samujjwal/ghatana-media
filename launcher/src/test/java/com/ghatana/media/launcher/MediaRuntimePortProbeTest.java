package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaProductionAdmissionBinding.AdmissionException;
import com.ghatana.media.runtime.MediaProductionAdmissionBinding.AdmissionFailure;
import com.ghatana.media.runtime.MediaProductionSpecCompiler;
import com.ghatana.media.runtime.MediaProductionSpecCompiler.ProductionSpec;
import com.ghatana.media.runtime.MediaVersionedContractContent;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W2-R01 port-probe coverage: truthful child readiness, effect-free source-rights
 * resolution, and conditional multimodal production eligibility bound at composition.
 */
class MediaRuntimePortProbeTest {

    @Test
    void productionSpecCompilationUsesExistingRuntimeAndRejectsStaleRevision() throws Exception {
        var root = Files.createTempDirectory("media-production-plan-");
        var runtime = runtime(root, "local", List.of(), null);
        try {
            var spec = new ProductionSpec("tenant-a", "project-a", "revision-7", "REAL_CAPTURE",
                    "purpose/v1", List.of("scene-a/v3"), "timeline/v2", "rights/v1", List.of("profile/v4"));
            var plan = runtime.compileProductionSpec(spec, "revision-7", null);
            assertThat(plan.projectRevision()).isEqualTo("revision-7");
            assertThat(plan.nodes()).isNotEmpty();

            var inputs = new MediaProductionSpecCompiler.CompilationInputs(
                    "production-spec/source-rev-7", "production-spec-schema/rev-1",
                    MediaProductionSpecCompiler.PRODUCTION_SPEC_SCHEMA_VERSION, "production-compiler-contract/v3");
            byte[] canonicalProductionSpecSchema;
            try (var schemaStream = MediaRuntimePortProbeTest.class.getResourceAsStream(
                    "/contracts/media-production-spec-v1.schema.json")) {
                assertThat(schemaStream).as("canonical PDP-1 production-spec schema").isNotNull();
                canonicalProductionSpecSchema = schemaStream.readAllBytes();
            }
            var sourceBoundPlan = runtime.compileProductionSpec(spec, inputs, "revision-7", null);
            assertThat(sourceBoundPlan.inputProvenance()).isEqualTo(inputs);
            assertThat(sourceBoundPlan.planFingerprint()).isNotEqualTo(plan.planFingerprint());

            Map<String, byte[]> content = Map.of(
                    inputs.productionSpecRef(), """
                            {"tenantId":"tenant-a","projectId":"project-a","revisionId":"revision-7",
                             "schemaVersion":"media.declarative.value.production-spec.v1",
                             "originClass":"REAL_CAPTURE","purposeRef":"purpose/v1",
                             "sceneRefs":["scene-a/v3"],"timelineRef":"timeline/v2",
                             "rightsRef":"rights/v1","outputProfileRefs":["profile/v4"]}
                            """.getBytes(StandardCharsets.UTF_8),
                    inputs.productionSpecSchemaRef(), canonicalProductionSpecSchema,
                    inputs.compilerContractRef(), "opaque compiler contract".getBytes(StandardCharsets.UTF_8));
            var resolvedPlan = runtime.compileProductionSpec(spec, inputs, "revision-7", null,
                    ref -> resolved(ref, content.get(ref)));
            assertThat(resolvedPlan.inputProvenance()).isEqualTo(inputs);
            assertThat(resolvedPlan.planFingerprint()).isNotEqualTo(sourceBoundPlan.planFingerprint());

            assertThat(runtime.assessProductionSchemaMigration(inputs,
                    new MediaProductionSpecCompiler.SchemaMigrationRequest(
                            java.util.Optional.of("production-spec-schema/v2"), java.util.Optional.empty()))
                    .disposition())
                    .isEqualTo(MediaProductionSpecCompiler.SchemaMigrationDisposition.UNKNOWN_INCOMPLETE_INPUTS);

            assertThatThrownBy(() -> runtime.compileProductionSpec(spec, "revision-6", null))
                    .isInstanceOf(AdmissionException.class)
                    .extracting(failure -> ((AdmissionException) failure).failure())
                    .isEqualTo(AdmissionFailure.PROJECT_REVISION_STALE);
        } finally {
            runtime.close();
        }
    }

    @Test
    void processingReadyReflectsUsableProviderPerJobType() throws Exception {
        var root = Files.createTempDirectory("media-probe-ready-");
        var runtime = runtime(root, "local", List.of(provider("stt", Set.of(JobType.SPEECH_TO_TEXT), false)), null);
        try {
            assertThat(runtime.processingReady(JobType.SPEECH_TO_TEXT)).isTrue();
            assertThat(runtime.processingReady(JobType.VISION)).isFalse();
            assertThat(runtime.processingReady(JobType.MULTIMODAL)).isFalse();
        } finally {
            runtime.close();
        }
        assertThat(runtime.processingReady(JobType.SPEECH_TO_TEXT)).isFalse();
    }

    @Test
    void processingReadyRejectsProviderThatFailsRuntimeReadinessValidation() throws Exception {
        var root = Files.createTempDirectory("media-probe-verify-ready-");
        MediaProcessingProvider invalidVisionProvider = new MediaProcessingProvider() {
            @Override public String providerId() { return "test-invalid-vision"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of());
            }
            @Override public void verifyReady() {
                throw new IllegalStateException("capability profile identity mismatch");
            }
        };
        var runtime = runtime(root, "local", List.of(
                provider("stt", Set.of(JobType.SPEECH_TO_TEXT), false), invalidVisionProvider), null);
        try {
            assertThat(runtime.processingReady(JobType.VISION)).isFalse();
            assertThat(runtime.processingReady(JobType.SPEECH_TO_TEXT)).isTrue();

            @SuppressWarnings("unchecked")
            Map<String, Object> components = (Map<String, Object>) runtime.readinessSnapshot().get("components");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> providers = (List<Map<String, Object>>) components.get("processingProviders");
            assertThat(providers).anySatisfy(provider -> assertThat(provider)
                    .containsEntry("providerId", "test-invalid-vision")
                    .containsEntry("usable", false)
                    .containsEntry("reason", "verification failed: IllegalStateException"));
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolveSourceAuthorizationWithoutAuthorityIsUnavailable() throws Exception {
        var root = Files.createTempDirectory("media-probe-noauth-");
        var runtime = runtime(root, "local", List.of(provider("mm", Set.of(JobType.MULTIMODAL), false)), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var decision = runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe", authenticated("tenant-a", "principal-a"));
            assertThat(decision.status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            assertThat(decision.evidence()).isNull();
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolveSourceAuthorizationDeniesCredentialAndOwnershipMismatch() throws Exception {
        var root = Files.createTempDirectory("media-probe-mismatch-");
        var runtime = runtime(root, "local",
                List.of(provider("mm", Set.of(JobType.MULTIMODAL), false)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            // Authenticated principal that does not match the lookup identity.
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "intruder")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            // Artifact owned by a different principal than the caller's.
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-b", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "principal-b")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            // A source that does not exist at all.
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", "missing-artifact", source.version(),
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolveSourceAuthorizationStaleForWrongVersion() throws Exception {
        var root = Files.createTempDirectory("media-probe-stale-");
        var runtime = runtime(root, "local",
                List.of(provider("mm", Set.of(JobType.MULTIMODAL), false)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var wrongVersion = new ArtifactVersion("sha256:" + "f".repeat(64));
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), wrongVersion,
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolveSourceAuthorizationUnavailableWithoutUsableProvider() throws Exception {
        var root = Files.createTempDirectory("media-probe-noprovider-");
        var runtime = runtime(root, "local",
                List.of(provider("stt", Set.of(JobType.SPEECH_TO_TEXT), false)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.VISION, "mm-observe",
                    authenticated("tenant-a", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        } finally {
            runtime.close();
        }
    }

    @Test
    void resolveSourceAuthorizationAllowedCarriesAuthorityEvidence() throws Exception {
        var root = Files.createTempDirectory("media-probe-allow-");
        var runtime = runtime(root, "local",
                List.of(provider("mm", Set.of(JobType.MULTIMODAL), false)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var decision = runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe", authenticated("tenant-a", "principal-a"));
            assertThat(decision.status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(decision.evidence()).isNotNull();
            assertThat(decision.evidence().artifactId()).isEqualTo(source.artifactId());
            assertThat(decision.evidence().operation()).isEqualTo("MULTIMODAL");
        } finally {
            runtime.close();
        }
    }

    @Test
    void recorderSourceRightsUsesTheCanonicalRenderAuthorityTuple() throws Exception {
        var root = Files.createTempDirectory("media-recorder-source-rights-");
        var observed = new AtomicReference<MediaSourceAuthorizationContracts.Request>();
        var delegate = allowAllAuthority();
        var authority = new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return delegate.authorityId(); }
            @Override public boolean ready() { return delegate.ready(); }
            @Override public boolean productionEligible() { return delegate.productionEligible(); }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                observed.set(request);
                return delegate.resolve(request, authenticated);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return delegate.revalidate(request, expectedEvidence, authenticated);
            }
        };
        try (var runtime = runtime(root, "local", List.of(), authority)) {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var exact = MediaArtifactVersionReference.from(source);
            var decision = runtime.resolveRecorderSourceRights(authenticated("tenant-a", "principal-a"),
                    exact, "recorder-render-purpose", "ffmpeg version 8.1.2");
            assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(observed.get()).isEqualTo(new MediaSourceAuthorizationContracts.Request(
                    "tenant-a", "principal-a", source.artifactId(), source.version(), source.sha256(),
                    RenderSubmissionSnapshot.OPERATION_REF, "recorder-render-purpose",
                    MediaDevCompositeRenderRuntime.ENGINE, "ffmpeg version 8.1.2", ProcessingBoundary.LOCAL,
                    "local", ProviderDataRetention.NONE, source.versionId()));
        }
    }

    @Test
    void resolveSourceAuthorizationDeniedByAuthority() throws Exception {
        var root = Files.createTempDirectory("media-probe-deny-");
        var runtime = runtime(root, "local",
                List.of(provider("mm", Set.of(JobType.MULTIMODAL), false)), denyAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        } finally {
            runtime.close();
        }
    }

    @Test
    void productionAuthorityIneligibilityKeepsProbeUnavailable() throws Exception {
        var root = Files.createTempDirectory("media-probe-prod-auth-");
        var runtime = runtime(root, "production",
                List.of(provider("mm", Set.of(JobType.MULTIMODAL), true)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            // The fixture authority resolves but is not production-eligible; in a
            // production profile the probe must not treat its answer as authority.
            assertThat(runtime.resolveSourceAuthorization(
                    "tenant-a", "principal-a", source.artifactId(), source.version(),
                    JobType.MULTIMODAL, "mm-observe",
                    authenticated("tenant-a", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        } finally {
            runtime.close();
        }
    }

    @Test
    void delegatingProviderDoesNotBindChildCapabilitiesWithoutValidProviderProfiles() throws Exception {
        var root = Files.createTempDirectory("media-probe-bind-");
        var multimodal = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var runtime = runtime(root, "production", List.of(
                multimodal,
                provider("stt", Set.of(JobType.SPEECH_TO_TEXT), true),
                provider("vision", Set.of(JobType.VISION), true)),
                allowAllAuthority());
        try {
            // Boolean eligibility flags alone do not qualify production children:
            // these fixtures declare no capability profiles, so verifyReady rejects them.
            assertThat(multimodal.productionEligible()).isFalse();
            assertThat(runtime.processingReady(JobType.MULTIMODAL)).isFalse();
        } finally {
            runtime.close();
        }
        assertThat(multimodal.productionEligible()).isFalse();
    }

    @Test
    void delegatingProviderStaysIneligibleWithoutEveryDelegatedChild() throws Exception {
        var root = Files.createTempDirectory("media-probe-bind-partial-");
        var multimodal = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var runtime = runtime(root, "production", List.of(
                multimodal,
                provider("stt", Set.of(JobType.SPEECH_TO_TEXT), true)),
                allowAllAuthority());
        try {
            // Vision has no usable provider; the orchestrator must remain ineligible.
            assertThat(multimodal.productionEligible()).isFalse();
            assertThat(runtime.processingReady(JobType.MULTIMODAL)).isFalse();
        } finally {
            runtime.close();
        }
    }

    @Test
    void delegatingProviderStaysIneligibleWithUnqualifiedChildren() throws Exception {
        var root = Files.createTempDirectory("media-probe-bind-dev-");
        var multimodal = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var runtime = runtime(root, "production", List.of(
                multimodal,
                provider("stt", Set.of(JobType.SPEECH_TO_TEXT), false),
                provider("vision", Set.of(JobType.VISION), false)),
                allowAllAuthority());
        try {
            assertThat(multimodal.productionEligible()).isFalse();
        } finally {
            runtime.close();
        }
    }

    @Test
    void unboundDelegatingProviderIsNeverProductionEligible() {
        var provider = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        try {
            assertThat(provider.productionEligible()).isFalse();
        } finally {
            provider.close();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static MediaRuntime runtime(
            java.nio.file.Path root, String profile, List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        boolean production = "production".equals(profile);
        return new MediaRuntime(
                new MediaRuntimeConfig(true, profile, 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(10), 8,
                        production ? "artifact-store" : "", production ? "job-store" : "",
                        false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)),
                MediaLifecyclePublisher.disabled(),
                providers,
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), authority, null, Clock.systemUTC());
    }

    private static MediaProcessingProvider provider(
            String id, Set<JobType> capabilities, boolean productionEligible) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-" + id; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return capabilities; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return productionEligible; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of());
            }
            @Override public void close() { }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority allowAllAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (!authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                Instant now = Instant.now();
                var evidence = new MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "decision-" + request.artifactId(),
                        request.tenantId(), request.principalId(), "fixture-owner",
                        request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                        request.operation(), request.purpose(), request.providerId(),
                        request.providerVersion(), request.processingBoundary(),
                        request.processingRegion(), request.providerRetention(),
                        Set.of(request.operation().toLowerCase(java.util.Locale.ROOT)),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        "rights-1", "policy-1", "policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "fixture-clock", 0, now.minusSeconds(1), now.plusSeconds(300), request.sourceVersionId());
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority denyAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated(
            String tenantId, String principalId) {
        return new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenantId, principalId, Instant.now());
    }

    private static MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId) throws Exception {
        byte[] bytes = ("probe-source-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenantId, principalId, "source.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), Map.of()),
                "probe-upload-" + java.util.UUID.randomUUID(), authenticated(tenantId, principalId));
        var principal = authenticated(tenantId, principalId);
        runtime.appendUploadChunk(principal, upload.uploadId(), 0, bytes);
        return runtime.completeUpload(principal, upload.uploadId());
    }

    private static MediaVersionedContractContent.ResolvedContent resolved(String ref, byte[] content) {
        try {
            String digest = "sha256:" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(content));
            return new MediaVersionedContractContent.ResolvedContent(ref, content, digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
