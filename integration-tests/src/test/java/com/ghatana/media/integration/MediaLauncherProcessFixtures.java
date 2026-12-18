package com.ghatana.media.integration;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/** Test-only ServiceLoader fixtures. Descriptors are installed on the child JVM classpath only. */
public final class MediaLauncherProcessFixtures {
    /** Synthetic-only qualification facts for isolated test processes. */
    public static com.ghatana.media.runtime.MediaSttLanguageQualification.Registry qualifications() {
        var entries = new java.util.ArrayList<com.ghatana.media.runtime.MediaSttLanguageQualification.Entry>();
        for (String profile : List.of(PROFILE_ID, "fence-profile", "profile-a")) {
            String digest = profile.equals(PROFILE_ID) ? PROFILE_DIGEST : "sha256:" + "a".repeat(64);
            entries.add(new com.ghatana.media.runtime.MediaSttLanguageQualification.Entry(
                    "en-US", com.ghatana.media.runtime.MediaSttLanguageQualification.Status.QUALIFIED,
                    profile, "v1", digest, "test-fixture-only", Instant.EPOCH,
                    Instant.parse("2100-01-01T00:00:00Z")));
        }
        return new com.ghatana.media.runtime.MediaSttLanguageQualification.Registry(entries);
    }

    public static void main(String[] args) {
        if ("true".equals(System.getenv("MEDIA_FIXTURE_SIGNED_SCANNER"))) {
            Thread.currentThread().setContextClassLoader(
                    MediaProcessSignedScanner.fixtureLoader(Thread.currentThread().getContextClassLoader()));
        }
        com.ghatana.media.launcher.MediaLauncher.run(qualifications());
    }

