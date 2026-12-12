package com.ghatana.media.launcher;

import com.ghatana.governance.CompiledPolicy;
import com.ghatana.governance.PolicyAuditSink;
import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineImpl;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyRegistry;
import com.ghatana.governance.PolicySnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One launcher-owned Shared PolicyEngine with an exact owner-provisioned Media snapshot and durable audit sink.
 *
 * <p>The engine is deliberately absent when either input is absent or ambiguous. No local or fixture policy is
 * substituted. Both PostgreSQL authorization adapters receive this same engine and snapshot version; this object
 * alone closes the engine, executor, and sink after those adapters have stopped.</p>
 */
final class MediaSharedPolicyRuntime implements AutoCloseable {
    static final String SNAPSHOT_PATH_ENV = "MEDIA_POLICY_SNAPSHOT_PATH";
    static final String SNAPSHOT_SHA256_ENV = "MEDIA_POLICY_SNAPSHOT_SHA256";
    static final int MAX_SNAPSHOT_BYTES = 1_048_576;
    private static final String SNAPSHOT_SCHEMA = "media.policy-snapshot.v1";
    private static final String CANONICAL_RECORDING_RENDER_PURPOSE = "media.recording.render";
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);
    private static final Logger log = LoggerFactory.getLogger(MediaSharedPolicyRuntime.class);
    private static final ObjectMapper MAPPER = JsonMapper.builder(
            JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final PolicyEngine engine;
    private final PolicyRegistry registry;
    private final PolicyAuditSink auditSink;
    private final MediaPolicyAuditSinkHealth auditHealth;
    private final ExecutorService executor;
    private final String policyVersion;
    private final AtomicBoolean closed = new AtomicBoolean();

    private MediaSharedPolicyRuntime(
            PolicyEngine engine,
            PolicyRegistry registry,
            PolicyAuditSink auditSink,
            ExecutorService executor,
            String policyVersion) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.auditSink = Objects.requireNonNull(auditSink, "auditSink");
        this.auditHealth = (MediaPolicyAuditSinkHealth) auditSink;
        this.executor = Objects.requireNonNull(executor, "executor");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
    }

    /** Returns empty when no complete owner-provisioned snapshot/audit installation is present. */
    static Optional<MediaSharedPolicyRuntime> compose(Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        PreparedSnapshot prepared = prepareSnapshot(environment);
        if (prepared == null) return Optional.empty();

        final List<ServiceLoader.Provider<PolicyAuditSink>> providers;
        try {
            providers = ServiceLoader.load(PolicyAuditSink.class).stream().limit(2).toList();
        } catch (RuntimeException | ServiceConfigurationError invalidProvider) {
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=audit-provider-discovery-failed failureType={}",
                    invalidProvider.getClass().getSimpleName());
            return Optional.empty();
        }
        return create(prepared, providers);
    }

    /** Test seam; production discovers the one durable sink through its installed provider artifact. */
    static Optional<MediaSharedPolicyRuntime> compose(
            Map<String, String> environment, List<PolicyAuditSink> sinks) {
        Objects.requireNonNull(sinks, "sinks");
        PreparedSnapshot prepared = prepareSnapshot(environment);
        if (prepared == null) return Optional.empty();
        if (sinks.size() != 1) {
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=expected-exactly-one-audit-sink found={}",
                    sinks.size());
            return Optional.empty();
        }
        return create(prepared, sinks.getFirst());
    }

    private static Optional<MediaSharedPolicyRuntime> create(
            PreparedSnapshot prepared, List<ServiceLoader.Provider<PolicyAuditSink>> providers) {
        if (providers.size() != 1) {
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=expected-exactly-one-audit-sink found={}",
                    providers.size());
            return Optional.empty();
        }

        PolicyAuditSink sink;
        try {
            sink = providers.getFirst().get();
        } catch (RuntimeException | ServiceConfigurationError invalidProvider) {
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=audit-provider-creation-failed failureType={}",
                    invalidProvider.getClass().getSimpleName());
            return Optional.empty();
        }
        if (sink == null) return Optional.empty();
        return create(prepared, sink);
    }

    private static Optional<MediaSharedPolicyRuntime> create(PreparedSnapshot prepared, PolicyAuditSink sink) {
        if (sink == null) return Optional.empty();
        if (!(sink instanceof MediaPolicyAuditSinkHealth health)) {
            IllegalStateException failure = new IllegalStateException(
                    "Media policy audit sink does not expose readiness");
            closeSink(sink, failure);
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=audit-sink-health-contract-missing");
            return Optional.empty();
        }
        try {
            if (!health.auditReady()) {
                IllegalStateException failure = new IllegalStateException(
                        "Media policy audit sink is not ready");
                closeSink(sink, failure);
                log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=audit-sink-not-ready");
                return Optional.empty();
            }
        } catch (RuntimeException unavailable) {
            closeSink(sink, unavailable);
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=audit-sink-readiness-probe-failed failureType={}",
                    unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
        ExecutorService executor = null;
        PolicyEngine engine = null;
        try {
            executor = new ThreadPoolExecutor(
                    2,
                    2,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(256),
                    new PolicyThreadFactory(),
                    new ThreadPoolExecutor.AbortPolicy());
            engine = new PolicyEngineImpl(prepared.registry(), executor, sink, prepared.clock(),
                    () -> UUID.randomUUID().toString(), 64, PolicyEngineImpl.DEFAULT_MAX_VERIFICATION_AGE);
            if (!engine.isOpen() || !prepared.registry().snapshot().version().equals(prepared.snapshot().version())) {
                throw new IllegalStateException("Shared policy engine did not open on the configured snapshot");
            }
            return Optional.of(new MediaSharedPolicyRuntime(
                    engine, prepared.registry(), sink, executor, prepared.snapshot().version()));
        } catch (RuntimeException | ServiceConfigurationError failure) {
            RuntimeException cleanupFailure = failure instanceof RuntimeException runtimeFailure
                    ? runtimeFailure
                    : new IllegalStateException("Shared policy installation failed", failure);
            closeEngine(engine, cleanupFailure);
            closeExecutor(executor, cleanupFailure);
            closeSink(sink, cleanupFailure);
            if (failure instanceof IllegalArgumentException illegal) throw illegal;
            log.error("MEDIA_POLICY_RUNTIME_UNAVAILABLE reason=configuration-or-installation-failed failureType={}",
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static PreparedSnapshot prepareSnapshot(Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        String configuredPath = environment.getOrDefault(SNAPSHOT_PATH_ENV, "").trim();
        if (configuredPath.isEmpty()) return null;
        try {
            SnapshotDocument document = readSnapshot(
                    Path.of(configuredPath), environment.getOrDefault(SNAPSHOT_SHA256_ENV, ""));
            List<CompiledPolicy> policies = document.rules().stream()
                    .map(RuleDocument::compile)
                    .toList();
            validateAllowRules(policies);
            Clock clock = Clock.systemUTC();
            PolicyRegistry registry = new PolicyRegistry(clock);
            registry.replaceAll(policies, document.source(), document.version());
            PolicySnapshot snapshot = registry.snapshot();
            if (!snapshot.hasAuthority()) {
                throw new IllegalArgumentException("Media policy snapshot has no rules");
            }
            return new PreparedSnapshot(registry, snapshot, clock);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Media policy snapshot could not be read", failure);
        }
    }

    PolicyEngine engine() { return engine; }

    String policyVersion() { return policyVersion; }

    PolicySnapshot snapshot() { return registry.snapshot(); }

    boolean ready() {
        if (closed.get() || !engine.isOpen()) return false;
        PolicySnapshot current = registry.snapshot();
        if (!current.hasAuthority() || !current.version().equals(policyVersion)) return false;
        try { return auditHealth.auditReady(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        final PolicyEngineLifecycle.Result result;
        try {
            result = engine.close(CLOSE_TIMEOUT);
        } catch (RuntimeException closeFailure) {
            closed.set(false);
            throw closeFailure;
        }
        if (!result.isClosed()) {
            closed.set(false);
            throw new IllegalStateException("Shared policy engine did not reach CLOSED state");
        }
        RuntimeException failure = null;
        failure = closeExecutor(executor, failure);
        failure = closeSink(auditSink, failure);
        if (failure != null) {
            closed.set(false);
            throw failure;
        }
    }

    private static SnapshotDocument readSnapshot(Path path, String expectedSha256) throws IOException {
        if (!path.isAbsolute()) throw new IllegalArgumentException(SNAPSHOT_PATH_ENV + " must be absolute");
        if (expectedSha256 == null || !expectedSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(SNAPSHOT_SHA256_ENV + " must be a lowercase SHA-256 value");
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(SNAPSHOT_PATH_ENV + " must name a regular non-symlink file");
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_SNAPSHOT_BYTES + 1);
        }
        if (bytes.length == 0 || bytes.length > MAX_SNAPSHOT_BYTES) {
            throw new IllegalArgumentException("Media policy snapshot must be nonempty and at most 1 MiB");
        }
        String actual = sha256(bytes);
        if (!MessageDigest.isEqual(HexFormat.of().parseHex(actual), HexFormat.of().parseHex(expectedSha256))) {
            throw new IllegalArgumentException("Media policy snapshot digest does not match the configured digest");
        }
        SnapshotDocument document = MAPPER.readValue(bytes, SnapshotDocument.class);
        if (document == null || !SNAPSHOT_SCHEMA.equals(document.schemaVersion())) {
            throw new IllegalArgumentException("Media policy snapshot schemaVersion is unsupported");
        }
        if (document.source() == null || document.source().isBlank()
                || document.version() == null || document.version().isBlank()
                || document.rules() == null || document.rules().isEmpty()) {
            throw new IllegalArgumentException("Media policy snapshot requires source, version, and rules");
        }
        return document;
    }

    /**
     * Prevent action-class-only ALLOW rules. Every ALLOW binds one tenant, principal, operation, and exact target.
     * Workspace binding is required for workspace-scoped targets. Processing source-use decisions bind exact source
     * and rights facts; project-bound decisions additionally bind the source and project workspace and exact
     * revision/timeline context on both the source and project policy requests.
     */
    private static void validateAllowRules(List<CompiledPolicy> policies) {
        for (CompiledPolicy policy : policies) {
            if (policy.outcome() != PolicyDecisionOutcome.ALLOW) continue;
            String targetType = policy.conditions().get("policyTargetType");
            String operation = policy.conditions().get("operation");
            String purpose = policy.conditions().get("purpose");
            boolean sourceUseTarget = "MEDIA_SOURCE_ARTIFACT".equals(targetType);
            boolean localReference = MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION
                    .equals(operation);
            boolean submitRender = MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION.equals(operation);
            boolean workspaceProcessing = submitRender
                    && MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE.equals(purpose);
            boolean canonicalRecordingProcessing = submitRender
                    && CANONICAL_RECORDING_RENDER_PURPOSE.equals(purpose);
            if (submitRender && !workspaceProcessing && !canonicalRecordingProcessing) {
                throw new IllegalArgumentException(
                        "Media submit-render ALLOW policy must bind an exact supported render purpose");
            }
            if (localReference
                    && !MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE.equals(purpose)) {
                throw new IllegalArgumentException(
                        "Media source-attach ALLOW policy must bind its exact attach purpose");
            }
            if (canonicalRecordingProcessing && !sourceUseTarget) {
                throw new IllegalArgumentException(
                        "Canonical recording processing ALLOW policy must bind an exact source artifact");
            }
            if (canonicalRecordingProcessing
                    && (!policy.applicableActionClasses().equals(List.of("CALL_EXTERNAL"))
                    || !policy.applicableCriticalities().equals(List.of("HIGH")))) {
                throw new IllegalArgumentException(
                        "Canonical recording processing ALLOW policy must bind CALL_EXTERNAL at HIGH criticality");
            }
            boolean projectBoundUse = localReference || workspaceProcessing;
            boolean jobReconciliation = MediaSharedJobReconciliationPolicy.OPERATION
                    .equals(policy.conditions().get("operation"));
            String consentOperation = policy.conditions().get("operation");
            boolean consentGrant = com.ghatana.media.runtime.MediaConsentAdministration.GRANT_OPERATION
                    .equals(consentOperation);
            boolean consentRevoke = com.ghatana.media.runtime.MediaConsentAdministration.REVOKE_OPERATION
                    .equals(consentOperation);
            boolean consentMutation = consentGrant || consentRevoke;
            if (consentMutation
                    && (!MediaSharedConsentPolicy.TARGET_TYPE.equals(targetType)
                    || !policy.applicableActionClasses().equals(List.of("WRITE_IRREVERSIBLE"))
                    || !policy.applicableCriticalities().equals(List.of("HIGH")))) {
                throw new IllegalArgumentException(
                        "Media consent ALLOW policy must bind an exact consent target and irreversible action");
            }
            if (projectBoundUse) {
                String expectedTargetType = sourceUseTarget ? "MEDIA_SOURCE_ARTIFACT" : "MEDIA_PROJECT";
                String expectedAction = sourceUseTarget
                        ? localReference || workspaceProcessing ? "READ" : "CALL_EXTERNAL"
                        : localReference ? "WRITE_REVERSIBLE" : "WRITE_IRREVERSIBLE";
                if (!expectedTargetType.equals(targetType)
                        || !policy.applicableActionClasses().equals(List.of(expectedAction))) {
                    throw new IllegalArgumentException(
                            "Media project-bound ALLOW policy must bind its exact target and effect action");
                }
            }
            if (jobReconciliation
                    && (!MediaSharedJobReconciliationPolicy.TARGET_TYPE.equals(targetType)
                    || !policy.applicableActionClasses().equals(List.of("WRITE_IRREVERSIBLE"))
                    || !policy.applicableCriticalities().equals(List.of("HIGH")))) {
                throw new IllegalArgumentException(
                        "Media job reconciliation ALLOW policy must bind its exact job and irreversible action");
            }
            Set<String> required = consentGrant
                    ? Set.of("actorPrincipalId", "operation", "policyTargetType", "policyTargetId",
                            "permission", "requestId", "requestFingerprint", "purposeSet", "regionSet",
                            "externalProcessingAllowed", "biometricProcessingAllowed", "expiresAt")
                    : consentRevoke
                            ? Set.of("actorPrincipalId", "operation", "policyTargetType", "policyTargetId",
                                    "permission", "requestId", "requestFingerprint", "consentRef",
                                    "consentVersion", "purposeSet", "regionSet", "externalProcessingAllowed",
                                    "biometricProcessingAllowed", "grantedAt", "expiresAt")
                    : jobReconciliation
                    ? Set.of("actorPrincipalId", "operation", "policyTargetType", "policyTargetId", "jobId",
                            "permission", "purpose")
                    : sourceUseTarget
                            ? Set.of("actorPrincipalId", "operation", "policyTargetType", "policyTargetId")
                            : Set.of("actorPrincipalId", "workspaceId", "operation", "policyTargetType", "policyTargetId");
            if (projectBoundUse) {
                java.util.Set<String> referenceContext = new java.util.HashSet<>(Set.of(
                        "effectMode", "workspaceId", "sourceWorkspaceId",
                        "projectWorkspaceId", "projectId",
                        "expectedHeadRevisionId", "projectRevisionId", "timelineId",
                        "timelineSemanticVersionId", "sourceVersion", "sourceSha256", "purpose",
                        "processingRegion", "providerRetention"));
                if (workspaceProcessing) referenceContext.addAll(Set.of("providerId", "providerVersion"));
                required = new java.util.HashSet<>(required);
                required.addAll(referenceContext);
            }
            if (policy.tenantScopes().size() != 1 || policy.tenantScopes().contains("*")
                    || policy.applicableActionClasses().isEmpty()
                    || policy.applicableCriticalities().isEmpty()
                    || !policy.conditions().keySet().containsAll(required)) {
                String scope = jobReconciliation
                        ? "tenant, principal, operation, permission, purpose, and exact job"
                        : consentMutation
                                ? "tenant, principal, operation, permission, request, and exact consent scope"
                        : sourceUseTarget
                                ? "tenant, principal, operation, and exact target"
                                : "tenant, principal, workspace, operation, and exact target";
                throw new IllegalArgumentException("Media ALLOW policy must bind " + scope);
            }
            for (String key : required) {
                String value = policy.conditions().get(key);
                if (value == null || value.isBlank() || value.equals("*") || value.equals("?")) {
                    throw new IllegalArgumentException("Media ALLOW policy scope values must be exact and nonempty");
                }
            }
            if (jobReconciliation
                    && (!MediaSharedJobReconciliationPolicy.OPERATION.equals(policy.conditions().get("operation"))
                    || !MediaSharedJobReconciliationPolicy.TARGET_TYPE.equals(
                            policy.conditions().get("policyTargetType"))
                    || !MediaSharedJobReconciliationPolicy.PERMISSION.equals(policy.conditions().get("permission"))
                    || !MediaSharedJobReconciliationPolicy.PURPOSE.equals(policy.conditions().get("purpose"))
                    || !policy.conditions().get("policyTargetId").equals(policy.conditions().get("jobId")))) {
                throw new IllegalArgumentException(
                        "Media job reconciliation ALLOW policy must bind the exact operation, job, permission, and purpose");
            }
            if (sourceUseTarget) {
                Set<String> sourceScope = new java.util.HashSet<>(Set.of(
                        "sourceVersion", "sourceSha256", "purpose", "processingRegion", "providerRetention"));
                if (canonicalRecordingProcessing) {
                    sourceScope.addAll(Set.of("processingBoundary", "providerId", "providerVersion",
                            "provenanceRef", "revocationEpoch"));
                }
                if (projectBoundUse) {
                    sourceScope.addAll(Set.of("effectMode", "workspaceId", "sourceWorkspaceId",
                            "projectWorkspaceId", "projectId",
                            "expectedHeadRevisionId", "projectRevisionId", "timelineId",
                            "timelineSemanticVersionId"));
                    if (workspaceProcessing) sourceScope.addAll(Set.of("providerId", "providerVersion"));
                }
                if (!policy.conditions().keySet().containsAll(sourceScope)
                        || !(policy.conditions().containsKey("consentReference")
                        || policy.conditions().containsKey("consentDisposition"))) {
                    throw new IllegalArgumentException("Media source ALLOW policy must bind exact source, purpose, region, retention, and consent");
                }
                for (String key : sourceScope) {
                    String value = policy.conditions().get(key);
                    if (value == null || value.isBlank() || value.equals("*") || value.equals("?")) {
                        throw new IllegalArgumentException("Media source ALLOW policy scope values must be exact and nonempty");
                    }
                }
                if (projectBoundUse && !expectedEffectMode(localReference).equals(
                        policy.conditions().get("effectMode"))) {
                    throw new IllegalArgumentException("Media project-bound source policy must bind its exact effect mode");
                }
                String consentKey = policy.conditions().containsKey("consentReference")
                        ? "consentReference" : "consentDisposition";
                String consentValue = policy.conditions().get(consentKey);
                if (consentValue == null || consentValue.isBlank()
                        || consentValue.equals("*") || consentValue.equals("?")) {
                    throw new IllegalArgumentException("Media source ALLOW policy consent value must be exact and nonempty");
                }
            } else if (projectBoundUse) {
                if (!expectedEffectMode(localReference).equals(policy.conditions().get("effectMode"))) {
                    throw new IllegalArgumentException(
                            "Media project-bound project ALLOW policy must bind its exact effect mode");
                }
                Set<String> projectContext = Set.of("effectMode", "workspaceId", "sourceWorkspaceId",
                        "projectWorkspaceId", "projectId", "expectedHeadRevisionId", "projectRevisionId",
                        "timelineId", "timelineSemanticVersionId", "sourceVersion", "sourceSha256", "purpose",
                        "processingRegion", "providerRetention");
                if (workspaceProcessing) {
                    java.util.HashSet<String> exactContext = new java.util.HashSet<>(projectContext);
                    exactContext.addAll(Set.of("providerId", "providerVersion"));
                    projectContext = Set.copyOf(exactContext);
                }
                if (!policy.conditions().keySet().containsAll(projectContext)) {
                    throw new IllegalArgumentException(
                            "Media project ALLOW policy must bind exact source and project context");
                }
                for (String key : projectContext) {
                    String value = policy.conditions().get(key);
                    if (value == null || value.isBlank() || value.equals("*") || value.equals("?")) {
                        throw new IllegalArgumentException(
                                "Media project ALLOW policy scope values must be exact and nonempty");
                    }
                }
                String consentKey = policy.conditions().containsKey("consentReference")
                        ? "consentReference" : "consentDisposition";
                String consentValue = policy.conditions().get(consentKey);
                if (consentValue == null || consentValue.isBlank()
                        || consentValue.equals("*") || consentValue.equals("?")) {
                    throw new IllegalArgumentException(
                            "Media local-reference project ALLOW policy must bind exact consent evidence");
                }
            }
        }
    }

    private static String expectedEffectMode(boolean localReference) {
        return localReference ? "LOCAL_METADATA_REFERENCE" : "WORKSPACE_BOUND_PROCESSING";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static RuntimeException closeEngine(PolicyEngine engine, RuntimeException primary) {
        if (engine == null) return primary;
        try { engine.close(CLOSE_TIMEOUT); }
        catch (RuntimeException failure) {
            if (primary == null) return failure;
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private static RuntimeException closeExecutor(ExecutorService executor, RuntimeException primary) {
        if (executor == null) return primary;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("Shared policy executor did not terminate");
                }
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            if (primary == null) return new IllegalStateException("Interrupted closing Shared policy executor", interrupted);
            primary.addSuppressed(interrupted);
        } catch (RuntimeException failure) {
            if (primary == null) return failure;
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private static RuntimeException closeSink(PolicyAuditSink sink, RuntimeException primary) {
        if (!(sink instanceof AutoCloseable closeable)) return primary;
        try { closeable.close(); }
        catch (Exception failure) {
            if (primary == null) return new IllegalStateException("Shared policy audit sink close failed", failure);
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private record PreparedSnapshot(PolicyRegistry registry, PolicySnapshot snapshot, Clock clock) { }

    private record SnapshotDocument(String schemaVersion, String source, String version, List<RuleDocument> rules) { }

    private record RuleDocument(
            String id,
            String name,
            int priority,
            List<String> applicableActionClasses,
            List<String> applicableCriticalities,
            List<String> tenantScopes,
            String decision,
            Map<String, String> conditions,
            boolean enabled) {
        private CompiledPolicy compile() {
            return new CompiledPolicy(id, name, priority, applicableActionClasses, applicableCriticalities,
                    tenantScopes, PolicyDecisionOutcome.from(decision), conditions, enabled);
        }
    }

    private static final class PolicyThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "media-shared-policy-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
