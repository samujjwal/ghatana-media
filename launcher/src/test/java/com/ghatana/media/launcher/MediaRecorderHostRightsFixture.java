package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.StoreFactory;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Request;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Fixture scope only. Exact artifacts must still resolve at the real owner on every policy decision. */
final class MediaRecorderHostRightsFixture implements Authority {
    private final MediaArtifactStore artifacts;
    private final AuthenticatedPrincipal owner;
    private final Set<MediaArtifactVersionReference> sources;
    private final Map<String, Evidence> issued = new ConcurrentHashMap<>();
    private final Set<MediaArtifactVersionReference> revoked = ConcurrentHashMap.newKeySet();
    private final MediaRecorderRollbackFixture durableDecisions;

    MediaRecorderHostRightsFixture(MediaArtifactStore artifacts, AuthenticatedPrincipal owner,
                                    List<RenderSourceArtifactVersionRef> sources) {
        this(artifacts, owner, sources, null);
    }

    MediaRecorderHostRightsFixture(MediaArtifactStore artifacts, AuthenticatedPrincipal owner,
            List<RenderSourceArtifactVersionRef> sources, MediaRecorderRollbackFixture durableDecisions) {
        this.durableDecisions = durableDecisions;
        this.artifacts = artifacts;
        this.owner = owner;
        this.sources = sources.stream().map(source -> new MediaArtifactVersionReference(
                source.artifactId(), source.versionId())).collect(Collectors.toUnmodifiableSet());
    }

    static void addNativeFeedSettings(Map<String, String> environment) {
        environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_RECORDER_TEST_FEED_KEY");
        environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_RECORDER_TEST_REDACTION_KEY");
        environment.put("MEDIA_RECORDER_TEST_FEED_KEY", UUID.randomUUID().toString() + UUID.randomUUID());
        environment.put("MEDIA_RECORDER_TEST_REDACTION_KEY", UUID.randomUUID().toString() + UUID.randomUUID());
    }

    static MediaNativeLifecycleFeedService nativeFeed(Map<String, String> environment) {
        var factory = ServiceLoader.load(StoreFactory.class).stream().map(ServiceLoader.Provider::get)
                .filter(candidate -> candidate.factoryId().equals("postgresql-media-native-lifecycle-feed"))
                .findFirst().orElseThrow();
        return new MediaNativeLifecycleFeedService(factory.create(environment), FEED_POLICY);
    }

    // The isolated recorder HTTP host has a live workspace-selection store. Give it an
    // available, deny-only membership and lifecycle policy without consulting a real IdP.
    private static final DenyFeedPolicy FEED_POLICY = new DenyFeedPolicy();

    static MediaSharedWorkspaceMembership feedMembership(java.time.Clock clock) {
        return new MediaSharedWorkspaceMembership(FEED_POLICY, clock);
    }

    private static final class DenyFeedPolicy implements MediaNativeLifecycleFeedContracts.Policy,
            IdentityContinuationGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return isEnabled(); }
        @Override public AuthorizationDecision authorize(MediaNativeLifecycleFeedContracts.Operation operation,
                MediaNativeLifecycleFeedContracts.Scope scope, String targetScope) {
            return new AuthorizationDecision(AuthorizationStatus.DENY, "");
        }
        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId) {
            return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                    AuthGatewayClient.MembershipDecision.DENIED, null, List.of(), null, null));
        }
        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) { return Optional.empty(); }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            return Optional.empty();
        }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) { return Optional.empty(); }
    }

    @Override public String authorityId() {
        return durableDecisions == null ? "fixture-recorder-source-rights" : "postgresql-media-source-authorization";
    }
    @Override public boolean ready() { return true; }
    @Override public boolean productionEligible() { return false; }

    @Override public Decision resolve(Request request, AuthenticatedPrincipal actor) {
        if (!sameOwner(actor) || !owner.tenantId().equals(request.tenantId())
                || !owner.principalId().equals(request.principalId())
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(request.operation())
                || !"media.recording.render".equals(request.purpose())
                || !MediaDevCompositeRenderRuntime.ENGINE.equals(request.providerId())
                || request.processingBoundary() != ProcessingBoundary.LOCAL
                || !"local".equals(request.processingRegion()) || request.providerRetention() != ProviderDataRetention.NONE) {
            return refused();
        }
        var exact = new MediaArtifactVersionReference(request.artifactId(), request.sourceVersionId());
        var artifact = exactSource(exact);
        if (artifact == null || !request.sourceSha256().equals(artifact.sha256())
                || !request.sourceVersion().equals(artifact.version())) return refused();
        String id = "fixture-recorder-rights:" + UUID.randomUUID();
        Instant now = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        var evidence = new Evidence(authorityId(), id, owner.tenantId(), owner.principalId(), owner.principalId(),
                artifact.artifactId(), artifact.version(), artifact.sha256(), request.operation(), request.purpose(),
                request.providerId(), request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), Set.of(request.operation()), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                id, "fixture-render-policy", "fixture-policy-v1", SourceKind.ORIGINAL_NONHUMAN,
                HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", "fixture-exact-render-source-clock",
                0, now, Instant.ofEpochMilli(artifact.expiresAt().toEpochMilli()), artifact.versionId());
        if (durableDecisions != null) durableDecisions.persistDecision(evidence);
        issued.put(id, evidence);
        return new Decision(Status.ALLOWED, evidence);
    }

    @Override public Decision revalidate(Request request, Evidence expected, AuthenticatedPrincipal actor) {
        return expected != null && expected.matches(request) && expected.equals(issued.get(expected.decisionId()))
                ? current(expected, actor) : refused();
    }

    @Override public Decision revalidatePersistedDecision(SourceRightsDecisionRef reference, AuthenticatedPrincipal actor) {
        var evidence = issued.get(reference.decisionId());
        var exact = reference.exactSourceArtifactVersionRef();
        if (evidence == null || !reference.authorityId().equals(authorityId())
                || !exact.tenantId().equals(evidence.tenantId()) || !exact.artifactId().equals(evidence.artifactId())
                || !exact.versionId().equals(evidence.sourceVersionId()) || !reference.purpose().equals(evidence.purpose())
                || !reference.verifiedAt().equals(evidence.verifiedAt()) || !reference.expiresAt().equals(evidence.expiresAt())
                || reference.revocationEpoch() != evidence.revocationEpoch()) return refused();
        return current(evidence, actor);
    }

    private Decision current(Evidence evidence, AuthenticatedPrincipal actor) {
        if (!sameOwner(actor) || !evidence.expiresAt().isAfter(Instant.now())) return refused();
        var artifact = exactSource(new MediaArtifactVersionReference(evidence.artifactId(), evidence.sourceVersionId()));
        return artifact != null && artifact.sha256().equals(evidence.sourceSha256())
                ? new Decision(Status.ALLOWED, evidence) : refused();
    }

    void revokeSource(MediaArtifactVersionReference exact) {
        if (!sources.contains(exact)) throw new IllegalArgumentException("source is outside recorder fixture scope");
        revoked.add(exact);
    }

    private MediaArtifact exactSource(MediaArtifactVersionReference reference) {
        return sources.contains(reference) && !revoked.contains(reference) ? artifacts.artifact(owner.tenantId(), reference)
                .filter(artifact -> owner.principalId().equals(artifact.principalId())).orElse(null) : null;
    }

    private boolean sameOwner(AuthenticatedPrincipal actor) {
        return owner.tenantId().equals(actor.tenantId()) && owner.principalId().equals(actor.principalId());
    }

    private static Decision refused() {
        return new Decision(Status.DENIED, null);
    }
}
