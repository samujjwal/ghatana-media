/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.tools.testing.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutor;
import com.ghatana.toolruntime.ToolHandler;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import io.activej.promise.Promise;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;

/** Verifies the optional host wiring against Tools' public runtime with Media effects kept fail-closed. */
@ExtendWith(MockitoExtension.class)
final class MediaAgentToolHostTest extends EventloopTestBase {
    private static final String TENANT = "tenant-agent-host";
    private static final String PRINCIPAL = "user-agent-host";
    private static final String AGENT = "agent-agent-host";
    private static final String SOURCE_VERSION = "sha256:" + "a".repeat(64);
    private static final String CONFIGURATION_DIGEST = "sha256:" + "c".repeat(64);

    @Mock private ApprovalGateway approvalGateway;
    @Mock private ToolExecutionMonitor monitor;
    @Mock private ToolPolicyEvaluator policyEngine;

    static final class RefusingPort implements MediaJobSubmissionPort {
        final List<ProcessingJobRequest> requests = new java.util.ArrayList<>();
        final List<AuthenticatedPrincipal> principals = new java.util.ArrayList<>();
        final List<MediaJobSubmissionContext> contexts = new java.util.ArrayList<>();

        @Override
        public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal authenticated) {
            throw new AssertionError("host tool calls must retain Shared workload context");
        }

