/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionFailure;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.toolruntime.ToolExecutor;
import io.activej.promise.Promise;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * Optional Media-owned registration and authenticated invocation boundary for Media agent tools.
 *
 * <p>The supplied {@link ToolExecutor} remains the Tools-owned runtime and retains its configured policy,
 * approval and monitoring behavior. This host registers the four existing Media handlers and gives each call
 * host-derived principal, workspace and user bearer context. The factory uses either the canonical Media job
 * bridge or the explicitly grant-scoped launcher delegate. Current Media rights, profile, provider and
 * workload-delegation checks remain in the Media runtime.
 *
 * <p>The caller must supply the canonical {@link ToolContract}s from its trusted tool catalog. Contracts are
 * selected by tool ID inside this host, so invocation callers cannot weaken policy by supplying another contract.
 * The binder must be configured with the host's durable invocation ledger, fresh replay authorization and
 * read-only UNKNOWN reconciliation. The job bridge should use {@link RuntimeMediaJobSubmissionPort} over the
 * composed Media runtime.
 *
 * <p>This class composes a host boundary only. In particular, the existing multimodal handler remains
 * {@code MULTIMODAL_NOT_ADMITTED} until its source-defined owner resolvers and canonical result readback are
 * available.
 */
public final class MediaAgentToolHost {
    private static final List<String> TOOL_IDS = List.of(
            AudioVideoToolHandlerFactory.TOOL_ID_STT,
            AudioVideoToolHandlerFactory.TOOL_ID_TTS,
            AudioVideoToolHandlerFactory.TOOL_ID_VISION,
            AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL);
    private static final Set<String> TOOL_ID_SET = Set.copyOf(TOOL_IDS);

    private static final class InvocationContext {
        private final AuthenticatedPrincipal authenticated;
        private final MediaJobSubmissionContext submission;
        private final ToolExecutionEnvelope envelope;
        private final ToolContract contract;
        private final BiPredicate<ToolExecutionEnvelope, AuthenticatedPrincipal> currentDelegation;

        private InvocationContext(AuthenticatedPrincipal authenticated, MediaJobSubmissionContext submission,
                ToolExecutionEnvelope envelope, ToolContract contract,
                BiPredicate<ToolExecutionEnvelope, AuthenticatedPrincipal> currentDelegation) {
            this.authenticated = authenticated;
            this.submission = submission;
            this.envelope = envelope;
            this.contract = contract;
            this.currentDelegation = currentDelegation;
        }
    }

    private final ToolExecutor toolRuntime;
    private final Map<String, ToolContract> contracts;
    private final Map<String, AudioVideoToolHandlerFactory.AuthenticatedToolHandler> handlers;
    private final Map<String, InvocationContext> contexts = new ConcurrentHashMap<>();
    private final Set<String> activeInvocations = ConcurrentHashMap.newKeySet();

    /**
     * Registers Media's canonical tool handlers with the supplied Tools runtime.
     *
     * @param toolRuntime existing Tools-owned public runtime, already configured with its host policy and approvals
     * @param executionBinder durable invocation claim, current replay authorizer and UNKNOWN reconciler
     * @param jobBridge canonical Media job bridge over the composed Media runtime
     * @param canonicalContracts trusted catalog contracts for exactly the four Media tool IDs
     */
    public MediaAgentToolHost(
            ToolExecutor toolRuntime,
            MediaToolExecutionBinder executionBinder,
            MediaToolJobBridge jobBridge,
            Map<String, ToolContract> canonicalContracts) {
        this(toolRuntime, new AudioVideoToolHandlerFactory(
                Objects.requireNonNull(executionBinder, "executionBinder"),
                Objects.requireNonNull(jobBridge, "jobBridge")), canonicalContracts);
    }

    /**
     * Composes the grant-scoped launcher path with the same Tools policy and invocation boundary.
     * The delegate supplies live-grant authorization, read-only UNKNOWN reconciliation and replay
     * revalidation. Its credential source must resolve the authenticated user's own credential.
     */
    public MediaAgentToolHost(
            ToolExecutor toolRuntime,
            MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.MediaJobReadback jobReadback,
            MediaLauncherDelegate launcherDelegate,
            Map<String, ToolContract> canonicalContracts) {
        this(toolRuntime, delegatedFactory(ledger, jobReadback, launcherDelegate), canonicalContracts);
    }

