package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.tools.testing.EventloopTestBase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Delegation grant, status mapping, typed refusal and reconciliation rules. The HTTP server below is a TEST-ONLY
 * stand-in for the launcher's wire behaviour at the tool-host boundary; the real-launcher proofs are in
 * {@code MediaDevAgentDelegationIT}.
 */
class MediaLauncherDelegateTest extends EventloopTestBase {
    private static final String TENANT = "tenant-d";
    private static final String USER = "user-d";
    private static final String AGENT = "agent-d";
    private static final String VERSION = "av1-fixture-exact-version";
    private static final Instant NOW = Instant.parse("2026-11-15T10:00:00Z");

    @TempDir Path dir;
    private HttpServer server;
    private final List<String> seen = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private final List<String> auth = new ArrayList<>();
    private final AtomicReference<int[]> postStatus = new AtomicReference<>(new int[]{201});
    private final AtomicReference<String> postBody = new AtomicReference<>("{}");
    private final AtomicReference<String> outcome = new AtomicReference<>("{\"state\":\"ABSENT\"}");
    private FileMediaDelegationGrantStore grants;
    private MediaLauncherDelegate delegate;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            synchronized (seen) {
                seen.add(request);
                auth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            boolean get = "GET".equals(exchange.getRequestMethod());
            String responseBody = postBody.get();
            if (get) {
                String path = exchange.getRequestURI().getPath();
                String requestId = path.substring(path.lastIndexOf('/') + 1);
                responseBody = outcome.get().replace("@requestId@", requestId);
            }
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(get ? 200 : postStatus.get()[0], body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        grants = new FileMediaDelegationGrantStore(dir.resolve("grants"));
        delegate = new MediaLauncherDelegate(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), grants,
                (grant, principal) -> "token-of-" + principal.principalId(), Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofSeconds(10));
    }

    @AfterEach
    void stop() { server.stop(0); }

    private MediaDelegationGrant grant(String id, String tool, String operation, Set<String> sources) {
        MediaDelegationGrant grant = new MediaDelegationGrant(id, TENANT, USER, AGENT, tool, Set.of(operation), sources,
                NOW.minusSeconds(60), NOW.plusSeconds(3600), null);
        grants.issue(grant);
        return grant;
    }

    private static ToolExecutionEnvelope envelope(String tool, String id, Map<String, Object> input) {
        return new ToolExecutionEnvelope(id, tool, "1.0.0", AGENT, null, TENANT, ToolActionClass.CALL_EXTERNAL, "1.0",
                input, NOW);
    }

    private static ToolContract contract(ToolExecutionEnvelope e) {
        return new ToolContract(e.toolId(), e.toolVersion(), "t", "t", e.actionClass(), false, true, Map.of(), Map.of(),
                Set.of(), ToolTransport.IN_PROCESS, null, Map.of());
    }

    private static Map<String, Object> sttInput(String artifact) {
        return Map.of("audioSource", Map.of("mediaArtifactId", artifact), "languageCode", "en-US",
                "sourceArtifactVersion", VERSION);
    }

    private static Map<String, Object> multimodalInput() {
        return Map.of(
                "input1", Map.of("artifactType", "authorized-media-artifacts",
                        "payload", Map.of("artifactId", "a1", "versionId", "immutable-version-1")),
                "input2", Map.of("artifactType", "analysis-request",
                        "payload", Map.of("dimensions", List.of("dimension-ref-a", "dimension-ref-b"),
                                "criteria", Map.of("subjectRefs", List.of("subject-version-ref-1"),
                                        "analysisMethodRef", "analysis-method-ref-1",
                                        "profileRef", "profile-version-ref-1",
                                        "configurationDigest", "sha256:" + "a".repeat(64),
                                        "purposeRef", "purpose-ref-1"))));
    }

    private MediaToolExecutionBinder binder(InMemory ledger) {
        return new MediaToolExecutionBinder(ledger, (authenticated, t, i) -> Optional.empty(), delegate.replayAuthorizer(),
                delegate.reconciler(), delegate.revalidator());
    }

    private ToolExecutionResult run(MediaToolExecutionBinder binder, ToolExecutionEnvelope e) {
        AudioVideoToolHandlerFactory factory = new AudioVideoToolHandlerFactory(binder, delegate);
        return runPromise(() -> factory.createAuthenticated(e.toolId())
                .handle(e, contract(e), new AuthenticatedPrincipal(TENANT, USER, NOW)));
    }