    /** Preserve the service descriptor path and include this test-only entrypoint explicitly. */
    public static String childClasspath(String existing) throws java.net.URISyntaxException {
        Path classes = Path.of(MediaLauncherProcessFixtures.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        return existing + java.io.File.pathSeparator + classes;
    }
    public static final String TENANT = "tenant-launcher-stt-fixture";
    public static final String PRINCIPAL = "media-local-development";
    public static final String PROVIDER_ID = "launcher-synthetic-stt-fixture";
    public static final String BLOCKING_PROVIDER_ID = "launcher-blocking-transcode-fixture";
    public static final String FALLBACK_PROVIDER_ID = "launcher-fallback-transcode-fixture";
    public static final String PROFILE_ID = "launcher-synthetic-profile";
    public static final String PROFILE_DIGEST = "sha256:" + "b".repeat(64);
    public static final String CANONICAL_RENDER_POLICY_BINDING_ENV =
            "MEDIA_FIXTURE_CANONICAL_RENDER_BINDING_JSON";

    private MediaLauncherProcessFixtures() { }

    /** ALLOW is limited to the one synthetic source test identity and source-processing action. */
    public static final class Policy implements PolicyEngine {
        private static final ObjectMapper RENDER_BINDING_JSON = JsonMapper.builder(JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();

        @Override public CompletionStage<PolicyDecisionRecord> evaluate(PolicyEvaluationRequest request) {
            String fixtureArtifactId = System.getenv("MEDIA_FIXTURE_ARTIFACT_ID");
            String fixtureSourceVersion = System.getenv("MEDIA_FIXTURE_SOURCE_VERSION");
            String fixtureTranscodeArtifactId = System.getenv("MEDIA_FIXTURE_TRANSCODE_ARTIFACT_ID");
            String fixtureTranscodeSourceVersion = System.getenv("MEDIA_FIXTURE_TRANSCODE_SOURCE_VERSION");
            String fixtureTranscodeSourceSha256 = System.getenv("MEDIA_FIXTURE_TRANSCODE_SOURCE_SHA256");
            String fixtureTranscodePolicyFlag = System.getenv("MEDIA_FIXTURE_TRANSCODE_POLICY_FLAG");
            String fixtureTranscodeTenant = System.getenv("MEDIA_FIXTURE_TRANSCODE_TENANT_ID");
            String fixtureTranscodePrincipal = System.getenv("MEDIA_FIXTURE_TRANSCODE_PRINCIPAL_ID");
            String nativeTenant = System.getenv("MEDIA_FIXTURE_NATIVE_LIFECYCLE_TENANT");
            String nativePrincipal = System.getenv("MEDIA_FIXTURE_NATIVE_LIFECYCLE_PRINCIPAL");
            String operation = request.attributes().get("operation");
            String targetScope = request.attributes().get("targetScope");
            boolean nativeLifecycleAllowed = nativeTenant != null && nativeTenant.equals(request.tenantId())
                    && nativePrincipal != null && nativePrincipal.equals(request.principalId())
                    && "media.lifecycle.v1".equals(request.targetId())
                    && "media.lifecycle.v1".equals(targetScope)
                    && (("media.http.listMediaLifecycleEvents".equals(operation)
                                    && "READ".equals(request.actionClass())
                                    && "MEDIA_LIFECYCLE_FEED".equals(request.targetType()))
                            || ("media.http.getMediaLifecycleCheckpoint".equals(operation)
                                    && "READ".equals(request.actionClass())
                                    && "MEDIA_LIFECYCLE_CHECKPOINT".equals(request.targetType()))
                            || ("media.http.acknowledgeMediaLifecycleEvents".equals(operation)
                                    && "WRITE_REVERSIBLE".equals(request.actionClass())
                                    && "MEDIA_LIFECYCLE_CHECKPOINT".equals(request.targetType())));
            boolean nativeTerminalReadbackAllowed = nativeTenant != null && nativeTenant.equals(request.tenantId())
                    && nativePrincipal != null && nativePrincipal.equals(request.principalId())
                    && "media.http.getMediaJobByLifecycleRef".equals(operation)
                    && "READ".equals(request.actionClass())
                    && "MEDIA_JOB".equals(request.targetType())
                    && request.targetId() != null
                    && request.targetId().equals(targetScope);
            boolean sourceProcessingAllowed = TENANT.equals(request.tenantId())
                    && PRINCIPAL.equals(request.principalId())
                    && "CALL_EXTERNAL".equals(request.actionClass())
                    && "MEDIA_SOURCE_ARTIFACT".equals(request.targetType())
                    && fixtureArtifactId != null && fixtureArtifactId.equals(request.targetId())
                    && "SPEECH_TO_TEXT".equals(request.attributes().get("operation"))
                    && fixtureSourceVersion != null
                    && fixtureSourceVersion.equals(request.attributes().get("sourceVersion"))
                    && "transcription".equals(request.attributes().get("purpose"))
                    && "NOT_APPLICABLE_HUMAN_CONSENT".equals(request.attributes().get("consentDisposition"))
                    && "fixture:launcher-synthetic-nonhuman".equals(request.attributes().get("provenanceRef"));
            boolean sourceTranscodeAllowed = fixtureTranscodeTenant != null
                    && fixtureTranscodeTenant.equals(request.tenantId())
                    && fixtureTranscodePrincipal != null
                    && fixtureTranscodePrincipal.equals(request.principalId())
                    && "CALL_EXTERNAL".equals(request.actionClass())
                    && "MEDIA_SOURCE_ARTIFACT".equals(request.targetType())
                    && fixtureTranscodeArtifactId != null && fixtureTranscodeArtifactId.equals(request.targetId())
                    && "TRANSCODE".equals(operation)
                    && fixtureTranscodeSourceVersion != null
                    && fixtureTranscodeSourceVersion.equals(request.attributes().get("sourceVersion"))
                    && fixtureTranscodeSourceSha256 != null
                    && fixtureTranscodeSourceSha256.equals(request.attributes().get("sourceSha256"))
                    && "delivery".equals(request.attributes().get("purpose"))
                    && fixtureTranscodePolicyEnabled(fixtureTranscodePolicyFlag);
            boolean canonicalRenderAllowed = CanonicalRenderBinding.fromEnvironment()
                    .map(binding -> binding.allows(request)).orElse(false);
            boolean allowed = nativeLifecycleAllowed || nativeTerminalReadbackAllowed || sourceProcessingAllowed
                    || sourceTranscodeAllowed
                    || canonicalRenderAllowed;
            PolicyDecisionOutcome outcome = allowed ? PolicyDecisionOutcome.ALLOW : PolicyDecisionOutcome.DENY;
            PolicyEvaluationContext context = new PolicyEvaluationContext(
                    request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                    request.targetId(), request.toolId(), request.criticality(), request.reversibility(),
                    request.attributes(), Instant.now(), request.correlationId(), request.verifiedContext());
            return CompletableFuture.completedFuture(new PolicyDecisionRecord(
                    "launcher-process-fixture-policy", outcome,
                    List.of("test-only:launcher-process-fixture"), List.of("fixture-rule"),
                    List.of("isolated launcher process fixture"), context, Instant.now(), null,
                    "launcher-process-fixture-v1", List.of(allowed
                            ? PolicyReasonCode.POLICY_ALLOWED : PolicyReasonCode.POLICY_DENIED)));
        }

        @Override public CompletionStage<Boolean> policyExists(String policyId) {
            return CompletableFuture.completedFuture("launcher-process-fixture-v1".equals(policyId));
        }
        @Override public CompletionStage<Boolean> policyExists(String policyId, String version) {
            return policyExists(policyId);
        }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public PolicyEngineLifecycle.State lifecycleState() { return PolicyEngineLifecycle.State.OPEN; }
        @Override public long inFlightEvaluations() { return 0; }
        @Override public PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.DRAINED, 0);
        }
        @Override public PolicyEngineLifecycle.Result close(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.CLOSED, 0);
        }

