/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.media.launcher;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder;
import com.ghatana.tools.testing.EventloopTestBase;
import io.activej.promise.Promise;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** IT-04 source-free checks for missing optional platform contracts. */
@Tag("integration")
class MediaOptionalPlatformBoundaryIT extends EventloopTestBase {

    @Test
    void absentActionPlaneInvocationLedgerReturnsExactUnavailableBeforeToolDispatch() {
        AtomicInteger handlerCalls = new AtomicInteger();
        MediaToolExecutionBinder.InvocationLedger absentOwnerLedger = new MediaToolExecutionBinder.InvocationLedger() {
            @Override public Optional<MediaToolExecutionBinder.LogicalAction> find(String invocationId) {
                return Optional.empty();
            }

            @Override public void record(MediaToolExecutionBinder.LogicalAction action) {
                throw new AssertionError("no local ledger may fabricate an Action Plane completion");
            }
        };
        var binder = new MediaToolExecutionBinder(absentOwnerLedger,
                (authenticated, tenant, invocation) -> Optional.empty(),
                (authenticated, identity) -> authenticated.tenantId().equals(identity.tenantId())
                        && authenticated.principalId().equals(identity.callerAgentId()));
        var envelope = ToolExecutionEnvelope.of("av.speech-to-text", "1.0.0", "caller-agent", null,
                "tenant-it04", ToolActionClass.CALL_EXTERNAL, "1.0", Map.of(
                        "audioSource", Map.of("mediaArtifactId", "synthetic-artifact"),
                        "languageCode", "en-US"));
        var contract = new ToolContract(envelope.toolId(), envelope.toolVersion(), "STT", "test",
                envelope.actionClass(), false, true, Map.of("type", "object"), Map.of("type", "object"),
                Set.of(), ToolTransport.IN_PROCESS, null, Map.of());

        var delegate = (com.ghatana.toolruntime.ToolHandler) (request, toolContract) -> {
            handlerCalls.incrementAndGet();
            return Promise.ofException(new IllegalStateException("tool must not run without the owner ledger"));
        };
        // Without a host-authenticated principal the binder fails closed before any claim or dispatch.
        assertThatThrownBy(() -> runPromise(() -> binder.execute(delegate, envelope, contract)))
                .isInstanceOf(MediaToolExecutionBinder.InvocationReplayDeniedException.class);
        assertThat(handlerCalls).hasValue(0);

        var principal = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                envelope.tenantId(), envelope.callerAgentId(), Instant.now());
        assertThatThrownBy(() -> runPromise(() -> binder.execute(delegate, envelope, contract, principal)))
                .isInstanceOf(MediaToolExecutionBinder.InvocationClaimUnavailableException.class)
                .hasMessage("durable invocation claim is unavailable");
        assertThat(handlerCalls).hasValue(0);
    }

    @Test
    void absentEventPlaneIsExplicitlyNotReadyAndNeverClaimsProductionEligibility() {
        try (MediaLifecyclePublisher publisher = MediaLifecyclePublisher.disabled()) {
            assertThat(publisher.publisherId()).isEqualTo("disabled");
            assertThat(publisher.ready()).isFalse();
            assertThat(publisher.productionEligible()).isFalse();
        }
    }

}