    private void assertUnknownResult(String tool, String invocationId, Map<String, Object> input) {
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope envelope = envelope(tool, invocationId, input);
        assertThatThrownBy(() -> run(binder(ledger), envelope))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(ledger.find(invocationId).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);
    }

    private static final class InMemory implements MediaToolExecutionBinder.InvocationLedger {
        final Map<String, MediaToolExecutionBinder.LogicalAction> rows = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public Optional<MediaToolExecutionBinder.LogicalAction> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public void record(MediaToolExecutionBinder.LogicalAction a) { rows.put(a.invocationId(), a); }
        @Override public MediaToolExecutionBinder.ClaimResult claim(MediaToolExecutionBinder.LogicalAction fence) {
            return rows.putIfAbsent(fence.invocationId(), fence) == null
                    ? MediaToolExecutionBinder.ClaimResult.CLAIMED : MediaToolExecutionBinder.ClaimResult.ALREADY_CLAIMED;
        }
        @Override public boolean complete(MediaToolExecutionBinder.LogicalAction t) { rows.put(t.invocationId(), t); return true; }
    }

    @Test
    void grantStoreIsDurableOwnerOnlyAndRevocationSticks() throws Exception {
        MediaDelegationGrant grant = grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        assertThatThrownBy(() -> grants.issue(grant)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.getPosixFilePermissions(dir.resolve("grants")))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        FileMediaDelegationGrantStore reopened = new FileMediaDelegationGrantStore(dir.resolve("grants"));
        assertThat(reopened.findFor(TENANT, USER, AGENT, "av.speech-to-text")).hasValue(grant);
        assertThat(reopened.findFor("other-tenant", USER, AGENT, "av.speech-to-text")).isEmpty();
        assertThat(reopened.revoke("g-1", NOW)).isTrue();
        assertThat(reopened.revoke("g-1", NOW)).as("already revoked").isFalse();
        assertThat(new FileMediaDelegationGrantStore(dir.resolve("grants")).find("g-1").orElseThrow().isRevoked()).isTrue();
    }

    @Test
    void positiveCallSendsTheUsersCredentialAndAnInvocationDerivedRequestId() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        postBody.set("{\"text\":\"hello\",\"cueCount\":1,\"replayed\":false,\"transcript\":{\"artifact\":{\"artifactId\":\"t1\","
                + "\"artifactVersionId\":\"v1\"}},\"captions\":{\"artifact\":{\"artifactId\":\"c1\","
                + "\"artifactVersionId\":\"cv1\"}}}");
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-1", sttInput("a1"));
        ToolExecutionResult result = run(binder(new InMemory()), e);