        private static boolean fixtureTranscodePolicyEnabled(String flag) {
            if (flag == null || flag.isBlank()) return false;
            try {
                return "ALLOW".equals(Files.readString(Path.of(flag)).trim());
            } catch (IOException | RuntimeException unavailable) {
                return false;
            }
        }

        private record SourceVersionBinding(String artifactId, String sourceVersionId, String sha256) { }

        /** Optional exact allowlist for one DEV-only canonical recorder render integration journey. */
        private record CanonicalRenderBinding(
                String tenantId,
                String principalId,
                String operation,
                String purpose,
                String provenanceRef,
                String consentDisposition,
                Set<SourceVersionBinding> sourceVersions) {
            private static final int MAX_BINDING_BYTES = 1_048_576;
            private static final Pattern OPAQUE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
            private static final Pattern VERSION_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$");
            private static final Pattern SHA256 = Pattern.compile("^[a-f0-9]{64}$");
            private static final Pattern PROVENANCE = Pattern.compile("^fixture:[A-Za-z0-9][A-Za-z0-9._:/-]{0,250}$");
            private static final String RENDER_OPERATION = "media.operation.action.submit-render";
            private static final String RENDER_PURPOSE = "media.recording.render";
            private static final String NOT_APPLICABLE_HUMAN_CONSENT = "NOT_APPLICABLE_HUMAN_CONSENT";

            private CanonicalRenderBinding {
                sourceVersions = Set.copyOf(sourceVersions);
            }

            private static Optional<CanonicalRenderBinding> fromEnvironment() {
                String json = System.getenv(CANONICAL_RENDER_POLICY_BINDING_ENV);
                if (json == null || json.isEmpty() || json.length() > MAX_BINDING_BYTES) return Optional.empty();
                try {
                    Object parsed = RENDER_BINDING_JSON.readValue(json, new TypeReference<Object>() { });
                    if (!(parsed instanceof Map<?, ?> binding)) return Optional.empty();
                    requireExactKeys(binding, Set.of("schemaId", "tenantId", "principalId", "operation",
                            "purpose", "provenanceRef", "consentDisposition", "sourceVersions"));
                    if (!"media.test.canonical-render-policy-binding.v1".equals(binding.get("schemaId"))) {
                        return Optional.empty();
                    }
                    String tenantId = text(binding.get("tenantId"), OPAQUE_ID);
                    String principalId = text(binding.get("principalId"), OPAQUE_ID);
                    String operation = text(binding.get("operation"), null);
                    String purpose = text(binding.get("purpose"), null);
                    String provenanceRef = text(binding.get("provenanceRef"), PROVENANCE);
                    String consentDisposition = text(binding.get("consentDisposition"), null);
                    if (!RENDER_OPERATION.equals(operation) || !RENDER_PURPOSE.equals(purpose)
                            || !NOT_APPLICABLE_HUMAN_CONSENT.equals(consentDisposition)) {
                        return Optional.empty();
                    }
                    if (!(binding.get("sourceVersions") instanceof List<?> sourceValues)
                            || sourceValues.isEmpty() || sourceValues.size() > 256) {
                        return Optional.empty();
                    }
                    Set<SourceVersionBinding> sourceVersions = new HashSet<>();
                    for (Object sourceValue : sourceValues) {
                        if (!(sourceValue instanceof Map<?, ?> source)) return Optional.empty();
                        requireExactKeys(source, Set.of("artifactId", "versionId", "sha256"));
                        SourceVersionBinding exact = new SourceVersionBinding(
                                text(source.get("artifactId"), OPAQUE_ID),
                                text(source.get("versionId"), VERSION_ID),
                                text(source.get("sha256"), SHA256));
                        if (!sourceVersions.add(exact)) return Optional.empty();
                    }
                    return Optional.of(new CanonicalRenderBinding(tenantId, principalId, operation, purpose,
                            provenanceRef, consentDisposition, sourceVersions));
                } catch (Exception malformedBinding) {
                    // Misconfiguration disables this opt-in ALLOW; it never broadens the policy.
                    return Optional.empty();
                }
            }

            private boolean allows(PolicyEvaluationRequest request) {
                if (!tenantId.equals(request.tenantId()) || !principalId.equals(request.principalId())
                        || !"CALL_EXTERNAL".equals(request.actionClass())
                        || !"MEDIA_SOURCE_ARTIFACT".equals(request.targetType())
                        || !"HIGH".equals(request.criticality())
                        || !"IRREVERSIBLE".equals(request.reversibility())) {
                    return false;
                }
                Map<String, String> attributes = request.attributes();
                if (!operation.equals(attributes.get("operation"))
                        || !purpose.equals(attributes.get("purpose"))
                        || !provenanceRef.equals(attributes.get("provenanceRef"))
                        || !consentDisposition.equals(attributes.get("consentDisposition"))
                        || attributes.containsKey("consentReference")) {
                    return false;
                }
                return sourceVersions.contains(new SourceVersionBinding(
                        request.targetId(), attributes.get("sourceVersion"), attributes.get("sourceSha256")));
            }

            private static String text(Object value, Pattern pattern) {
                if (!(value instanceof String text) || text.isEmpty() || !text.equals(text.strip())
                        || pattern != null && !pattern.matcher(text).matches()) {
                    throw new IllegalArgumentException("Invalid canonical render fixture policy binding text");
                }
                return text;
            }

            private static void requireExactKeys(Map<?, ?> object, Set<String> expected) {
                if (object.size() != expected.size() || !object.keySet().equals(expected)) {
                    throw new IllegalArgumentException("Canonical render fixture policy binding has unknown fields");
                }
            }
        }
    }

    /** Explicit test-only admission of the synthetic PXD-291 fixture, never installed in product runtime. */
    public static final class Pxd291TestProfileAuthority implements MediaTranscodeProfileAuthority {
        private static final String CONFIGURATION = "sha256:" + "a".repeat(64);
        private static final String TARGET_SCHEMA = "sha256:" + "c".repeat(64);
        private static final long BYTE_LIMIT = 1_048_576;

        @Override public boolean ready() { return true; }

        @Override
        public Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            String expectedTenant = System.getenv("MEDIA_FIXTURE_TRANSCODE_TENANT_ID");
            String expectedPrincipal = System.getenv("MEDIA_FIXTURE_TRANSCODE_PRINCIPAL_ID");
            if (inputs == null || authenticated == null
                    || expectedTenant == null || !expectedTenant.equals(authenticated.tenantId())
                    || expectedPrincipal == null || !expectedPrincipal.equals(authenticated.principalId())
                    || !"media.dev.transcode.flac-8khz-mono".equals(inputs.profileId())
                    || !"1".equals(inputs.profileVersion())
                    || !"delivery-destination:media.dev.private-artifact-registration:1".equals(inputs.destinationRef())) {
                throw new SecurityException("test profile fixture only admits the exact synthetic PXD-291 request");
            }
            return new Decision(inputs.profileId(), inputs.profileVersion(), "codec@v1", "v1", "codec@v1",
                    CONFIGURATION, TARGET_SCHEMA, inputs.destinationRef(),
                    "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION", "test-only:pxd-291-profile-v1",
                    Instant.now().plus(Duration.ofHours(1)), BYTE_LIMIT, BYTE_LIMIT, 1, 1, 20_000);
        }

        @Override
        public Decision revalidate(Decision expected, MediaTranscodeSubmissionSnapshot.Inputs inputs,
                                   MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            Decision current = resolve(inputs, authenticated);
            if (expected == null || !expected.decisionRef().equals(current.decisionRef())
                    || !expected.configurationDigest().equals(current.configurationDigest())
                    || !expected.targetSchemaDigest().equals(current.targetSchemaDigest())) {
                throw new SecurityException("test profile fixture decision changed");
            }
            return current;
        }
    }

    /** Deterministic synthetic provider: it consumes no audio bytes and performs no external I/O. */
    public static final class Stt implements MediaProcessingProvider {
        @Override public String providerId() { return PROVIDER_ID; }
        @Override public String providerVersion() { return "fixture-v1"; }
        @Override public String modelVersion(JobType type) { return "synthetic-fixture-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
        @Override public Optional<MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
            return Optional.of(new MediaSpeechToTextAdmission.Profile(
                    PROVIDER_ID, "fixture-v1", PROFILE_ID, "v1", PROFILE_DIGEST,
                    MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED,
                    Set.of("en-US"), false,
                    MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND,
                    "test-fixture-only"));
        }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return -100; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(
                    new AssertionError("durable launcher dispatch must use processAttempt"));
        }
        @Override public CompletableFuture<ProviderSubmission> processAttempt(
                ProcessingContext context, ProviderAttemptContext attempt) {
            String text = "synthetic launcher transcript";
            String fingerprint = attempt.requestFingerprint();
            return CompletableFuture.completedFuture(new ProviderSubmission(
                    AttemptFinality.SUCCEEDED, "op-launcher-fixture", "receipt-launcher-fixture",
                    Map.of("text", text,
                            "semanticObservations", Map.of(
                                    "requestFingerprint", fingerprint,
                                    "glossaryApplication", Map.of("disposition", "NOT_REQUESTED"),
                                    "transcriptResponse", Map.of(
                                            "sourceArtifactVersionRef", context.artifact().version().value(),
                                            "requestFingerprint", fingerprint,
                                            "transcriptVersionRef", "transcript-launcher-fixture-v1",
                                            "glossaryDisposition", "NOT_REQUESTED",
                                            "transcriptText", text))),
                    "b".repeat(64), Instant.now()));
        }
    }

    /** Records only actual streaming-provider effects for isolated authorization-boundary integration tests. */
    public static final class StreamEffectProbe implements MediaStreamingProvider {
        public static final String PROVIDER_ID = "media-test-stream-effect-probe";
        public static final String EFFECT_PATH_ENV = "MEDIA_FIXTURE_STREAM_EFFECT_PATH";

        @Override public String providerId() { return PROVIDER_ID; }
        @Override public Set<StreamKind> capabilities() { return java.util.EnumSet.allOf(StreamKind.class); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 100; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            recordEffect("accept");
            return CompletableFuture.completedFuture(new StreamAck(
                    frame.sequence(), context.session().bufferedBytes() + frame.payload().length, false));
        }

        @Override public void closeSession(StreamContext context) {
            recordEffect("close");
        }

        private static void recordEffect(String effect) {
            String target = System.getenv(EFFECT_PATH_ENV);
            if (target == null || target.isBlank()) throw new IllegalStateException("STREAM_EFFECT_PATH_REQUIRED");
            try {
                Files.writeString(Path.of(target), effect + "\n", StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException failure) {
                throw new IllegalStateException("STREAM_EFFECT_RECORD_FAILED", failure);
            }
        }
    }

    /**
     * Process-boundary fixture that records dispatch entry and never fabricates provider finality.
     * The marker is test coordination only; it is not an external effect receipt.
     */
    public static final class BlockingTranscode implements MediaProcessingProvider {
        @Override public String providerId() { return BLOCKING_PROVIDER_ID; }
        @Override public String providerVersion() { return "fixture-v1"; }
        @Override public String modelVersion(JobType type) { return "process-recovery-fixture-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
        @Override public Optional<MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
            return Optional.of(new MediaSpeechToTextAdmission.Profile(
                    providerId(), providerVersion(), PROFILE_ID, "v1", PROFILE_DIGEST,
                    MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED,
                    Set.of("en-US"), false,
                    MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND,
                    "test-fixture-only"));
        }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return -100; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(
                    new AssertionError("durable process-recovery fixture must use processAttempt"));
        }

        @Override public CompletableFuture<ProviderSubmission> processAttempt(
                ProcessingContext context, ProviderAttemptContext attempt) {
            String markerValue = System.getenv("MEDIA_FIXTURE_PROVIDER_DISPATCH_MARKER");
            if (markerValue == null || markerValue.isBlank()) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("process-recovery fixture marker is required"));
            }
            try {
                Files.writeString(Path.of(markerValue),
                        attempt.requestId() + "," + attempt.attemptNumber() + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            return new CompletableFuture<>();
        }
    }

    /** Available alternate used to prove an ambiguous durable attempt is never silently replayed. */
    public static final class AvailableFallbackTranscode implements MediaProcessingProvider {
        @Override public String providerId() { return FALLBACK_PROVIDER_ID; }
        @Override public String providerVersion() { return "fixture-fallback-v1"; }
        @Override public String modelVersion(JobType type) { return "fixture-fallback-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
        @Override public Optional<MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
            return Optional.of(new MediaSpeechToTextAdmission.Profile(
                    providerId(), providerVersion(), PROFILE_ID, "v1", PROFILE_DIGEST,
                    MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED,
                    Set.of("en-US"), false,
                    MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND,
                    "test-fixture-only"));
        }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 100; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(
                    new AssertionError("durable fallback fixture must use processAttempt"));
        }
        @Override public CompletableFuture<ProviderSubmission> processAttempt(
                ProcessingContext context, ProviderAttemptContext attempt) {
            String markerValue = System.getenv("MEDIA_FIXTURE_FALLBACK_PROVIDER_MARKER");
            if (markerValue != null && !markerValue.isBlank()) {
                try {
                    Files.writeString(Path.of(markerValue), attempt.requestId() + "\n",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            }
            return CompletableFuture.completedFuture(new ProviderSubmission(
                    AttemptFinality.SUCCEEDED, "fallback-operation", "fallback-receipt",
                    Map.of("fixtureOutput", "fallback-must-not-run"), "c".repeat(64), Instant.now()));
        }
    }
}