    private static AudioVideoToolHandlerFactory delegatedFactory(
            MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.MediaJobReadback jobReadback,
            MediaLauncherDelegate launcherDelegate) {
        Objects.requireNonNull(launcherDelegate, "launcherDelegate");
        var binder = new MediaToolExecutionBinder(ledger, jobReadback, launcherDelegate.replayAuthorizer(),
                launcherDelegate.reconciler(), launcherDelegate.revalidator());
        return new AudioVideoToolHandlerFactory(binder, launcherDelegate);
    }

    private MediaAgentToolHost(ToolExecutor toolRuntime, AudioVideoToolHandlerFactory factory,
            Map<String, ToolContract> canonicalContracts) {
        this.toolRuntime = Objects.requireNonNull(toolRuntime, "toolRuntime");
        this.contracts = contracts(canonicalContracts);

        var registered = new java.util.LinkedHashMap<String, AudioVideoToolHandlerFactory.AuthenticatedToolHandler>();
        for (String toolId : TOOL_IDS) {
            AudioVideoToolHandlerFactory.AuthenticatedToolHandler handler = factory.createAuthenticated(toolId);
            registered.put(toolId, handler);
            toolRuntime.register(toolId, (envelope, contract) -> dispatch(toolId, handler, envelope, contract));
        }
        this.handlers = Map.copyOf(registered);
    }

    /**
     * Runs one invocation using identity and workspace context obtained by the trusted host.
     * Envelope actor and tenant values remain consistency fields; they never replace this principal.
     */
    public Promise<ToolExecutionResult> execute(
            ToolExecutionEnvelope envelope,
            AuthenticatedPrincipal authenticated,
            MediaJobSubmissionContext submissionContext) {
        return execute(envelope, authenticated, submissionContext, (request, principal) -> true);
    }

