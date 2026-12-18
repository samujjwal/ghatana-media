/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Adds workload and live delegation checks to the Tools server's own authorization.
 * Certificate pins select an agent release. They confer no tool permission.
 */
public final class MediaDelegatedGrpcAuthorization implements ServerInterceptor, GrpcServerAuthorization {
    /** Deployment-owned identity binding for a mutually authenticated client certificate. */
    public record AgentBinding(String agentId, String releaseId) {
        public AgentBinding {
            for (String value : java.util.List.of(agentId, releaseId)) {
                if (value.isBlank() || !value.equals(value.strip()) || value.length() > 512
                        || value.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("invalid agent binding");
                }
            }
        }
    }

    private final Context.Key<AgentBinding> peer = Context.key("media-authenticated-agent");
    private final Map<String, AgentBinding> bindings;
    private final MediaVerifiedSubmissionAuthority identities;
    private final GrpcServerAuthorization tools;
    private final MediaDelegationGrantStore grants;
    private final Clock clock;
    private final SourceVersionVerifier sourceVersions;

    @FunctionalInterface
    interface SourceVersionVerifier {
        boolean matches(AuthenticatedPrincipal actor, String artifactId, String digestVersion, String grantedVersionId);
    }

    public MediaDelegatedGrpcAuthorization(Map<String, AgentBinding> certificateSha256,
            MediaVerifiedSubmissionAuthority identities, GrpcServerAuthorization tools,
            MediaDelegationGrantStore grants, Clock clock) {
        this(certificateSha256, identities, tools, grants, clock, (actor, id, digest, version) -> false);
    }

    MediaDelegatedGrpcAuthorization(Map<String, AgentBinding> certificateSha256,
            MediaVerifiedSubmissionAuthority identities, GrpcServerAuthorization tools,
            MediaDelegationGrantStore grants, Clock clock, SourceVersionVerifier sourceVersions) {
        this.bindings = Map.copyOf(certificateSha256);
        if (bindings.isEmpty() || bindings.keySet().stream().anyMatch(key -> !key.matches("[a-f0-9]{64}"))) {
            throw new IllegalArgumentException("lowercase SHA-256 certificate bindings are required");
        }
        this.identities = Objects.requireNonNull(identities);
        this.tools = Objects.requireNonNull(tools);
        this.grants = Objects.requireNonNull(grants);
        this.clock = Objects.requireNonNull(clock);
        this.sourceVersions = Objects.requireNonNull(sourceVersions);
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        AgentBinding binding = null;
        try {
            var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session != null && session.getPeerCertificates().length > 0
                    && session.getPeerCertificates()[0] instanceof X509Certificate certificate) {
                String fingerprint = HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
                binding = bindings.get(fingerprint);
            }
        } catch (java.security.GeneralSecurityException | javax.net.ssl.SSLPeerUnverifiedException unavailable) {
            // An absent or unverifiable peer cannot select an agent identity.
        }
        if (binding == null) {
            call.close(Status.UNAUTHENTICATED.withDescription("MEDIA_AUTHENTICATED_AGENT_REQUIRED"), new Metadata());
            return new ServerCall.Listener<>() { };
        }
        return Contexts.interceptCall(Context.current().withValue(peer, binding), call, headers, next);
    }

    @Override
    public Decision authorize(ToolExecutionEnvelope envelope, Map<String, String> metadata) {
        AgentBinding agent = peer.get();
        var identity = identities.currentIdentity().orElse(null);
        if (agent == null || identity == null || !agent.agentId().equals(envelope.callerAgentId())
                || !agent.releaseId().equals(envelope.callerReleaseId())
                || !identity.tenantId().equals(envelope.tenantId())) {
            return new Denied("MEDIA_AGENT_IDENTITY_MISMATCH");
        }
        Decision decision = tools.authorize(envelope, metadata);
        if (!(decision instanceof Allowed allowed) || !identity.principalId().equals(allowed.principalId())) {
            return decision instanceof Denied denied ? denied : new Denied("MEDIA_TOOLS_IDENTITY_MISMATCH");
        }
        var principal = identity.toAuthenticatedPrincipal();
        return current(envelope, principal, null) ? allowed : new Denied("MEDIA_DELEGATION_NOT_CURRENT");
    }

    /** Rechecked at the handler boundary after any Tools policy or approval wait. */
    boolean current(ToolExecutionEnvelope envelope, AuthenticatedPrincipal principal, String workspace) {
        if (principal == null || !principal.tenantId().equals(envelope.tenantId())) return false;
        try {
            String operation;
            String source = null;
            String sourceVersion = null;
            boolean opaqueVersion = false;
            Map<String, Object> input = envelope.input();
            switch (envelope.toolId()) {
                case SpeechToTextToolHandler.TOOL_ID -> {
                    operation = MediaLauncherDelegate.Operation.SPEECH_TRANSCRIBE.lane();
                    source = AgentToolInput.sourceArtifactId(
                            AgentToolInput.source(input, "audioSource", "audioBytes", 20 * 1024 * 1024, false));
                    sourceVersion = AgentToolInput.sourceVersion(input);
                }
                case TextToSpeechToolHandler.TOOL_ID -> {
                    operation = MediaLauncherDelegate.Operation.SPEECH_SYNTHESIZE.lane();
                    if (input.containsKey("sourceArtifactId")) {
                        source = AgentToolInput.requiredString(input, "sourceArtifactId", 512);
                        sourceVersion = AgentToolInput.sourceVersion(input);
                    } else if (input.containsKey("sourceArtifactVersion")) return false;
                }
                case VisionAnalysisToolHandler.TOOL_ID -> {
                    operation = MediaLauncherDelegate.Operation.VISION_ANALYZE.lane();
                    source = AgentToolInput.sourceArtifactId(
                            AgentToolInput.source(input, "mediaSource", "imageBytes", 20 * 1024 * 1024, true));
                    sourceVersion = AgentToolInput.sourceVersion(input);
                }
                case MultimodalInferenceToolHandler.TOOL_ID -> {
                    var binding = MultimodalCanonicalRequestAdapter.map(envelope, input).binding();
                    operation = binding.getOperationRef();
                    source = binding.getSourceArtifactId();
                    sourceVersion = binding.getSourceVersionId();
                    opaqueVersion = true;
                }
                default -> { return false; }
            }
            Optional<MediaDelegationGrant> found = grants.findFor(envelope.tenantId(), principal.principalId(),
                    envelope.callerAgentId(), envelope.toolId());
            if (found.isEmpty()) return false;
            MediaDelegationGrant grant = found.get();
            Instant now = clock.instant();
            return grant.tenantId().equals(envelope.tenantId())
                    && grant.principalId().equals(principal.principalId())
                    && grant.agentId().equals(envelope.callerAgentId()) && grant.toolId().equals(envelope.toolId())
                    && !grant.isRevoked() && !now.isBefore(grant.issuedAt()) && now.isBefore(grant.expiresAt())
                    && grant.operations().contains(operation) && grant.workspaceId() != null
                    && (source == null || grant.sourceArtifactIds().contains(source))
                    && (grant.workspaceId() == null || workspace == null || grant.workspaceId().equals(workspace))
                    && (source == null || (grant.workspaceId() != null && sourceVersion != null
                        && grant.sourceArtifactVersionIds().containsKey(source)
                        && (opaqueVersion ? sourceVersion.equals(grant.sourceArtifactVersionIds().get(source))
                            : sourceVersions.matches(principal, source, sourceVersion,
                                    grant.sourceArtifactVersionIds().get(source)))));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