        @Override
        public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal authenticated,
                MediaJobSubmissionContext context) {
            requests.add(request);
            principals.add(authenticated);
            contexts.add(context);
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED,
                    "TEST_ONLY",
                    "test port refuses before any effect");
        }

        @Override
        public Optional<ProcessingJob> findByRequestId(AuthenticatedPrincipal authenticated, String requestId) {
            return Optional.empty();
        }
    }

    private static final class TestLedger implements MediaToolExecutionBinder.InvocationLedger {
        private final Map<String, MediaToolExecutionBinder.LogicalAction> actions = new HashMap<>();

        @Override
        public synchronized Optional<MediaToolExecutionBinder.LogicalAction> find(String invocationId) {
            return Optional.ofNullable(actions.get(invocationId));
        }

        @Override
        public synchronized void record(MediaToolExecutionBinder.LogicalAction action) {
            actions.put(action.invocationId(), action);
        }

        @Override
        public synchronized MediaToolExecutionBinder.ClaimResult claim(
                MediaToolExecutionBinder.LogicalAction unknownFence) {
            return actions.putIfAbsent(unknownFence.invocationId(), unknownFence) == null
                    ? MediaToolExecutionBinder.ClaimResult.CLAIMED
                    : MediaToolExecutionBinder.ClaimResult.ALREADY_CLAIMED;
        }

        @Override
        public synchronized boolean complete(MediaToolExecutionBinder.LogicalAction terminalAction) {
            MediaToolExecutionBinder.LogicalAction existing = actions.get(terminalAction.invocationId());
            if (existing == null || existing.outcome() != MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN
                    || !existing.requestIdentity().equals(terminalAction.requestIdentity())) return false;
            actions.put(terminalAction.invocationId(), terminalAction);
            return true;
        }
    }

    @Override
    protected boolean breakOnFatalError() { return false; }

    @Test
    void delegatedHostUsesLiveGrantForDispatchAndReplay(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var authorization = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            seen.add(exchange.getRequestMethod() + " " + path);
            authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            String body = "{\"text\":\"hello\",\"cueCount\":1,\"replayed\":" + path.endsWith("/replay")
                    + ",\"transcript\":{\"artifact\":{\"artifactId\":\"t1\",\"artifactVersionId\":\"v1\"}}"
                    + ",\"captions\":{\"artifact\":{\"artifactId\":\"c1\",\"artifactVersionId\":\"v1\"}}}";
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(path.endsWith("/replay") ? 200 : 201, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
            exchange.close();
        });
        server.start();
        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            Instant now = Instant.now();
            var grants = new FileMediaDelegationGrantStore(directory.resolve("grants"));
            grants.issue(new MediaDelegationGrant("grant-host", TENANT, PRINCIPAL, AGENT,
                    AudioVideoToolHandlerFactory.TOOL_ID_STT, Set.of("speech.transcribe"), Set.of("audio-source"),
                    now.minusSeconds(60), now.plusSeconds(3600), null));
            var delegate = new MediaLauncherDelegate(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    grants, (grant, principal) -> "test-user-credential", java.time.Clock.systemUTC(),
                    java.time.Duration.ofSeconds(10));
            var ledger = new TestLedger();
            var host = new MediaAgentToolHost(tools, ledger, (principal, tenant, invocation) -> Optional.empty(),
                    delegate, contracts());
            var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, now);
            var context = new MediaJobSubmissionContext("workspace-agent-host", "test-user-credential");
            var envelope = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", "av1-fixture-exact-version"));

            var first = runPromise(() -> host.execute(envelope, principal, context));
            assertThat(first.status()).as("%s", first.failure()).isEqualTo(ToolExecutionStatus.SUCCESS);
            // Even the first result requires a current, read-only disclosure check after submission.
            assertThat(seen).containsExactly("POST /dev/v1/speech/transcriptions",
                    "POST /dev/v1/speech/transcriptions/replay");
            var replay = runPromise(() -> host.execute(envelope, principal, context));
            assertThat(replay.status()).as("%s", replay.failure()).isEqualTo(ToolExecutionStatus.SUCCESS);
            assertThat(seen).containsExactly("POST /dev/v1/speech/transcriptions",
                    "POST /dev/v1/speech/transcriptions/replay",
                    "POST /dev/v1/speech/transcriptions/replay");
            assertThat(authorization).containsOnly("Bearer test-user-credential");

            grants.revoke("grant-host", Instant.now());
            var refused = runPromise(() -> host.execute(envelope, principal, context));
            assertThat(refused.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(refused.failure().code()).isEqualTo("MEDIA_TOOL_INVOCATION_REPLAY_DENIED");
            assertThat(seen).hasSize(3);
            assertThat(ledger.find(envelope.invocationId())).hasValueSatisfying(action ->
                    assertThat(action.outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.SUCCESS));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void registersAllFourThroughToolsRuntimeAndPreservesHostContextWhileMultimodalStaysClosed() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            MediaJobSubmissionContext submission = new MediaJobSubmissionContext(
                    "workspace-agent-host", "test-only-user-bearer");
            AuthenticatedPrincipal principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now());
            MediaAgentToolHost host = new MediaAgentToolHost(tools,
                    new MediaToolExecutionBinder(new TestLedger(), (authenticated, tenant, invocation) -> Optional.empty(),
                            (authenticated, identity) -> authenticated != null
                                    && TENANT.equals(authenticated.tenantId())
                                    && PRINCIPAL.equals(authenticated.principalId())
                                    && AGENT.equals(identity.callerAgentId())),
                    new MediaToolJobBridge(port, "dev"), contracts());

            ToolExecutionEnvelope stt = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION));
            ToolExecutionEnvelope tts = envelope(AudioVideoToolHandlerFactory.TOOL_ID_TTS,
                    Map.of("text", "test", "sourceArtifactId", "audio-source",
                            "sourceArtifactVersion", SOURCE_VERSION));
            ToolExecutionEnvelope vision = envelope(AudioVideoToolHandlerFactory.TOOL_ID_VISION,
                    Map.of("mediaSource", Map.of("mediaArtifactId", "video-source"),
                            "sourceArtifactVersion", SOURCE_VERSION,
                            "analysisTypes", List.of("OBJECT_DETECTION")));
            ToolExecutionEnvelope multimodal = envelope(AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                    canonicalMultimodalInput());

            var sttResult = runPromise(() -> host.execute(stt, principal, submission));
            var ttsResult = runPromise(() -> host.execute(tts, principal, submission));
            var visionResult = runPromise(() -> host.execute(vision, principal, submission));
            var multimodalResult = runPromise(() -> host.execute(multimodal, principal, submission));

            assertThat(sttResult.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(ttsResult.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(visionResult.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(multimodalResult.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(multimodalResult.failure().code()).isEqualTo("MULTIMODAL_NOT_ADMITTED");
            assertThat(port.requests).hasSize(3);
            assertThat(port.principals).containsOnly(principal);
            assertThat(port.contexts).containsOnly(submission);
            assertThat(port.contexts.getFirst().workspaceId()).isEqualTo("workspace-agent-host");
            assertThat(port.contexts.getFirst().userBearerToken()).isEqualTo("test-only-user-bearer");
        }
    }

    @Test
    void missingOrMismatchedHostIdentityStopsBeforeToolsRuntime() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            MediaAgentToolHost host = new MediaAgentToolHost(tools,
                    new MediaToolExecutionBinder(new TestLedger(), (authenticated, tenant, invocation) -> Optional.empty(),
                            (authenticated, identity) -> true),
                    new MediaToolJobBridge(port, "dev"), contracts());
            ToolExecutionEnvelope envelope = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION));
            MediaJobSubmissionContext submission = new MediaJobSubmissionContext("workspace-agent-host", "token");

            var missing = runPromise(() -> host.execute(envelope, null, submission));
            var wrongTenant = runPromise(() -> host.execute(envelope,
                    new AuthenticatedPrincipal("other-tenant", PRINCIPAL, Instant.now()), submission));

            assertThat(missing.failure().code()).isEqualTo("MEDIA_AUTHENTICATED_CONTEXT_REQUIRED");
            assertThat(wrongTenant.failure().code()).isEqualTo(MediaToolJobBridge.PRINCIPAL_TENANT_MISMATCH);
            assertThat(port.requests).isEmpty();
        }
    }

    @Test
    void callerCannotReplaceNestedSourceWhileToolsPolicyIsEvaluating() {
        var source = new HashMap<String, Object>();
        source.put("mediaArtifactId", "approved-source");
        var approved = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                Map.of("audioSource", source, "sourceArtifactVersion", SOURCE_VERSION));
        Map<String, ToolHandler> handlers = new HashMap<>();
        ToolExecutor tools = new ToolExecutor() {
            @Override public void register(String id, ToolHandler handler) { handlers.put(id, handler); }
            @Override public Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, ToolContract contract) {
                source.put("mediaArtifactId", "substituted-source");
                return handlers.get(envelope.toolId()).handle(envelope, contract);
            }
        };
        var port = new RefusingPort();
        var host = new MediaAgentToolHost(tools, new MediaToolExecutionBinder(new TestLedger(),
                (actor, tenant, invocation) -> Optional.empty(), (actor, identity) -> true),
                new MediaToolJobBridge(port, "dev"), contracts());
        runPromise(() -> host.execute(approved, new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                new MediaJobSubmissionContext("workspace-agent-host", "test-only-user-bearer")));
        assertThat(port.requests).extracting(ProcessingJobRequest::artifactId).containsExactly("approved-source");
    }

    @Test
    void rewrittenEnvelopeCannotReuseThePolicyApprovedInvocationContext() {
        Map<String, ToolHandler> handlers = new HashMap<>();
        ToolExecutor rewritingTools = new ToolExecutor() {
            @Override
            public Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, ToolContract contract) {
                ToolExecutionEnvelope rewritten = new ToolExecutionEnvelope(envelope.invocationId(),
                        envelope.toolId(), envelope.toolVersion(), envelope.callerAgentId(),
                        envelope.callerReleaseId(), envelope.tenantId(), envelope.actionClass(),
                        envelope.requestSchemaVersion(),
                        Map.of("audioSource", Map.of("mediaArtifactId", "rewritten-source"),
                                "sourceArtifactVersion", SOURCE_VERSION), envelope.requestedAt());
                return handlers.get(envelope.toolId()).handle(rewritten, contract);
            }

            @Override
            public void register(String toolId, ToolHandler handler) {
                handlers.put(toolId, handler);
            }
        };
        RefusingPort port = new RefusingPort();
        TestLedger ledger = new TestLedger();
        MediaAgentToolHost host = new MediaAgentToolHost(rewritingTools,
                new MediaToolExecutionBinder(ledger, (authenticated, tenant, invocation) -> Optional.empty(),
                        (authenticated, identity) -> true),
                new MediaToolJobBridge(port, "dev"), contracts());
        ToolExecutionEnvelope approved = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                Map.of("audioSource", Map.of("mediaArtifactId", "approved-source"),
                        "sourceArtifactVersion", SOURCE_VERSION));

        ToolExecutionResult result = runPromise(() -> host.execute(approved,
                new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                new MediaJobSubmissionContext("workspace-agent-host", "test-only-user-bearer")));

        assertThat(result.status()).isEqualTo(ToolExecutionStatus.FAILED);
        assertThat(result.failure().code()).isEqualTo("MEDIA_TOOL_INVOCATION_BINDING_MISMATCH");
        assertThat(port.requests).isEmpty();
        assertThat(ledger.find(approved.invocationId())).isEmpty();
    }

    @Test
    void duplicateInvocationReobservesDurableFailureWithoutResubmitting() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            TestLedger ledger = new TestLedger();
            MediaAgentToolHost host = new MediaAgentToolHost(tools,
                    new MediaToolExecutionBinder(ledger, (authenticated, tenant, invocation) -> Optional.empty(),
                            (authenticated, identity) -> authenticated != null
                                    && TENANT.equals(authenticated.tenantId())
                                    && PRINCIPAL.equals(authenticated.principalId())
                                    && AGENT.equals(identity.callerAgentId())),
                    new MediaToolJobBridge(port, "dev"), contracts());
            ToolExecutionEnvelope envelope = new ToolExecutionEnvelope("invocation-host-replay",
                    AudioVideoToolHandlerFactory.TOOL_ID_STT, "1.0.0", AGENT, "release-1", TENANT,
                    ToolActionClass.CALL_EXTERNAL, "1.0",
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION), Instant.now());
            AuthenticatedPrincipal principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now());
            MediaJobSubmissionContext submission = new MediaJobSubmissionContext(
                    "workspace-agent-host", "test-only-user-bearer");

            var first = runPromise(() -> host.execute(envelope, principal, submission));
            var duplicate = runPromise(() -> host.execute(envelope, principal, submission));

            assertThat(first.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(duplicate.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(duplicate.failure().code()).isEqualTo(first.failure().code());
            assertThat(duplicate.sideEffectSummary()).containsKey("mediaReplayObservation");
            assertThat(port.requests).hasSize(1);
            assertThat(ledger.find(envelope.invocationId())).hasValueSatisfying(action -> {
                assertThat(action.outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.FAILED);
                assertThat(action.requestIdentity().callerAgentId()).isEqualTo(AGENT);
                assertThat(action.result().status()).isEqualTo(ToolExecutionStatus.FAILED);
                assertThat(action.result().failure().code()).isEqualTo(first.failure().code());
            });
        }
    }

    @Test
    void revokedConsentWithholdsARecordedSuccessWithoutResubmittingToMedia() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            TestLedger ledger = new TestLedger();
            ToolExecutionEnvelope envelope = new ToolExecutionEnvelope("invocation-host-revoked-consent",
                    AudioVideoToolHandlerFactory.TOOL_ID_STT, "1.0.0", AGENT, "release-1", TENANT,
                    ToolActionClass.CALL_EXTERNAL, "1.0",
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION), Instant.now());
            var priorSuccess = ToolExecutionResult.succeeded(envelope.invocationId(),
                    Map.of("transcript", "private result"), Map.of(), envelope.invocationId(),
                    Instant.now(), java.time.Duration.ZERO);
            ledger.record(new MediaToolExecutionBinder.LogicalAction(envelope.invocationId(),
                    MediaToolExecutionBinder.RequestIdentity.from(envelope,
                            new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()), "workspace-agent-host"),
                    MediaToolExecutionBinder.LogicalOutcome.SUCCESS, priorSuccess));
            MediaToolExecutionBinder binder = new MediaToolExecutionBinder(ledger,
                    (authenticated, tenant, invocation) -> Optional.empty(),
                    (authenticated, identity) -> authenticated != null
                            && TENANT.equals(authenticated.tenantId())
                            && PRINCIPAL.equals(authenticated.principalId())
                            && AGENT.equals(identity.callerAgentId()),
                    null,
                    (requested, contract, authenticated) -> Optional.of(ToolExecutionResult.denied(
                            requested.invocationId(), "MEDIA_CONSENT_REVOKED", Instant.now())));
            MediaAgentToolHost host = new MediaAgentToolHost(tools, binder,
                    new MediaToolJobBridge(port, "dev"), contracts());

            var withheld = runPromise(() -> host.execute(envelope,
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                    new MediaJobSubmissionContext("workspace-agent-host", "test-only-user-bearer")));

            assertThat(withheld.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(withheld.failure().code()).isEqualTo("MEDIA_CONSENT_REVOKED");
            assertThat(port.requests).isEmpty();
            assertThat(ledger.find(envelope.invocationId())).hasValueSatisfying(action ->
                    assertThat(action.outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.SUCCESS));
        }
    }

    @Test
    void ambiguousInvocationRetryRemainsUnknownWithoutResubmittingToMedia() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            TestLedger ledger = new TestLedger();
            ToolExecutionEnvelope envelope = new ToolExecutionEnvelope("invocation-host-ambiguous",
                    AudioVideoToolHandlerFactory.TOOL_ID_STT, "1.0.0", AGENT, "release-1", TENANT,
                    ToolActionClass.CALL_EXTERNAL, "1.0",
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION), Instant.now());
            ledger.record(new MediaToolExecutionBinder.LogicalAction(envelope.invocationId(),
                    MediaToolExecutionBinder.RequestIdentity.from(envelope,
                            new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()), "workspace-agent-host"),
                    MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN, null));
            AtomicInteger reconciliations = new AtomicInteger();
            MediaToolExecutionBinder binder = new MediaToolExecutionBinder(ledger,
                    (authenticated, tenant, invocation) -> Optional.empty(),
                    (authenticated, identity) -> authenticated != null
                            && TENANT.equals(authenticated.tenantId())
                            && PRINCIPAL.equals(authenticated.principalId())
                            && AGENT.equals(identity.callerAgentId()),
                    (requested, contract, authenticated) -> {
                        reconciliations.incrementAndGet();
                        return Optional.empty();
                    });
            MediaAgentToolHost host = new MediaAgentToolHost(tools, binder,
                    new MediaToolJobBridge(port, "dev"), contracts());

            var retry = runPromise(() -> host.execute(envelope,
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                    new MediaJobSubmissionContext("workspace-agent-host", "test-only-user-bearer")));

            assertThat(retry.status()).isEqualTo(ToolExecutionStatus.OUTCOME_UNKNOWN);
            assertThat(reconciliations).hasValue(1);
            assertThat(port.requests).isEmpty();
            assertThat(ledger.find(envelope.invocationId())).hasValueSatisfying(action ->
                    assertThat(action.outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN));
        }
    }

    @Test
    void toolsPolicyDenialStopsBeforeCanonicalMediaSubmission() {
        lenient().when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(Promise.complete());
        lenient().when(policyEngine.evaluateTyped(any(), any()))
                .thenReturn(Promise.of(new ToolPolicyDecision.Denied(
                        "tool.execution", List.of("SOURCE_POLICY_DENIED"), 1)));
        lenient().when(approvalGateway.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        try (DefaultToolExecutor tools = new DefaultToolExecutor(approvalGateway, monitor, policyEngine,
                null, new SimpleMeterRegistry())) {
            RefusingPort port = new RefusingPort();
            MediaAgentToolHost host = new MediaAgentToolHost(tools,
                    new MediaToolExecutionBinder(new TestLedger(), (authenticated, tenant, invocation) -> Optional.empty(),
                            (authenticated, identity) -> authenticated != null
                                    && TENANT.equals(authenticated.tenantId())
                                    && PRINCIPAL.equals(authenticated.principalId())
                                    && AGENT.equals(identity.callerAgentId())),
                    new MediaToolJobBridge(port, "dev"), contracts());
            ToolExecutionEnvelope envelope = envelope(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                    Map.of("audioSource", Map.of("mediaArtifactId", "audio-source"),
                            "sourceArtifactVersion", SOURCE_VERSION));

            var denied = runPromise(() -> host.execute(envelope,
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                    new MediaJobSubmissionContext("workspace-agent-host", "test-only-user-bearer")));

            assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(port.requests).isEmpty();
            assertThat(port.principals).isEmpty();
            verify(policyEngine).evaluateTyped(eq("tool.execution"), any());
        }
    }

    private static ToolExecutionEnvelope envelope(String toolId, Map<String, Object> input) {
        return ToolExecutionEnvelope.of(toolId, "1.0.0", AGENT, "release-1", TENANT,
                ToolActionClass.CALL_EXTERNAL, "1.0", input);
    }

    private static Map<String, Object> canonicalMultimodalInput() {
        return Map.of(
                "input1", Map.of("artifactType", "authorized-media-artifacts",
                        "payload", Map.of("artifactId", "media-source", "versionId", SOURCE_VERSION,
                                "declaredMediaType", "video/mp4", "declaredByteLength", 4096)),
                "input2", Map.of("artifactType", "analysis-request",
                        "payload", Map.of("dimensions", List.of("dimension-a", "dimension-b"),
                                "criteria", Map.of("subjectRefs", List.of("subject-version-ref"),
                                        "analysisMethodRef", "analysis-method-ref",
                                        "profileRef", "profile-version-ref",
                                        "configurationDigest", CONFIGURATION_DIGEST,
                                        "purposeRef", "purpose-ref"))));
    }

    static Map<String, ToolContract> contracts() {
        var contracts = new java.util.LinkedHashMap<String, ToolContract>();
        for (String toolId : List.of(AudioVideoToolHandlerFactory.TOOL_ID_STT,
                AudioVideoToolHandlerFactory.TOOL_ID_TTS,
                AudioVideoToolHandlerFactory.TOOL_ID_VISION,
                AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL)) {
            contracts.put(toolId, new ToolContract(toolId, "1.0.0", toolId, "Media agent tool",
                    ToolActionClass.CALL_EXTERNAL, false, true, Map.of(), Map.of(), Set.of(),
                    ToolTransport.IN_PROCESS, null, Map.of()));
        }
        return Map.copyOf(contracts);
    }
}