    // The authenticated transport can recheck a live delegation after Tools policy/approval waits.
    Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, AuthenticatedPrincipal authenticated,
            MediaJobSubmissionContext submissionContext,
            BiPredicate<ToolExecutionEnvelope, AuthenticatedPrincipal> currentDelegation) {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(currentDelegation, "currentDelegation");
        if (!handlers.containsKey(envelope.toolId())) return failure(envelope, "MEDIA_TOOL_NOT_REGISTERED");
        ToolContract contract = contracts.get(envelope.toolId());
        if (!contract.toolVersion().equals(envelope.toolVersion())
                || contract.actionClass() != envelope.actionClass()) {
            return failure(envelope, "MEDIA_TOOL_CONTRACT_MISMATCH");
        }
        if (authenticated == null || submissionContext == null) {
            return failure(envelope, "MEDIA_AUTHENTICATED_CONTEXT_REQUIRED");
        }
        if (!authenticated.tenantId().equals(envelope.tenantId())) {
            return failure(envelope, MediaToolJobBridge.PRINCIPAL_TENANT_MISMATCH);
        }
        // Freeze nested source selectors before Tools evaluates policy or waits for approval.
        // The envelope's own shallow copy would otherwise share caller-owned maps and lists.
        try {
            envelope = MediaToolExecutionBinder.snapshotEnvelope(envelope);
        } catch (IllegalArgumentException invalidInput) {
            return failure(envelope, "MEDIA_TOOL_INPUT_INVALID");
        }
        String invocationId = envelope.invocationId();
        if (!activeInvocations.add(invocationId)) {
            return failure(envelope, "MEDIA_TOOL_INVOCATION_IN_PROGRESS");
        }
        InvocationContext invocationContext = new InvocationContext(authenticated, submissionContext,
                envelope, contract, currentDelegation);
        if (contexts.putIfAbsent(invocationId, invocationContext) != null) {
            activeInvocations.remove(invocationId);
            return failure(envelope, "MEDIA_TOOL_INVOCATION_CONTEXT_UNAVAILABLE");
        }

        final Promise<ToolExecutionResult> result;
        try {
            result = Objects.requireNonNull(toolRuntime.execute(envelope, contract), "toolRuntime result");
        } catch (RuntimeException unavailable) {
            contexts.remove(invocationId, invocationContext);
            activeInvocations.remove(invocationId);
            return Promise.ofException(unavailable);
        }
        result.whenComplete((ignored, failure) -> {
            contexts.remove(invocationId, invocationContext);
            activeInvocations.remove(invocationId);
        });
        return result;
    }

    private Promise<ToolExecutionResult> dispatch(
            String registeredToolId,
            AudioVideoToolHandlerFactory.AuthenticatedToolHandler handler,
            ToolExecutionEnvelope envelope,
            ToolContract contract) {
        if (!registeredToolId.equals(envelope.toolId())) {
            return failure(envelope, "MEDIA_TOOL_REGISTRATION_MISMATCH");
        }
        InvocationContext context = contexts.get(envelope.invocationId());
        if (context == null) return failure(envelope, "MEDIA_AUTHENTICATED_CONTEXT_REQUIRED");
        // Tools policy and approval apply to the envelope/contract supplied to execute(). Bind the
        // registered handler invocation to those exact immutable values so a rewritten request
        // cannot reuse the approved invocation ID with different media, text, actor, or schema.
        if (!context.envelope.equals(envelope) || !context.contract.equals(contract)) {
            return failure(envelope, "MEDIA_TOOL_INVOCATION_BINDING_MISMATCH");
        }
        if (!context.authenticated.tenantId().equals(envelope.tenantId())) {
            return failure(envelope, MediaToolJobBridge.PRINCIPAL_TENANT_MISMATCH);
        }
        if (!delegationCurrent(context)) {
            return Promise.of(ToolExecutionResult.denied(envelope.invocationId(),
                    "MEDIA_DELEGATION_NOT_CURRENT", Instant.now()));
        }
        Instant started = Instant.now();
        return handler.handleWithSubmissionContext(
                context.envelope, context.contract, context.authenticated, context.submission)
                .then(result -> Promise.of(result), failure -> {
                    if (failure instanceof MediaToolExecutionBinder.InvocationReplayDeniedException
                            || failure instanceof MediaToolExecutionBinder.InvocationIdentityConflictException) {
                        return Promise.of(ToolExecutionResult.denied(envelope.invocationId(),
                                "MEDIA_TOOL_INVOCATION_REPLAY_DENIED", Instant.now()));
                    }
                    return Promise.ofException(failure);
                }).map(result -> {
                    // A long-running job or replay may finish after the delegation was revoked.
                    if (!delegationCurrent(context)) {
                        return ToolExecutionResult.denied(envelope.invocationId(),
                                "MEDIA_DELEGATION_NOT_CURRENT", Instant.now());
                    }
                    // A durable replay retains the original result in the ledger. Tools validates
                    // completion against this invocation's start, so report the time at which
                    // this host observed the replay while preserving its exact outcome and output.
                    if (result == null || !result.completedAt().isBefore(started)) return result;
                    Instant observed = Instant.now();
                    var summary = new java.util.LinkedHashMap<>(result.sideEffectSummary());
                    summary.put("mediaReplayObservation", Map.of(
                            "originalCompletedAt", result.completedAt().toString(), "observedAt", observed.toString()));
                    return new ToolExecutionResult(result.invocationId(), result.status(), result.output(),
                            result.policyDecision(), result.approvalDecision(), summary,
                            result.errorMessage(), result.correlationId(), observed, Duration.between(started, observed),
                            result.failure(), result.operationId(), result.attemptId());
                });
    }

    private static boolean delegationCurrent(InvocationContext context) {
        try {
            return context.currentDelegation.test(context.envelope, context.authenticated);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static Map<String, ToolContract> contracts(Map<String, ToolContract> supplied) {
        Objects.requireNonNull(supplied, "canonicalContracts");
        if (!supplied.keySet().equals(TOOL_ID_SET)) {
            throw new IllegalArgumentException("canonical contracts must contain exactly the four Media tool IDs");
        }
        var copy = new java.util.LinkedHashMap<String, ToolContract>();
        for (String toolId : TOOL_IDS) {
            ToolContract contract = Objects.requireNonNull(supplied.get(toolId), "contract " + toolId);
            if (!toolId.equals(contract.toolId())) {
                throw new IllegalArgumentException("canonical contract key does not match its tool ID");
            }
            copy.put(toolId, contract);
        }
        return Map.copyOf(copy);
    }

    private static Promise<ToolExecutionResult> failure(ToolExecutionEnvelope envelope, String code) {
        Instant now = Instant.now();
        return Promise.of(ToolExecutionResult.failed(envelope.invocationId(),
                new ToolExecutionFailure(ToolExecutionFailure.Kind.UNAVAILABLE,
                        ToolExecutionFailure.Stage.ADMISSION, code, false, now),
                envelope.invocationId(), now, Duration.ZERO));
    }
}