        assertThat(result.status()).as(String.valueOf(result.failure())).isEqualTo(ToolExecutionStatus.SUCCESS);
        assertThat(seen).containsExactly("POST /dev/v1/speech/transcriptions");
        assertThat(auth).containsExactly("Bearer token-of-" + USER);
        assertThat(bodies.getFirst()).contains(MediaToolJobBridge.requestIdFor("inv-1"), "\"artifactId\":\"a1\"",
                VERSION, "\"language\":\"en\"");
    }

    @Test
    void successfulHttpStatusWithoutTheRequiredArtifactReceiptStaysUnknown() {
        grant("g-stt", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        postBody.set("{\"text\":\"hello\",\"cueCount\":1}");
        InMemory sttLedger = new InMemory();
        ToolExecutionEnvelope stt = envelope("av.speech-to-text", "inv-invalid-stt-result", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(sttLedger), stt))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(sttLedger.find(stt.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        grant("g-tts", "av.text-to-speech", "speech.synthesize", Set.of());
        postBody.set("{\"artifact\":{\"artifactId\":\"audio-1\",\"contentType\":\"audio/wav\","
                + "\"sizeBytes\":12,\"sha256\":\""
                + "a".repeat(64) + "\"}}");
        InMemory ttsLedger = new InMemory();
        ToolExecutionEnvelope tts = envelope("av.text-to-speech", "inv-invalid-tts-result",
                Map.of("text", "hello", "audioEncoding", "WAV", "storeAsArtifact", true));
        assertThatThrownBy(() -> run(binder(ttsLedger), tts))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(ttsLedger.find(tts.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"artifact\":{\"artifactId\":\"audio-2\",\"artifactVersionId\":\"audio-v2\","
                + "\"contentType\":\"audio/wav\","
                + "\"sizeBytes\":12.5,\"sha256\":\"" + "c".repeat(64) + "\"}}");
        InMemory fractionalSizeLedger = new InMemory();
        ToolExecutionEnvelope fractionalSize = envelope("av.text-to-speech", "inv-fractional-tts-size",
                Map.of("text", "hello", "audioEncoding", "WAV", "storeAsArtifact", true));
        assertThatThrownBy(() -> run(binder(fractionalSizeLedger), fractionalSize))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(fractionalSizeLedger.find(fractionalSize.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"artifact\":{\"artifactId\":\"audio-3\",\"artifactVersionId\":\"audio-v3\","
                + "\"contentType\":\"application/octet-stream\",\"sizeBytes\":12,\"sha256\":\""
                + "d".repeat(64) + "\"}}");
        InMemory wrongContentTypeLedger = new InMemory();
        ToolExecutionEnvelope wrongContentType = envelope("av.text-to-speech", "inv-wrong-tts-content-type",
                Map.of("text", "hello", "audioEncoding", "WAV", "storeAsArtifact", true));
        assertThatThrownBy(() -> run(binder(wrongContentTypeLedger), wrongContentType))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(wrongContentTypeLedger.find(wrongContentType.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        grant("g-vision", "av.vision-analysis", "vision.analyze", Set.of("a1"));
        postBody.set("{\"artifact\":{\"artifactId\":\"vision-1\",\"artifactVersionId\":\"v1\"}}");
        InMemory visionLedger = new InMemory();
        ToolExecutionEnvelope vision = envelope("av.vision-analysis", "inv-invalid-vision-result",
                Map.of("mediaSource", Map.of("mediaArtifactId", "a1"),
                        "analysisTypes", List.of("OBJECT_DETECTION"), "sourceArtifactVersion", VERSION));
        assertThatThrownBy(() -> run(binder(visionLedger), vision))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(visionLedger.find(vision.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);
        assertThat(seen).hasSize(5).allMatch(request -> request.startsWith("POST "));

        postBody.set("{\"artifact\":{\"artifactId\":\"audio-1\",\"artifactVersionId\":\"audio-v1\","
                + "\"contentType\":\"audio/wav\","
                + "\"sizeBytes\":12,\"sha256\":\"" + "a".repeat(64) + "\"}}");
        assertThat(run(binder(new InMemory()), envelope("av.text-to-speech", "inv-valid-tts-result",
                Map.of("text", "hello", "audioEncoding", "WAV", "storeAsArtifact", true))).status())
                .isEqualTo(ToolExecutionStatus.SUCCESS);

        postBody.set("{\"artifact\":{\"artifactId\":\"vision-1\",\"artifactVersionId\":\"vision-v1\","
                + "\"sha256\":\"" + "b".repeat(64) + "\"}}");
        assertThat(run(binder(new InMemory()), envelope("av.vision-analysis", "inv-valid-vision-result",
                Map.of("mediaSource", Map.of("mediaArtifactId", "a1"),
                        "analysisTypes", List.of("OBJECT_DETECTION"), "sourceArtifactVersion", VERSION))).status())
                .isEqualTo(ToolExecutionStatus.SUCCESS);
    }

    @Test
    void transcriptCueCountMustBePresentIntegralAndNonnegativeButMayBeZero() {
        grant("g-stt-cue", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        String receipt = "\"transcript\":{\"artifact\":{\"artifactId\":\"t1\",\"artifactVersionId\":\"v1\"}},"
                + "\"captions\":{\"artifact\":{\"artifactId\":\"c1\",\"artifactVersionId\":\"cv1\"}}";
        String receiptWithoutCaptionsVersion = "\"transcript\":{\"artifact\":{\"artifactId\":\"t1\","
                + "\"artifactVersionId\":\"v1\"}},\"captions\":{\"artifact\":{\"artifactId\":\"c1\"}}";

        postBody.set("{\"text\":\"hello\"," + receipt + "}");
        InMemory missingLedger = new InMemory();
        ToolExecutionEnvelope missing = envelope("av.speech-to-text", "inv-missing-cue-count", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(missingLedger), missing))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(missingLedger.find(missing.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"text\":\"hello\",\"cueCount\":1.5," + receipt + "}");
        InMemory malformedLedger = new InMemory();
        ToolExecutionEnvelope malformed = envelope("av.speech-to-text", "inv-fractional-cue-count", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(malformedLedger), malformed))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(malformedLedger.find(malformed.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"cueCount\":1," + receipt + "}");
        InMemory missingTextLedger = new InMemory();
        ToolExecutionEnvelope missingText = envelope("av.speech-to-text", "inv-missing-text", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(missingTextLedger), missingText))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(missingTextLedger.find(missingText.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"text\":7,\"cueCount\":1," + receipt + "}");
        InMemory wrongTypeTextLedger = new InMemory();
        ToolExecutionEnvelope wrongTypeText = envelope("av.speech-to-text", "inv-wrong-type-text", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(wrongTypeTextLedger), wrongTypeText))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(wrongTypeTextLedger.find(wrongTypeText.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"text\":\"hello\",\"cueCount\":1," + receiptWithoutCaptionsVersion + "}");
        InMemory missingCaptionsVersionLedger = new InMemory();
        ToolExecutionEnvelope missingCaptionsVersion = envelope(
                "av.speech-to-text", "inv-missing-captions-version", sttInput("a1"));
        assertThatThrownBy(() -> run(binder(missingCaptionsVersionLedger), missingCaptionsVersion))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(missingCaptionsVersionLedger.find(missingCaptionsVersion.invocationId()).orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);

        postBody.set("{\"text\":\"\",\"cueCount\":0," + receipt + "}");
        assertThat(run(binder(new InMemory()), envelope("av.speech-to-text", "inv-zero-cue-count", sttInput("a1")))
                .status()).isEqualTo(ToolExecutionStatus.SUCCESS);
    }

    @Test
    void numericArtifactReceiptFieldsDoNotBecomeSuccessfulStringReferences() {
        grant("g-stt-strings", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        String stt = "{\"text\":\"hello\",\"cueCount\":1,\"transcript\":{\"artifact\":{"
                + "\"artifactId\":\"t1\",\"artifactVersionId\":\"v1\"}},\"captions\":{\"artifact\":{"
                + "\"artifactId\":\"c1\",\"artifactVersionId\":\"cv1\"}}}";
        String[] malformedStt = {
                stt.replace("\"artifactId\":\"t1\"", "\"artifactId\":12"),
                stt.replace("\"artifactVersionId\":\"v1\"", "\"artifactVersionId\":12"),
                stt.replace("\"artifactId\":\"c1\"", "\"artifactId\":12"),
                stt.replace("\"artifactVersionId\":\"cv1\"", "\"artifactVersionId\":12")
        };
        for (int i = 0; i < malformedStt.length; i++) {
            postBody.set(malformedStt[i]);
            assertUnknownResult("av.speech-to-text", "inv-numeric-stt-ref-" + i, sttInput("a1"));
        }

        grant("g-tts-strings", "av.text-to-speech", "speech.synthesize", Set.of());
        String tts = "{\"artifact\":{\"artifactId\":\"audio-1\",\"artifactVersionId\":\"audio-v1\","
                + "\"contentType\":\"audio/wav\","
                + "\"sizeBytes\":12,\"sha256\":\"" + "a".repeat(64) + "\"}}";
        String[] malformedTts = {
                tts.replace("\"artifactId\":\"audio-1\"", "\"artifactId\":12"),
                tts.replace("\"artifactVersionId\":\"audio-v1\"", "\"artifactVersionId\":12"),
                tts.replace("\"sha256\":\"" + "a".repeat(64) + "\"", "\"sha256\":" + "7".repeat(64))
        };
        for (int i = 0; i < malformedTts.length; i++) {
            postBody.set(malformedTts[i]);
            assertUnknownResult("av.text-to-speech", "inv-numeric-tts-ref-" + i,
                    Map.of("text", "hello", "audioEncoding", "WAV", "storeAsArtifact", true));
        }

        grant("g-vision-strings", "av.vision-analysis", "vision.analyze", Set.of("a1"));
        String vision = "{\"artifact\":{\"artifactId\":\"vision-1\",\"artifactVersionId\":\"vision-v1\","
                + "\"sha256\":\"" + "b".repeat(64) + "\"}}";
        String[] malformedVision = {
                vision.replace("\"artifactId\":\"vision-1\"", "\"artifactId\":12"),
                vision.replace("\"artifactVersionId\":\"vision-v1\"", "\"artifactVersionId\":12"),
                vision.replace("\"sha256\":\"" + "b".repeat(64) + "\"", "\"sha256\":" + "7".repeat(64))
        };
        Map<String, Object> visionInput = Map.of("mediaSource", Map.of("mediaArtifactId", "a1"),
                "analysisTypes", List.of("OBJECT_DETECTION"), "sourceArtifactVersion", VERSION);
        for (int i = 0; i < malformedVision.length; i++) {
            postBody.set(malformedVision[i]);
            assertUnknownResult("av.vision-analysis", "inv-numeric-vision-ref-" + i, visionInput);
        }
    }

    @Test
    void duplicateInvocationRechecksTheLauncherAndReturnsTheRecordedResultOnlyWhileAdmitted() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        postBody.set("{\"text\":\"hello\",\"cueCount\":1,\"transcript\":{\"artifact\":{\"artifactId\":\"t1\","
                + "\"artifactVersionId\":\"v1\"}},\"captions\":{\"artifact\":{\"artifactId\":\"c1\","
                + "\"artifactVersionId\":\"cv1\"}}}");
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-dup", sttInput("a1"));
        ToolExecutionResult first = run(binder(ledger), e);
        postStatus.set(new int[]{200});
        postBody.set("{\"replayed\":true," + postBody.get().substring(1));
        ToolExecutionResult second = run(binder(ledger), e);
        assertThat(second).isEqualTo(first);
        assertThat(seen).as("the replay is re-checked by the launcher's own replay of the same request id")
                .containsExactly("POST /dev/v1/speech/transcriptions", "POST /dev/v1/speech/transcriptions/replay");

        // consent revoked at the launcher: the recorded SUCCESS is withheld and the ledger row is untouched
        postStatus.set(new int[]{403});
        postBody.set("{\"error\":{\"code\":\"RIGHTS_DECISION_DENIED\"}}");
        ToolExecutionResult denied = run(binder(ledger), e);
        assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(denied.failure().code()).isEqualTo("MEDIA_RIGHTS_DECISION_DENIED");
        assertThat(ledger.find("inv-dup").orElseThrow().outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.SUCCESS);

        // an unreachable re-check withholds the result too (never a silent replay)
        postStatus.set(new int[]{500});
        assertThatThrownBy(() -> run(binder(ledger), e))
                .isInstanceOf(MediaToolExecutionBinder.InvocationClaimUnavailableException.class);
    }

    @Test
    void grantViolationsNeverReachTheLauncher() {
        // no grant at all, or a revoked/expired one: the binder's replay authorizer refuses before any claim
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-nogrant", sttInput("a1"));
        InMemory ledger = new InMemory();
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.InvocationReplayDeniedException.class);
        assertThat(ledger.find("inv-nogrant")).isEmpty();

        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        assertThat(run(binder(new InMemory()), envelope("av.speech-to-text", "inv-scope", sttInput("other")))
                .failure().code()).isEqualTo(MediaLauncherDelegate.SOURCE_NOT_GRANTED);

        grants.revoke("g-1", NOW);
        assertThatThrownBy(() -> run(binder(new InMemory()), envelope("av.speech-to-text", "inv-revoked", sttInput("a1"))))
                .isInstanceOf(MediaToolExecutionBinder.InvocationReplayDeniedException.class);
        assertThat(seen).isEmpty();
    }

    @Test
    void theDelegateItselfRechecksTheGrantAtDispatchTime() {
        // defense in depth for the window between the binder's authorization and the dispatch
        MediaDelegationGrant live = grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-race", sttInput("a1"));
        MediaLauncherDelegate.Call call = MediaDelegatedPlans.plan(e, contract(e));
        grants.revoke(live.grantId(), NOW);
        ToolExecutionResult denied = runPromise(() -> delegate.execute(e, new AuthenticatedPrincipal(TENANT, USER, NOW), call, NOW));
        assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(denied.failure().code()).isEqualTo(MediaLauncherDelegate.GRANT_REVOKED);
        assertThat(seen).isEmpty();
    }

    @Test
    void revocationDuringCredentialAcquisitionBlocksDispatchReplayAndReconciliation() throws Exception {
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-credential-race", sttInput("a1"));
        var principal = new AuthenticatedPrincipal(TENANT, USER, NOW);
        var call = MediaDelegatedPlans.plan(e, contract(e));
        var racing = new MediaLauncherDelegate(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), grants,
                (grant, actor) -> {
                    grants.revoke(grant.grantId(), NOW);
                    return "test-token";
                }, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(10));
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        assertThat(runPromise(() -> racing.execute(e, principal, call, NOW)).failure().code())
                .isEqualTo(MediaLauncherDelegate.GRANT_REVOKED);
        grant("g-2", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        assertThat(racing.revalidate(e, principal, call, NOW)).get().extracting(result -> result.failure().code())
                .isEqualTo(MediaLauncherDelegate.GRANT_REVOKED);
        grant("g-3", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        assertThat(racing.reconcile(e, principal, call, NOW)).isEmpty();
        assertThat(seen).isEmpty();
    }

    @Test
    void futureIssuedGrantCannotAuthorizeAnyDispatch() {
        grants.issue(new MediaDelegationGrant("future", TENANT, USER, AGENT, "av.speech-to-text",
                Set.of("speech.transcribe"), Set.of("a1"), NOW.plusSeconds(1), NOW.plusSeconds(3600), null));
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-future", sttInput("a1"));
        var call = MediaDelegatedPlans.plan(e, contract(e));
        ToolExecutionResult result = runPromise(() -> delegate.execute(e, new AuthenticatedPrincipal(TENANT, USER, NOW),
                call, NOW));
        assertThat(result.failure().code()).isEqualTo(MediaLauncherDelegate.GRANT_NOT_YET_VALID);
        assertThat(seen).isEmpty();
    }

    @Test
    void operationAndExpiryAreEnforced() {
        grant("g-op", "av.text-to-speech", "speech.transcribe", Set.of());
        ToolExecutionEnvelope tts = envelope("av.text-to-speech", "inv-op", Map.of("text", "hi", "voiceId", "af_heart",
                "audioEncoding", "WAV", "storeAsArtifact", true));
        assertThat(run(binder(new InMemory()), tts).failure().code()).isEqualTo(MediaLauncherDelegate.OPERATION_NOT_GRANTED);

        grants.issue(new MediaDelegationGrant("g-old", TENANT, USER, AGENT, "av.vision-analysis", Set.of("vision.analyze"),
                Set.of("a1"), NOW.minusSeconds(7200), NOW.minusSeconds(3600), null));
        ToolExecutionEnvelope vision = envelope("av.vision-analysis", "inv-exp", Map.of("mediaSource",
                Map.of("mediaArtifactId", "a1"), "analysisTypes", List.of("OCR"), "sourceArtifactVersion", VERSION));
        assertThatThrownBy(() -> run(binder(new InMemory()), vision))
                .isInstanceOf(MediaToolExecutionBinder.InvocationReplayDeniedException.class);
        assertThat(seen).isEmpty();
    }

    @Test
    void launcherRefusalsMapToTypedOutcomesAndServerErrorsStayAmbiguous() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        postStatus.set(new int[]{403});
        postBody.set("{\"error\":{\"code\":\"RIGHTS_DECISION_DENIED\"}}");
        ToolExecutionResult denied = run(binder(new InMemory()), envelope("av.speech-to-text", "inv-403", sttInput("a1")));
        assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(denied.failure().code()).isEqualTo("MEDIA_RIGHTS_DECISION_DENIED");

        postStatus.set(new int[]{404});
        postBody.set("{\"error\":{\"code\":\"SOURCE_VERSION_NOT_FOUND\"}}");
        assertThat(run(binder(new InMemory()), envelope("av.speech-to-text", "inv-404", sttInput("a1"))).failure().code())
                .isEqualTo("MEDIA_SOURCE_VERSION_NOT_FOUND");

        postStatus.set(new int[]{503});
        postBody.set("{\"error\":{\"code\":\"RIGHTS_AUTHORITY_UNAVAILABLE\"}}");
        assertThat(run(binder(new InMemory()), envelope("av.speech-to-text", "inv-503a", sttInput("a1"))).failure().code())
                .isEqualTo("MEDIA_RIGHTS_AUTHORITY_UNAVAILABLE");

        postStatus.set(new int[]{500});
        postBody.set("{\"error\":{\"code\":\"INTERNAL\"}}");
        InMemory ledger = new InMemory();
        assertThatThrownBy(() -> run(binder(ledger), envelope("av.speech-to-text", "inv-500", sttInput("a1"))))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(ledger.find("inv-500").orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);
    }

    private static String requestOutcome(String state, String lane, String requestId) {
        return """
                {"schema":"media.dev.request-outcome.v1","scope":"DEV_ONLY","lane":"%s",
                 "requestId":"%s","state":"%s","outputs":[]}
                """.formatted(lane, requestId, state);
    }

    @Test
    void ambiguousInvocationReconcilesOnlyFromTheLaunchersRecordedOutcomeAndNeverBlindlyRedispatches() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-amb", sttInput("a1"));
        postStatus.set(new int[]{500});
        postBody.set("{}");
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        seen.clear();

        // still in flight or never claimed: stays unknown, and only the read-only outcome route is touched
        for (String state : List.of("IN_PROGRESS", "ABSENT")) {
            outcome.set(requestOutcome(state, "speech.transcribe", "@requestId@"));
            assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        }
        assertThat(seen).allMatch(request -> request.startsWith("GET /dev/v1/request-outcomes/speech.transcribe/agtool-"));

        // completed: the single recorded outcome is fetched by replay and becomes the invocation's durable result
        outcome.set(requestOutcome("COMPLETED", "speech.transcribe", "another-request"));
        assertThatThrownBy(() -> run(binder(ledger), e))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        outcome.set(requestOutcome("RELEASED", "speech.synthesize", "@requestId@"));
        assertThatThrownBy(() -> run(binder(ledger), e))
                .isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(seen).noneMatch(request -> request.startsWith("POST"));
        outcome.set(requestOutcome("COMPLETED", "speech.transcribe", "@requestId@"));
        postStatus.set(new int[]{200});
        postBody.set("{\"text\":\"hello\",\"cueCount\":1,\"replayed\":true,"
                + "\"transcript\":{\"artifact\":{\"artifactId\":\"t1\",\"artifactVersionId\":\"v1\"}},"
                + "\"captions\":{\"artifact\":{\"artifactId\":\"c1\",\"artifactVersionId\":\"cv1\"}}}");
        ToolExecutionResult reconciled = run(binder(ledger), e);
        assertThat(reconciled.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
        assertThat(ledger.find("inv-amb").orElseThrow().outcome()).isEqualTo(MediaToolExecutionBinder.LogicalOutcome.SUCCESS);
        long posts = seen.stream().filter(r -> r.startsWith("POST")).count();
        assertThat(posts).as("exactly one replay fetch after the completed outcome").isEqualTo(1);
        seen.clear();
        assertThat(run(binder(ledger), e)).isEqualTo(reconciled);
        assertThat(seen).containsExactly("POST /dev/v1/speech/transcriptions/replay");
    }

    @Test
    void missingOrUnconfirmedReplayKeepsUnknownAndNeverCallsTheDispatchRoute() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-pruned", sttInput("a1"));
        postStatus.set(new int[]{500});
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        outcome.set(requestOutcome("COMPLETED", "speech.transcribe", "@requestId@"));
        seen.clear();
        postStatus.set(new int[]{503});
        postBody.set("{\"error\":{\"code\":\"REQUEST_REPLAY_UNAVAILABLE\"}}");
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        postStatus.set(new int[]{201});
        postBody.set("{\"replayed\":false}");
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        assertThat(ledger.find("inv-pruned").orElseThrow().outcome())
                .isEqualTo(MediaToolExecutionBinder.LogicalOutcome.OUTCOME_UNKNOWN);
        assertThat(seen).filteredOn(request -> request.startsWith("POST"))
                .containsExactly("POST /dev/v1/speech/transcriptions/replay", "POST /dev/v1/speech/transcriptions/replay");
    }

    @Test
    void releasedRequestReconcilesToATypedNoEffectFailure() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-rel", sttInput("a1"));
        postStatus.set(new int[]{500});
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        outcome.set(requestOutcome("RELEASED", "speech.transcribe", "@requestId@"));
        ToolExecutionResult result = run(binder(ledger), e);
        assertThat(result.status()).isEqualTo(ToolExecutionStatus.FAILED);
        assertThat(result.failure().code()).isEqualTo("MEDIA_REQUEST_RELEASED_NO_EFFECT");
    }

    @Test
    void revokedGrantBlocksReconciliationAndReplay() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        InMemory ledger = new InMemory();
        ToolExecutionEnvelope e = envelope("av.speech-to-text", "inv-rev", sttInput("a1"));
        postStatus.set(new int[]{500});
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.OutcomeUnknownException.class);
        grants.revoke("g-1", NOW);
        outcome.set(requestOutcome("COMPLETED", "speech.transcribe", "@requestId@"));
        seen.clear();
        assertThatThrownBy(() -> run(binder(ledger), e)).isInstanceOf(MediaToolExecutionBinder.InvocationReplayDeniedException.class);
        assertThat(seen).isEmpty();
    }

    @Test
    void whatTheLauncherOperationCannotHonourStaysTypedNotAdmitted() {
        grant("g-1", "av.speech-to-text", "speech.transcribe", Set.of("a1"));
        grant("g-2", "av.text-to-speech", "speech.synthesize", Set.of());
        grant("g-3", "av.multimodal-inference", "vision.track", Set.of("a1"));
        grant("g-4", "av.vision-analysis", "vision.analyze", Set.of("a1"));
        Map<String, Object> diarization = Map.of("audioSource", Map.of("mediaArtifactId", "a1"),
                "enableDiarization", true, "sourceArtifactVersion", VERSION);
        assertThat(run(binder(new InMemory()), envelope("av.speech-to-text", "n-1", diarization)).failure().code())
                .isEqualTo("STT_DIARIZATION_NOT_ADMITTED");
        assertThat(run(binder(new InMemory()), envelope("av.text-to-speech", "n-2", Map.of("text", "x",
                "audioEncoding", "WAV", "storeAsArtifact", true, "pitch", 3.0))).failure().code())
                .isEqualTo("TTS_PITCH_NOT_ADMITTED");
        assertThat(run(binder(new InMemory()), envelope("av.text-to-speech", "n-3", Map.of("text", "x",
                "audioEncoding", "MP3", "storeAsArtifact", true))).failure().code())
                .isEqualTo("TTS_AUDIO_ENCODING_NOT_SUPPORTED");
        ToolExecutionResult multimodal = run(binder(new InMemory()), envelope("av.multimodal-inference", "n-4",
                multimodalInput()));
        assertThat(multimodal.status()).isEqualTo(ToolExecutionStatus.FAILED);
        assertThat(multimodal.failure().code()).isEqualTo(MultimodalInferenceToolHandler.NOT_ADMITTED_CODE);
        assertThat(run(binder(new InMemory()), envelope("av.vision-analysis", "n-5", Map.of("mediaSource",
                Map.of("mediaArtifactId", "a1"), "analysisTypes", List.of("FACE_DETECTION"),
                "sourceArtifactVersion", VERSION))).failure().code()).isEqualTo("VISION_ANALYSIS_TYPE_NOT_ADMITTED");
        assertThat(run(binder(new InMemory()), envelope("av.vision-analysis", "n-6", Map.of("mediaSource",
                Map.of("mediaArtifactId", "a1"), "analysisTypes", List.of("OCR"),
                "sourceArtifactVersion", VERSION))).failure().code()).isEqualTo("VISION_ANALYSIS_TYPE_NOT_ADMITTED");
        assertThat(run(binder(new InMemory()), envelope("av.vision-analysis", "n-7", Map.of("mediaSource",
                Map.of("mediaArtifactId", "a1"), "analysisTypes", List.of("OBJECT_DETECTION"),
                "maxResults", 25, "sourceArtifactVersion", VERSION))).failure().code())
                .isEqualTo("VISION_MAX_RESULTS_NOT_ADMITTED");
        assertThat(run(binder(new InMemory()), envelope("av.vision-analysis", "n-8", Map.of("mediaSource",
                Map.of("mediaArtifactId", "a1"), "analysisTypes", List.of("OBJECT_DETECTION"),
                "confidenceThreshold", 0.75, "sourceArtifactVersion", VERSION))).failure().code())
                .isEqualTo("VISION_CONFIDENCE_THRESHOLD_NOT_ADMITTED");
        assertThat(seen).isEmpty();
    }
}
