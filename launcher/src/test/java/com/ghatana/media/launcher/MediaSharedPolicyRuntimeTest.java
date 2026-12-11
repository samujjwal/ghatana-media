package com.ghatana.media.launcher;

import com.ghatana.governance.PolicyAuditSink;
import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.security.identity.PrincipalIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaSharedPolicyRuntimeTest {
    private static final String VERSION = "media-dev-policy-v1";

    @Test
    void missingSnapshotOrAmbiguousAuditSinkNeverCreatesAnEngine(@TempDir Path directory) throws Exception {
        RecordingAuditSink sink = new RecordingAuditSink();
        assertThat(MediaSharedPolicyRuntime.compose(Map.of(), List.of(sink))).isEmpty();
        assertThat(sink.closeCount()).isZero();

        Map<String, String> configured = writeSnapshot(directory);
        assertThat(MediaSharedPolicyRuntime.compose(configured, List.of())).isEmpty();
        assertThat(MediaSharedPolicyRuntime.compose(configured, List.of(sink, new RecordingAuditSink())))
                .isEmpty();
        assertThat(sink.closeCount()).isZero();
    }

    @Test
    void attachSourcePolicyMustBindExactWorkspaceProjectRevisionAndTimelineContext(@TempDir Path directory)
            throws Exception {
        String sourceReadMissingContext = sourceUseSnapshot()
                .replace("CALL_EXTERNAL", "READ")
                .replace("SPEECH_TO_TEXT", MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION)
                .replace("development-transcription", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        String sourceWrongAction = sourceReadMissingContext.replace("\"READ\"", "\"CALL_EXTERNAL\"");
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, sourceWrongAction), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media project-bound ALLOW policy must bind its exact target and effect action");
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, sourceReadMissingContext), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media ALLOW policy must bind");

        String projectWriteMissingContext = """
                {
                  "schemaVersion": "media.policy-snapshot.v1",
                  "source": "owner-provisioned-media-development",
                  "version": "%s",
                  "rules": [{
                    "id": "project-write-missing-timeline-context",
                    "name": "Incomplete source reference project write",
                    "priority": 1,
                    "applicableActionClasses": ["WRITE_REVERSIBLE"],
                    "applicableCriticalities": ["HIGH"],
                    "tenantScopes": ["tenant-a"],
                    "decision": "ALLOW",
                    "conditions": {
                      "actorPrincipalId": "actor-a",
                      "operation": "%s",
                      "policyTargetType": "MEDIA_PROJECT",
                      "policyTargetId": "project-a",
                      "workspaceId": "workspace-a"
                    },
                    "enabled": true
                  }]
                }
                """.formatted(VERSION, MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, projectWriteMissingContext), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media ALLOW policy must bind");
        String projectWrongAction = projectWriteMissingContext.replace(
                "\"WRITE_REVERSIBLE\"", "\"WRITE_IRREVERSIBLE\"");
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, projectWrongAction), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media project-bound ALLOW policy must bind its exact target and effect action");

        String exactProjectWrite = """
                {
                  "schemaVersion": "media.policy-snapshot.v1",
                  "source": "owner-provisioned-media-development",
                  "version": "%s",
                  "rules": [{
                    "id": "exact-project-source-reference",
                    "name": "Exact project source reference",
                    "priority": 1,
                    "applicableActionClasses": ["WRITE_REVERSIBLE"],
                    "applicableCriticalities": ["HIGH"],
                    "tenantScopes": ["tenant-a"],
                    "decision": "ALLOW",
                    "conditions": {
                      "actorPrincipalId": "actor-a",
                      "workspaceId": "workspace-a",
                      "operation": "%s",
                      "policyTargetType": "MEDIA_PROJECT",
                      "policyTargetId": "project-a",
                      "effectMode": "LOCAL_METADATA_REFERENCE",
                      "sourceWorkspaceId": "workspace-a",
                      "projectWorkspaceId": "workspace-a",
                      "projectId": "project-a",
                      "expectedHeadRevisionId": "revision-a",
                      "projectRevisionId": "revision-a",
                      "timelineId": "timeline-a",
                      "timelineSemanticVersionId": "timeline-version-a",
                      "sourceVersion": "source-version-a",
                      "sourceSha256": "%s",
                      "purpose": "%s",
                      "processingRegion": "local",
                      "providerRetention": "NONE",
                      "consentDisposition": "NOT_APPLICABLE_HUMAN_CONSENT"
                    },
                    "enabled": true
                  }]
                }
                """.formatted(VERSION, MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                "a".repeat(64), MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        try (MediaSharedPolicyRuntime runtime = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, exactProjectWrite), List.of(new RecordingAuditSink())).orElseThrow()) {
            assertThat(runtime.ready()).isTrue();
        }
    }

    @Test
    void projectRenderPolicyMustBindExactWorkspaceProcessingContext(@TempDir Path directory) throws Exception {
        String sourceRuleMissingContext = sourceUseSnapshot().replace("CALL_EXTERNAL", "READ")
                .replace("SPEECH_TO_TEXT", MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION)
                .replace("development-transcription", MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, sourceRuleMissingContext), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media ALLOW policy must bind");

        String projectRuleMissingContext = """
                {
                  "schemaVersion": "media.policy-snapshot.v1",
                  "source": "owner-provisioned-media-development",
                  "version": "%s",
                  "rules": [{
                    "id": "project-render-missing-binding",
                    "name": "Project render without exact source context",
                    "priority": 1,
                    "applicableActionClasses": ["WRITE_IRREVERSIBLE"],
                    "applicableCriticalities": ["HIGH"],
                    "tenantScopes": ["tenant-a"],
                    "decision": "ALLOW",
                    "conditions": {
                      "actorPrincipalId": "actor-a",
                      "workspaceId": "workspace-a",
                      "operation": "%s",
                      "purpose": "%s",
                      "policyTargetType": "MEDIA_PROJECT",
                      "policyTargetId": "project-a"
                    },
                    "enabled": true
                  }]
                }
                """.formatted(VERSION, MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, projectRuleMissingContext), List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media ALLOW policy must bind");
    }

    @Test
    void canonicalSubmitRenderPolicyBindsExactSourceProcessingWithoutProjectContext(@TempDir Path directory)
            throws Exception {
        String snapshot = """
                {
                  "schemaVersion": "media.policy-snapshot.v1",
                  "source": "test-fixture:canonical-render-source-use",
                  "version": "%s",
                  "rules": [{
                    "id": "canonical-render-source-use",
                    "name": "Exact synthetic canonical render source use",
                    "priority": 1,
                    "applicableActionClasses": ["CALL_EXTERNAL"],
                    "applicableCriticalities": ["HIGH"],
                    "tenantScopes": ["tenant-a"],
                    "decision": "ALLOW",
                    "conditions": {
                      "actorPrincipalId": "actor-a",
                      "operation": "%s",
                      "policyTargetType": "MEDIA_SOURCE_ARTIFACT",
                      "policyTargetId": "artifact-a",
                      "sourceVersion": "version-a",
                      "sourceSha256": "%s",
                      "purpose": "media.recording.render",
                      "processingRegion": "local",
                      "providerRetention": "NONE",
                      "processingBoundary": "LOCAL",
                      "providerId": "ffmpeg/filter_complex+libx264+aac",
                      "providerVersion": "ffmpeg version test-fixture",
                      "provenanceRef": "fixture:canonical-render-rights",
                      "consentDisposition": "NOT_APPLICABLE_HUMAN_CONSENT",
                      "revocationEpoch": "0"
                    },
                    "enabled": true
                  }]
                }
                """.formatted(VERSION, MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                "a".repeat(64));
        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, snapshot.replace("CALL_EXTERNAL", "READ")),
                List.of(new RecordingAuditSink())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must bind CALL_EXTERNAL at HIGH criticality");
        RecordingAuditSink sink = new RecordingAuditSink();
        try (MediaSharedPolicyRuntime runtime = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, snapshot), List.of(sink)).orElseThrow()) {
            String correlationId = "canonical-render-policy-correlation";
            Instant verifiedAt = Instant.now();
            var identity = new PrincipalIdentity("tenant-a", "actor-a", null, Set.of(), verifiedAt);
            var request = PolicyEvaluationRequest.builder()
                    .principalId("actor-a")
                    .tenantId("tenant-a")
                    .actionClass("CALL_EXTERNAL")
                    .targetType("MEDIA_SOURCE_ARTIFACT")
                    .targetId("artifact-a")
                    .criticality("HIGH")
                    .reversibility("IRREVERSIBLE")
                    .attributes(Map.ofEntries(
                            Map.entry("actorPrincipalId", "actor-a"),
                            Map.entry("operation", MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION),
                            Map.entry("policyTargetType", "MEDIA_SOURCE_ARTIFACT"),
                            Map.entry("policyTargetId", "artifact-a"),
                            Map.entry("sourceVersion", "version-a"),
                            Map.entry("sourceSha256", "a".repeat(64)),
                            Map.entry("purpose", "media.recording.render"),
                            Map.entry("processingRegion", "local"),
                            Map.entry("providerRetention", "NONE"),
                            Map.entry("processingBoundary", "LOCAL"),
                            Map.entry("providerId", "ffmpeg/filter_complex+libx264+aac"),
                            Map.entry("providerVersion", "ffmpeg version test-fixture"),
                            Map.entry("provenanceRef", "fixture:canonical-render-rights"),
                            Map.entry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT"),
                            Map.entry("revocationEpoch", "0")))
                    .policyVersion(VERSION)
                    .correlationId(correlationId)
                    .verifiedContext(VerifiedPolicyContext.from(identity, correlationId))
                    .build();

            var decision = runtime.engine().evaluate(request).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(decision.outcome()).isEqualTo(PolicyDecisionOutcome.ALLOW);
            assertThat(decision.policyVersion()).isEqualTo(VERSION);
            assertThat(sink.recordCount()).isEqualTo(1);
        }
    }

    @Test
    void auditSinkMustExposeReadyHealthAndBeReadyBeforeEngineCreation(@TempDir Path directory) throws Exception {
        Map<String, String> configured = writeSnapshot(directory);
        PolicyAuditSink noHealth = decision -> CompletableFuture.completedFuture(null);
        assertThat(MediaSharedPolicyRuntime.compose(configured, List.of(noHealth))).isEmpty();

        RecordingAuditSink notReady = new RecordingAuditSink();
        notReady.setReady(false);
        assertThat(MediaSharedPolicyRuntime.compose(configured, List.of(notReady))).isEmpty();
        assertThat(notReady.closeCount()).isEqualTo(1);
    }

    @Test
    void oneEngineEvaluatesThePinnedVersionAndClosesItsAuditSinkExactlyOnce(@TempDir Path directory)
            throws Exception {
        RecordingAuditSink sink = new RecordingAuditSink();
        MediaSharedPolicyRuntime runtime = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory), List.of(sink)).orElseThrow();
        try {
            assertThat(runtime.ready()).isTrue();
            assertThat(runtime.policyVersion()).isEqualTo(VERSION);
            assertThat(runtime.snapshot().version()).isEqualTo(VERSION);
            assertThat(runtime.snapshot().hasAuthority()).isTrue();

            String correlationId = "policy-correlation-1";
            Instant verifiedAt = Instant.now();
            var identity = new PrincipalIdentity("tenant-a", "actor-a", null, Set.of(), verifiedAt);
            var request = PolicyEvaluationRequest.builder()
                    .principalId("actor-a")
                    .tenantId("tenant-a")
                    .actionClass("CALL_EXTERNAL")
                    .targetType("MEDIA_SOURCE_ARTIFACT")
                    .targetId("artifact-a")
                    .criticality("HIGH")
                    .reversibility("IRREVERSIBLE")
                    .attributes(Map.ofEntries(
                            Map.entry("actorPrincipalId", "actor-a"),
                            Map.entry("operation", "SPEECH_TO_TEXT"),
                            Map.entry("policyTargetType", "MEDIA_SOURCE_ARTIFACT"),
                            Map.entry("policyTargetId", "artifact-a"),
                            Map.entry("sourceVersion", "version-a"),
                            Map.entry("sourceSha256", "a".repeat(64)),
                            Map.entry("purpose", "development-transcription"),
                            Map.entry("processingRegion", "local"),
                            Map.entry("providerRetention", "NONE"),
                            Map.entry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT")))
                    .policyVersion(VERSION)
                    .correlationId(correlationId)
                    .verifiedContext(VerifiedPolicyContext.from(identity, correlationId))
                    .build();

            var decision = runtime.engine().evaluate(request).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(decision.outcome()).isEqualTo(PolicyDecisionOutcome.ALLOW);
            assertThat(decision.policyVersion()).isEqualTo(VERSION);
            assertThat(sink.recordCount()).isEqualTo(1);
            sink.setReady(false);
            assertThat(runtime.ready()).isFalse();
        } finally {
            runtime.close();
        }
        runtime.close();
        assertThat(runtime.ready()).isFalse();
        assertThat(sink.closeCount()).isEqualTo(1);
    }

    @Test
    void launcherInjectsOneEngineAndExactVersionIntoBothAuthorityAdapters(@TempDir Path directory)
            throws Exception {
        Map<String, String> configured = writeSnapshot(directory);
        RecordingAuditSink sink = new RecordingAuditSink();
        MediaSharedPolicyRuntime runtime = MediaSharedPolicyRuntime.compose(configured, List.of(sink)).orElseThrow();
        String sourceDescriptor = "META-INF/services/" + MediaSourceAuthorizationContracts.Authority.class.getName();
        String policyDescriptor = "META-INF/services/" + MediaNativeLifecycleFeedContracts.Policy.class.getName();
        String storeDescriptor = "META-INF/services/"
                + MediaNativeLifecycleFeedContracts.StoreFactory.class.getName();
        Files.createDirectories(directory.resolve("META-INF/services"));
        Files.writeString(directory.resolve(sourceDescriptor), CapturingSourceAuthority.class.getName() + "\n");
        Files.writeString(directory.resolve(policyDescriptor), CapturingFeedPolicy.class.getName() + "\n");
        Files.writeString(directory.resolve(storeDescriptor), CapturingStoreFactory.class.getName() + "\n");

        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (var providers = new URLClassLoader(new URL[] {directory.toUri().toURL()}, previous) {
            @Override public Enumeration<URL> getResources(String name) throws IOException {
                if (sourceDescriptor.equals(name) || policyDescriptor.equals(name) || storeDescriptor.equals(name)) {
                    return findResources(name);
                }
                return super.getResources(name);
            }
        }) {
            thread.setContextClassLoader(providers);
            var sources = MediaRuntime.loadSourceAuthorizationAuthorities(runtime);
            var nativeFeed = MediaNativeLifecycleFeedService.compose(
                    Map.of(), runtime.engine(), runtime.policyVersion());

            assertThat(sources).hasSize(1);
            assertThat(CapturingSourceAuthority.configuredEngine).isSameAs(runtime.engine());
            assertThat(CapturingSourceAuthority.configuredVersion).isEqualTo(VERSION);
            assertThat(CapturingFeedPolicy.configuredEngine).isSameAs(runtime.engine());
            assertThat(CapturingFeedPolicy.configuredVersion).isEqualTo(VERSION);
            assertThat(nativeFeed.policyEngineReady()).isTrue();
            assertThat(nativeFeed.storeReady()).isTrue();
            assertThat(nativeFeed.workspaceAuthorizationReady()).isFalse();
            assertThat(nativeFeed.ready()).isFalse();

            nativeFeed.close();
            sources.forEach(MediaSourceAuthorizationContracts.Authority::close);
        } finally {
            thread.setContextClassLoader(previous);
            runtime.close();
        }
    }

    @Test
    void nativePolicyCandidateClosesWhenStoreCreationFails(@TempDir Path directory) throws Exception {
        MediaSharedPolicyRuntime runtime = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory), List.of(new RecordingAuditSink())).orElseThrow();
        String policyDescriptor = "META-INF/services/" + MediaNativeLifecycleFeedContracts.Policy.class.getName();
        String storeDescriptor = "META-INF/services/"
                + MediaNativeLifecycleFeedContracts.StoreFactory.class.getName();
        Path services = directory.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve(policyDescriptor.substring("META-INF/services/".length())),
                CapturingFeedPolicy.class.getName() + "\n");
        Files.writeString(services.resolve(storeDescriptor.substring("META-INF/services/".length())),
                ThrowingStoreFactory.class.getName() + "\n");
        CapturingFeedPolicy.closeCount.set(0);

        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (var providers = new URLClassLoader(new URL[] {directory.toUri().toURL()}, previous) {
            @Override public Enumeration<URL> getResources(String name) throws IOException {
                if (policyDescriptor.equals(name) || storeDescriptor.equals(name)) return findResources(name);
                return super.getResources(name);
            }
        }) {
            thread.setContextClassLoader(providers);
            var nativeFeed = MediaNativeLifecycleFeedService.compose(
                    Map.of(), runtime.engine(), runtime.policyVersion());
            assertThat(nativeFeed.ready()).isFalse();
            assertThat(CapturingFeedPolicy.closeCount).hasValue(1);
        } finally {
            thread.setContextClassLoader(previous);
            runtime.close();
        }
    }

    @Test
    void rawSnapshotDigestMismatchFailsBeforeAcquiringTheAuditSink(@TempDir Path directory) throws Exception {
        Map<String, String> configured = writeSnapshot(directory);
        RecordingAuditSink sink = new RecordingAuditSink();
        Map<String, String> mismatched = Map.of(
                MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV,
                configured.get(MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV),
                MediaSharedPolicyRuntime.SNAPSHOT_SHA256_ENV, "0".repeat(64));

        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(mismatched, List.of(sink)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("digest");
        assertThat(sink.closeCount()).isZero();
    }

    @Test
    void sourceAllowRuleWithoutExactSourceVersionIsRejected(@TempDir Path directory) throws Exception {
        String missingSourceVersion = sourceUseSnapshot()
                .replace("\"sourceVersion\": \"version-a\",", "");
        assertThat(missingSourceVersion).doesNotContain("\"sourceVersion\"");
        Map<String, String> configured = writeSnapshot(directory, missingSourceVersion);
        RecordingAuditSink sink = new RecordingAuditSink();

        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(configured, List.of(sink)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("source ALLOW policy must bind exact source");
        assertThat(sink.closeCount()).isZero();
    }

    @Test
    void allowRuleWithoutExactIdentityWorkspaceOperationAndSourceScopeIsRejected(@TempDir Path directory)
            throws Exception {
        String broad = """
                {"schemaVersion":"media.policy-snapshot.v1","source":"owner-config","version":"%s",
                 "rules":[{"id":"broad","name":"broad","priority":1,
                 "applicableActionClasses":["CALL_EXTERNAL"],"applicableCriticalities":["HIGH"],
                 "tenantScopes":["tenant-a"],"decision":"ALLOW","conditions":{"operation":"SPEECH_TO_TEXT"},
                 "enabled":true}]}
                """.formatted(VERSION);
        Map<String, String> configured = writeSnapshot(directory, broad);
        RecordingAuditSink sink = new RecordingAuditSink();

        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(configured, List.of(sink)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bind tenant, principal, workspace, operation, and exact target");
        assertThat(sink.closeCount()).isZero();
    }

    @Test
    void jobReconciliationPolicyMustBindExactOperationJobPermissionAndPurpose(@TempDir Path directory)
            throws Exception {
        String broad = """
                {"schemaVersion":"media.policy-snapshot.v1","source":"test-policy-fixture","version":"%s",
                 "rules":[{"id":"broad-job-reconcile","name":"broad job reconcile","priority":1,
                 "applicableActionClasses":["WRITE_IRREVERSIBLE"],"applicableCriticalities":["HIGH"],
                 "tenantScopes":["tenant-a"],"decision":"ALLOW","conditions":{
                 "actorPrincipalId":"principal-a","operation":"%s","policyTargetType":"MEDIA_JOB",
                 "policyTargetId":"job-a"},"enabled":true}]}
                """.formatted(VERSION, MediaSharedJobReconciliationPolicy.OPERATION);
        RecordingAuditSink sink = new RecordingAuditSink();

        assertThatThrownBy(() -> MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, broad), List.of(sink)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenant, principal, operation, permission, purpose, and exact job");
        assertThat(sink.closeCount()).isZero();
    }

    @Test
    void jobReconciliationPolicyResolvesExactCurrentScopeAndDeniesAnotherJob(@TempDir Path directory)
            throws Exception {
        String exact = """
                {"schemaVersion":"media.policy-snapshot.v1","source":"test-policy-fixture","version":"%s",
                 "rules":[{"id":"exact-job-reconcile","name":"exact job reconcile","priority":1,
                 "applicableActionClasses":["WRITE_IRREVERSIBLE"],"applicableCriticalities":["HIGH"],
                 "tenantScopes":["tenant-a"],"decision":"ALLOW","conditions":{
                 "actorPrincipalId":"principal-a","operation":"%s","policyTargetType":"MEDIA_JOB",
                 "policyTargetId":"job-a","jobId":"job-a","permission":"%s","purpose":"%s"},
                 "enabled":true}]}
                """.formatted(VERSION, MediaSharedJobReconciliationPolicy.OPERATION,
                        MediaSharedJobReconciliationPolicy.PERMISSION, MediaSharedJobReconciliationPolicy.PURPOSE);
        RecordingAuditSink sink = new RecordingAuditSink();
        MediaSharedPolicyRuntime sharedPolicy = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory, exact), List.of(sink)).orElseThrow();
        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", Clock.systemUTC().instant(),
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);

        try (sharedPolicy) {
            MediaSharedJobReconciliationPolicy policy = new MediaSharedJobReconciliationPolicy(
                    sharedPolicy, Clock.systemUTC());
            var allowed = policy.requireCurrent(authenticated, "job-a", "reconcile-a", VERSION);
            assertThat(allowed.policyVersion()).isEqualTo(VERSION);
            assertThat(allowed.decisionId()).isNotBlank();
            assertThat(sink.lastDecision().context().correlationId()).isEqualTo("reconcile-a");

            assertThatThrownBy(() -> policy.requireCurrent(authenticated, "job-b", "reconcile-a", VERSION))
                    .isInstanceOf(MediaSharedJobReconciliationPolicy.DeniedException.class);
            assertThat(sink.recordCount()).isEqualTo(2);
        }
    }

    @Test
    void jobReconciliationPolicyWithoutPinnedSharedRuntimeIsUnavailable() {
        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", Clock.systemUTC().instant(),
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
        MediaSharedJobReconciliationPolicy policy = new MediaSharedJobReconciliationPolicy(null, Clock.systemUTC());

        assertThatThrownBy(() -> policy.requireCurrent(authenticated, "job-a", "reconcile-a", null))
                .isInstanceOf(MediaSharedJobReconciliationPolicy.UnavailableException.class);
    }

    @Test
    void mediaRuntimeStopsPolicyAdaptersBeforeClosingTheSharedEngineAndAuditSink(@TempDir Path directory)
            throws Exception {
        List<String> closeOrder = new ArrayList<>();
        OrderedAuditSink sink = new OrderedAuditSink(closeOrder);
        MediaSharedPolicyRuntime policyRuntime = MediaSharedPolicyRuntime.compose(
                writeSnapshot(directory), List.of(sink)).orElseThrow();
        MediaRuntimeConfig config = new MediaRuntimeConfig(
                true, "local", 8093, 1024, 512, 1024, Duration.ofSeconds(5), 1,
                "", "", true, true, directory.resolve("local-store"), 0);
        var nativeFeed = new MediaNativeLifecycleFeedService(
                new ClosingFeedStore(closeOrder), new ClosingFeedPolicy(closeOrder));
        MediaSourceAuthorizationContracts.Authority sourceAuthority = new ClosingSourceAuthority(closeOrder);
        MediaRuntime runtime = new MediaRuntime(
                config,
                new LocalMediaRuntimeSupport.FileArtifactStore(directory.resolve("artifacts")),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                MediaLifecyclePublisher.disabled(),
                List.of(),
                List.of(),
                List.of(),
                sourceAuthority,
                null,
                Clock.systemUTC(),
                null,
                nativeFeed,
                policyRuntime);

        runtime.close();

        assertThat(closeOrder).containsSubsequence(
                "native-feed-store", "native-feed-policy", "source-authority", "policy-audit-sink");
        assertThat(policyRuntime.ready()).isFalse();
    }

    private static Map<String, String> writeSnapshot(Path directory) throws Exception {
        return writeSnapshot(directory, sourceUseSnapshot());
    }

    private static String sourceUseSnapshot() {
        return """
                {
                  "schemaVersion": "media.policy-snapshot.v1",
                  "source": "owner-provisioned-media-development",
                  "version": "%s",
                  "rules": [
                    {
                      "id": "exact-dev-source-use",
                      "name": "Exact development source use",
                      "priority": 1,
                      "applicableActionClasses": ["CALL_EXTERNAL"],
                      "applicableCriticalities": ["HIGH"],
                      "tenantScopes": ["tenant-a"],
                      "decision": "ALLOW",
                      "conditions": {
                        "actorPrincipalId": "actor-a",
                        "operation": "SPEECH_TO_TEXT",
                        "policyTargetType": "MEDIA_SOURCE_ARTIFACT",
                        "policyTargetId": "artifact-a",
                        "sourceVersion": "version-a",
                        "sourceSha256": "%s",
                        "purpose": "development-transcription",
                        "processingRegion": "local",
                        "providerRetention": "NONE",
                        "consentDisposition": "NOT_APPLICABLE_HUMAN_CONSENT"
                      },
                      "enabled": true
                    }
                  ]
                }
                """.formatted(VERSION, "a".repeat(64));
    }

    private static Map<String, String> writeSnapshot(Path directory, String json) throws Exception {
        Path path = directory.resolve("media-policy-snapshot.json");
        Files.writeString(path, json, StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        return Map.of(
                MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV, path.toAbsolutePath().toString(),
                MediaSharedPolicyRuntime.SNAPSHOT_SHA256_ENV, digest);
    }

    private static final class RecordingAuditSink
            implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
        private final AtomicInteger records = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private final AtomicBoolean ready = new AtomicBoolean(true);
        private final AtomicReference<com.ghatana.governance.PolicyDecisionRecord> lastDecision =
                new AtomicReference<>();

        @Override public CompletableFuture<Void> record(com.ghatana.governance.PolicyDecisionRecord decision) {
            records.incrementAndGet();
            lastDecision.set(decision);
            return CompletableFuture.completedFuture(null);
        }

        int recordCount() { return records.get(); }
        int closeCount() { return closes.get(); }
        com.ghatana.governance.PolicyDecisionRecord lastDecision() { return lastDecision.get(); }
        void setReady(boolean value) { ready.set(value); }
        @Override public boolean auditReady() { return ready.get(); }
        @Override public void close() { closes.incrementAndGet(); }
    }

    private static final class OrderedAuditSink
            implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
        private final List<String> closeOrder;
        OrderedAuditSink(List<String> closeOrder) { this.closeOrder = closeOrder; }
        @Override public boolean auditReady() { return true; }
        @Override public CompletableFuture<Void> record(com.ghatana.governance.PolicyDecisionRecord decision) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public void close() { closeOrder.add("policy-audit-sink"); }
    }

    public static final class CapturingSourceAuthority
            implements MediaSourceAuthorizationContracts.Authority, MediaPolicyEngineAware {
        static PolicyEngine configuredEngine;
        static String configuredVersion;
        public CapturingSourceAuthority() { configuredEngine = null; configuredVersion = null; }
        @Override public void configurePolicyEngine(PolicyEngine engine, String policyVersion) {
            configuredEngine = engine;
            configuredVersion = policyVersion;
        }
        @Override public String authorityId() { return "capturing-source-authority"; }
        @Override public boolean ready() { return configuredEngine != null && configuredEngine.isOpen(); }
        @Override public boolean productionEligible() { return false; }
        @Override public MediaSourceAuthorizationContracts.Decision resolve(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
    }

    public static final class CapturingFeedPolicy
            implements MediaNativeLifecycleFeedContracts.Policy, MediaPolicyEngineAware, AutoCloseable {
        static PolicyEngine configuredEngine;
        static String configuredVersion;
        static final AtomicInteger closeCount = new AtomicInteger();
        public CapturingFeedPolicy() {
            configuredEngine = null;
            configuredVersion = null;
            closeCount.set(0);
        }
        @Override public void configurePolicyEngine(PolicyEngine engine, String policyVersion) {
            configuredEngine = engine;
            configuredVersion = policyVersion;
        }
        @Override public MediaNativeLifecycleFeedContracts.AuthorizationDecision authorize(
                MediaNativeLifecycleFeedContracts.Operation operation,
                MediaNativeLifecycleFeedContracts.Scope scope,
                String targetScope) {
            return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                    MediaNativeLifecycleFeedContracts.AuthorizationStatus.UNAVAILABLE, "");
        }
        @Override public boolean ready() { return configuredEngine != null && configuredEngine.isOpen(); }
        @Override public void close() { closeCount.incrementAndGet(); }
    }

    public static final class CapturingStoreFactory implements MediaNativeLifecycleFeedContracts.StoreFactory {
        public CapturingStoreFactory() { }
        @Override public String factoryId() { return "capturing-store-factory"; }
        @Override public MediaNativeLifecycleFeedContracts.Store create(Map<String, String> environment) {
            return new ClosingFeedStore(new ArrayList<>());
        }
    }

    public static final class ThrowingStoreFactory implements MediaNativeLifecycleFeedContracts.StoreFactory {
        public ThrowingStoreFactory() { }
        @Override public String factoryId() { return "throwing-store-factory"; }
        @Override public MediaNativeLifecycleFeedContracts.Store create(Map<String, String> environment) {
            throw new IllegalStateException("test store creation failure");
        }
    }

    private static final class ClosingSourceAuthority implements MediaSourceAuthorizationContracts.Authority {
        private final List<String> closeOrder;
        ClosingSourceAuthority(List<String> closeOrder) { this.closeOrder = closeOrder; }
        @Override public String authorityId() { return "test-source-authority"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public MediaSourceAuthorizationContracts.Decision resolve(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        @Override public void close() { closeOrder.add("source-authority"); }
    }

    private static final class ClosingFeedPolicy implements MediaNativeLifecycleFeedContracts.Policy, AutoCloseable {
        private final List<String> closeOrder;
        ClosingFeedPolicy(List<String> closeOrder) { this.closeOrder = closeOrder; }
        @Override public MediaNativeLifecycleFeedContracts.AuthorizationDecision authorize(
                MediaNativeLifecycleFeedContracts.Operation operation,
                MediaNativeLifecycleFeedContracts.Scope scope,
                String targetScope) {
            return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                    MediaNativeLifecycleFeedContracts.AuthorizationStatus.UNAVAILABLE, "");
        }
        @Override public boolean ready() { return true; }
        @Override public void close() { closeOrder.add("native-feed-policy"); }
    }

    private static final class ClosingFeedStore implements MediaNativeLifecycleFeedContracts.Store {
        private final List<String> closeOrder;
        ClosingFeedStore(List<String> closeOrder) { this.closeOrder = closeOrder; }
        @Override public MediaNativeLifecycleFeedContracts.FeedPage pull(
                MediaNativeLifecycleFeedContracts.Scope scope, int limit, String cursor) { return null; }
        @Override public MediaNativeLifecycleFeedContracts.Checkpoint readCheckpoint(
                MediaNativeLifecycleFeedContracts.Scope scope) { return null; }
        @Override public MediaNativeLifecycleFeedContracts.Checkpoint acknowledge(
                MediaNativeLifecycleFeedContracts.Scope scope,
                MediaNativeLifecycleFeedContracts.CheckpointAck ack) { return null; }
        @Override public String resolveTerminalJobPolicyTarget(
                MediaNativeLifecycleFeedContracts.Scope scope, String ref) { return null; }
        @Override public MediaNativeLifecycleFeedContracts.JobReadback readTerminalJob(
                MediaNativeLifecycleFeedContracts.Scope scope, String ref, String jobId) { return null; }
        @Override public boolean ready() { return true; }
        @Override public void close() { closeOrder.add("native-feed-store"); }
    }
}
