package com.ghatana.media.launcher;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.audio.video.tools.MediaAgentToolHost;
import com.ghatana.audio.video.tools.MediaCanonicalDelegatedToolHost;
import com.ghatana.audio.video.tools.MediaDelegationGrant;
import com.ghatana.audio.video.tools.FileMediaDelegationGrantStore;
import com.ghatana.audio.video.tools.FileInvocationLedger;
import com.ghatana.audio.video.tools.MediaJobSubmissionContext;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder.ClaimResult;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder.InvocationLedger;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder.LogicalAction;
import com.ghatana.audio.video.tools.MediaToolJobBridge;
import com.ghatana.audio.video.tools.RuntimeMediaJobSubmissionPort;
import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.media.provider.aws.PostgresqlMediaConsentAuthority;
import com.ghatana.media.provider.aws.PostgresqlMediaJobStore;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceAuthorizationAuthority;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration;
import com.ghatana.media.provider.aws.PostgresqlMediaStreamSessionStore;
import com.ghatana.media.provider.aws.PostgresqlMediaTranscriptStore;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadCompletionResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactCompletionResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.ghatana.tools.testing.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import io.activej.promise.Promise;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Canonical durable path for the local speech models, driven the way an agent drives it: the
 * {@code av.speech-to-text} / {@code av.text-to-speech} tool handlers -> MediaToolJobBridge ->
 * a host workspace-bound submission port -> MediaRuntime job admission, provider attempt, fenced commit -> PostgreSQL job and
 * transcript stores, with the REAL pinned Whisper large-v3-turbo (whisper.cpp) and Kokoro-82M runtimes.
 *
 * <p>Rights and policy are explicit TEST FIXTURES (an ALLOW policy engine and a registered source-rights record);
 * they prove the canonical rights path accepts a registered source, not that any real rights decision exists. Skipped
 * with a reason only when Docker or the installed runtimes are absent.</p>
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class MediaLocalSpeechCanonicalToolIT extends EventloopTestBase {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    private static final String TENANT = "tenant-a";
    private static final String PRINCIPAL = "principal-a";
    private static final String WORKSPACE = "workspace-local-speech";
    private static final String SENTENCE = "The quick brown fox jumps over the lazy dog.";
    private static com.sun.net.httpserver.HttpsServer s3Stub;
    private static Path keystore;
    private static String stubUrl;
    private static final Map<String, String> previousTls = new HashMap<>();

    @org.junit.jupiter.api.BeforeAll
    static void startS3Stub() throws Exception {
        keystore = Files.createTempFile("media-speech-s3-", ".p12");
        Files.delete(keystore);
        new ProcessBuilder("keytool", "-genkeypair", "-alias", "s3stub", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", "changeit",
                "-keypass", "changeit", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1")
                .inheritIO().start().waitFor();
        javax.net.ssl.KeyManagerFactory keyManagers = javax.net.ssl.KeyManagerFactory
                .getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        var store = java.security.KeyStore.getInstance(keystore.toFile(), "changeit".toCharArray());
        keyManagers.init(store, "changeit".toCharArray());
        javax.net.ssl.SSLContext tls = javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(keyManagers.getKeyManagers(), null, null);
        for (String prop : new String[]{"javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword",
                "javax.net.ssl.trustStoreType"}) {
            previousTls.put(prop, System.getProperty(prop));
        }
        System.setProperty("javax.net.ssl.trustStore", keystore.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
        s3Stub = com.sun.net.httpserver.HttpsServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        s3Stub.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
        s3Stub.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3Stub.start();
        stubUrl = "https://127.0.0.1:" + s3Stub.getAddress().getPort();
    }

    @org.junit.jupiter.api.AfterAll
    static void stopS3Stub() throws Exception {
        if (s3Stub != null) s3Stub.stop(0);
        previousTls.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
        if (keystore != null) Files.deleteIfExists(keystore);
    }

    private static Map<String, String> speechEnvironment() {
        String configured = System.getenv("MEDIA_LOCAL_MODEL_ROOT");
        Path root = configured != null && !configured.isBlank() ? Path.of(configured)
                : Path.of(System.getProperty("user.home"), ".local", "share", "ghatana-media");
        Path script = Path.of("").toAbsolutePath().getParent().resolve("tools/model-runtimes/kokoro_synth.py");
        Map<String, String> environment = new HashMap<>(Map.of("MEDIA_LOCAL_MODEL_ROOT", root.toString(),
                "MEDIA_WHISPER_CPP_BIN", root.resolve("runtimes/whisper.cpp-src/build-vulkan/bin/whisper-cli").toString(),
                "MEDIA_KOKORO_PYTHON", root.resolve("runtimes/kokoro-venv/bin/python").toString(),
                // The installed manifest pins the one-shot script. Its worker digest differs from this checkout.
                "MEDIA_KOKORO_SCRIPT", script.toString(), "MEDIA_KOKORO_WORKER", "false",
                "MEDIA_WHISPER_CPP_THREADS", "8"));
        // MP3 / OGG_OPUS encoding needs an FFmpeg build with the codec; absent means WAV only.
        String ffmpeg = System.getenv("MEDIA_FFMPEG");
        if (ffmpeg != null && !ffmpeg.isBlank()) environment.put("MEDIA_FFMPEG", ffmpeg);
        return environment;
    }

    @Test
    void agentSpeechToolsRunRealLocalModelsThroughTheCanonicalJobAndTranscriptStores(
            @org.junit.jupiter.api.io.TempDir Path toolState) throws Exception {
        LocalWhisperCppSttProvider stt = LocalWhisperCppSttProvider.fromEnvironment(speechEnvironment());
        LocalKokoroTtsProvider tts = LocalKokoroTtsProvider.fromEnvironment(speechEnvironment());
        assumeTrue(stt.ready() && tts.ready(), "local Whisper/Kokoro runtimes with verified manifests are not "
                + "installed on this host (run tools/model-runtimes/install-local-manifests.sh)");

        // Optional warm-up (MEDIA_LOCAL_MODEL_PRELOAD): loads Kokoro and pages in the Whisper weights ahead of use.
        long sttWarm = stt.warmUp().get(10, java.util.concurrent.TimeUnit.MINUTES);
        long ttsWarm = tts.warmUp().get(10, java.util.concurrent.TimeUnit.MINUTES);
        System.out.println("LOCAL_SPEECH_WARMUP whisperMillis=" + sttWarm + " kokoroMillis=" + ttsWarm);
        assertThat(sttWarm).isGreaterThanOrEqualTo(0);
        assertThat(ttsWarm).isGreaterThanOrEqualTo(0);

        // A real 16 kHz mono clip, produced by the real Kokoro model.
        long synthesisStarted = System.nanoTime();
        var synthesis = tts.synthesizer().synthesize(SENTENCE, "af_heart", 1.0, Duration.ofMinutes(3),
                () -> false);
        System.out.println("LOCAL_SPEECH_KOKORO_AFTER_WARMUP millis="
                + Duration.ofNanos(System.nanoTime() - synthesisStarted).toMillis());
        PcmWav.Pcm pcm16k = PcmWav.resample(PcmWav.decode(synthesis.wav()), 16_000);
        byte[] wav = PcmWav.encode(pcm16k);
        String wavSha = sha(wav);

        Path artifactRoot = Files.createTempDirectory("media-speech-artifacts");
        var testStt = new TestQualifiedWhisper(stt);
        String[] successfulStt = new String[5]; // job id, source version, transcript version, source SHA, text
        try (AutoCloseable installed = TestAwsStateInstall.install(environment());
             var artifactMirror = localArtifactStoreWithPostgresRows(
                     new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot));
             var jobStore = new PostgresqlMediaJobStore();
             var streamStore = new PostgresqlMediaStreamSessionStore();
             var consentAuthority = new PostgresqlMediaConsentAuthority();
             var authority = new PostgresqlMediaSourceAuthorizationAuthority(new AllowPolicy(), "policy-v1");
             var transcriptStore = new PostgresqlMediaTranscriptStore();
             var administration = new PostgresqlMediaSourceRightsAdministration();
             var runtime = new MediaRuntime(
                     new MediaRuntimeConfig(true, "test", 8094, 8 * 1024 * 1024, 4 * 1024 * 1024,
                             64L * 1024 * 1024, Duration.ofMinutes(5), 4, "", "", false, false,
                             Files.createTempDirectory("media-speech-root")),
                     artifactMirror, jobStore, streamStore, consentAuthority,
                     MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                     MediaLifecyclePublisher.disabled(), List.of(testStt, tts),
                     List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), authority,
                     transcriptStore, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                     null, null, null, null, testLanguageQualifications(testStt));
             var tools = newMediaToolRuntime()) {

            MediaArtifact source = upload(runtime, wav, wavSha, pcm16k.samples().length, "speech-upload-1");
            MediaArtifact unregistered = upload(runtime, wav, wavSha, pcm16k.samples().length, "speech-upload-2");
            assertThat(unregistered.artifactId()).isNotEqualTo(source.artifactId());
            assertThat(runtime.artifactWorkspaceId(TENANT, PRINCIPAL, source.artifactId(), source.versionId()))
                    .contains(WORKSPACE);

            // Rights fixture: only `source` has a registered, current, source-owner rights record.
            MediaSourceRightsAdministration.SourceRecord record = administration.register(
                    new MediaSourceRightsAdministration.RegisterRequest(TENANT, PRINCIPAL, source.artifactId(),
                            source.versionId(), wavSha, PRINCIPAL,
                            MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                            MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                            "", Set.of("speech_to_text", "caption_version_write"), Set.of("transcription"),
                            Set.of("local"), Set.of(ProviderDataRetention.NONE), clockEvidence(wavSha, pcm16k.samples().length),
                            "provenance://fixture/speech", Instant.now().plusSeconds(3600), "correlation-speech"),
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()));
            assertThat(record.revoked()).isFalse();

            var profile = stt.speechToTextProfile().orElseThrow();
            var bridge = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "test",
                    new MediaToolJobBridge.SpeechProfilePin(profile.profileId(), profile.profileVersion(),
                            profile.configurationDigest()), Duration.ofMinutes(5),
                    Map.of(com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT, governance()))
                    .withSupportedTtsEncodings(tts.supportedEncodings());
            var grants = new FileMediaDelegationGrantStore(toolState.resolve("grants"));
            Instant issued = Instant.now().minusSeconds(1);
            grants.issue(new MediaDelegationGrant("stt-grant", TENANT, PRINCIPAL, PRINCIPAL, "av.speech-to-text",
                    Set.of("speech.transcribe"), Set.of(source.artifactId(), unregistered.artifactId()),
                    Map.of(source.artifactId(), source.versionId(), unregistered.artifactId(), unregistered.versionId()),
                    WORKSPACE, issued, issued.plusSeconds(3600), null));
            grants.issue(new MediaDelegationGrant("tts-grant", TENANT, PRINCIPAL, PRINCIPAL, "av.text-to-speech",
                    Set.of("speech.synthesize"), Set.of(source.artifactId()), Map.of(source.artifactId(), source.versionId()),
                    WORKSPACE, issued, issued.plusSeconds(3600), null));
            var key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
            var ledger = new FileInvocationLedger(toolState.resolve("ledger"), key, Duration.ofMinutes(30), Clock.systemUTC());
            var host = new MediaCanonicalDelegatedToolHost(tools, ledger, bridge, grants,
                    mediaToolContracts(), Clock.systemUTC());
            var caller = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now());

            // ---- speech-to-text tool: real whisper.cpp, canonical admission, fenced commit, transcript store ----
            var sttInput = Map.<String, Object>of(
                    "audioSource", Map.of("mediaArtifactId", source.artifactId()), "languageCode", "en-US",
                    "sourceArtifactVersion", source.version().value());
            var sttEnvelope = ToolExecutionEnvelope.of("av.speech-to-text", "1.0.0", PRINCIPAL, null, TENANT,
                    ToolActionClass.CALL_EXTERNAL, "1.0", sttInput);
            ToolExecutionResult stto = runPromise(() -> host.execute(sttEnvelope, caller,
                    new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofMinutes(6));
            assertThat(stto.status()).as("STT tool result: %s / %s", stto.status(), stto.failure())
                    .isEqualTo(ToolExecutionStatus.SUCCESS);
            int jobsAfterStt = jobStore.list(TENANT, 100).size();
            var replay = runPromise(() -> host.execute(sttEnvelope, caller,
                    new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofMinutes(6));
            assertThat(replay.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
            assertThat(replay.output()).isEqualTo(stto.output());
            assertThat(jobStore.list(TENANT, 100)).hasSize(jobsAfterStt);
            var wrongWorkspace = runPromise(() -> host.execute(sttEnvelope, caller,
                    new MediaJobSubmissionContext("foreign-workspace", "test-only-user-bearer")), Duration.ofSeconds(20));
            assertThat(wrongWorkspace.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(wrongWorkspace.output()).isNull();
            var wrongTenant = runPromise(() -> host.execute(sttEnvelope,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "foreign-tenant", PRINCIPAL, Instant.now()),
                    new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(20));
            assertThat(wrongTenant.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(wrongTenant.output()).isNull();
            assertThat(jobStore.list(TENANT, 100)).hasSize(jobsAfterStt);
            @SuppressWarnings("unchecked") Map<String, Object> sttOut = (Map<String, Object>) stto.output();
            assertThat(sttOut).containsEntry("status", "COMPLETED").containsEntry("jobType", "SPEECH_TO_TEXT");
            String jobId = (String) sttOut.get("jobId");
            var binding = transcriptStore.readAttemptBinding(TENANT, PRINCIPAL, "transcript:" + jobId, 1);
            successfulStt[0] = jobId;
            successfulStt[1] = source.version().value();
            successfulStt[2] = binding.transcriptVersionRef();
            successfulStt[3] = source.sha256();
            var transcript = transcriptStore.revisionByVersionRef(TENANT, PRINCIPAL,
                    binding.transcriptVersionRef()).orElseThrow();
            assertThat(transcript.admissionStatus()).isEqualTo("ADMITTED");
            String text = transcript.draft().text();
            successfulStt[4] = text;
            System.out.println("LOCAL_SPEECH_CANONICAL_STT input=\"" + SENTENCE + "\" transcript=\"" + text + "\"");
            String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", " ");
            for (String word : List.of("quick", "brown", "fox", "jumps", "lazy", "dog")) {
                assertThat(normalized).as("durable transcript: %s", text).contains(word);
            }
            // The provider reports the entire decoded extent, without claiming intra-stream alignment.
            assertThat(transcript.draft().segments()).hasSize(1);
            var timing = transcript.draft().segments().getFirst().timing();
            assertThat(timing.sourceTicksPerSecond()).isEqualTo(16_000);
            assertThat(timing.sourceDurationTicks()).isEqualTo(pcm16k.samples().length);
            assertThat(timing.end()).isEqualTo(pcm16k.samples().length);

            // ---- STT rights gate stays closed for a source with no registered rights ----
            ToolExecutionResult denied = runTool(host, caller, "av.speech-to-text", Map.of(
                    "audioSource", Map.of("mediaArtifactId", unregistered.artifactId()), "languageCode", "en-US",
                    "sourceArtifactVersion", unregistered.version().value()));
            assertThat(denied.status()).isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(denied.failure().code()).isEqualTo("MEDIA_NOT_ADMITTED");

            // ---- text-to-speech tool: real Kokoro through the same canonical job path ----
            ToolExecutionResult ttso = runTool(host, caller, "av.text-to-speech", Map.of(
                    "text", "Local speech, on this machine.", "voiceId", "af_heart", "audioEncoding", "LINEAR16",
                    "sourceArtifactId", source.artifactId(), "sourceArtifactVersion", source.version().value()));
            var ttsJob = jobStore.list(TENANT, 100).stream()
                    .filter(job -> job.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.TEXT_TO_SPEECH)
                    .findFirst().orElse(null);
            var ttsAttempt = ttsJob == null ? Optional.empty() : jobStore.latestAttempt(TENANT, ttsJob.jobId());
            assertThat(ttso.status()).as("TTS tool result: %s / %s", ttso.status(), ttso.failure())
                    .withFailMessage("TTS tool result: %s / %s; job=%s; attempt=%s",
                            ttso.status(), ttso.failure(), ttsJob, ttsAttempt)
                    .isEqualTo(ToolExecutionStatus.SUCCESS);
            @SuppressWarnings("unchecked") Map<String, Object> ttsOut = (Map<String, Object>) ttso.output();
            @SuppressWarnings("unchecked") Map<String, Object> ttsResult = (Map<String, Object>) ttsOut.get("result");
            assertThat((String) ttsResult.get("audioSha256")).matches("[0-9a-f]{64}");
            assertThat(ttsResult).containsEntry("sampleRate", 24_000).containsEntry("audioContentType", "audio/wav");
            assertThat(((Number) ttsResult.get("sizeBytes")).intValue()).isGreaterThan(20_000);
            assertThat(ttsResult).containsEntry("voiceCloning", "NOT_SUPPORTED").containsEntry("voice", "af_heart");
            assertThat(ttsResult).doesNotContainKey("audioBytes");

            // ---- the audio itself is a canonical artifact version, with lineage, readable back byte-exact ----
            String audioId = (String) ttsOut.get("audioArtifactId");
            String audioVersion = (String) ttsOut.get("audioArtifactVersion");
            assertThat(audioId).isNotBlank();
            assertThat(audioVersion).isEqualTo("sha256:" + ttsResult.get("audioSha256"));
            assertThat(ttsResult).containsEntry("audioArtifactRef", "urn:ghatana:media-artifact:" + audioId);
            MediaArtifact audioArtifact = runtime.artifact(TENANT, PRINCIPAL, audioId).orElseThrow();
            assertThat(audioArtifact.contentType()).isEqualTo("audio/wav");
            assertThat(audioArtifact.sha256()).isEqualTo(ttsResult.get("audioSha256"));
            assertThat(audioArtifact.metadata()).containsEntry("derivation", "TEXT_TO_SPEECH")
                    .containsEntry("derivedFromArtifactId", source.artifactId())
                    .containsEntry("derivedFromArtifactVersion", source.version().value())
                    .containsEntry("voice", "af_heart")
                    .containsEntry("modelKey", "kokoro-82m")
                    .containsEntry("textSha256", sha("Local speech, on this machine.".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertThat((String) audioArtifact.metadata().get("modelSha256")).matches("[0-9a-f]{64}");
            java.io.ByteArrayOutputStream readBack = new java.io.ByteArrayOutputStream();
            runtime.copyArtifactContent(TENANT, PRINCIPAL, audioId, audioArtifact.version(), readBack, 8L * 1024 * 1024)
                    .orElseThrow();
            assertThat(sha(readBack.toByteArray())).isEqualTo(ttsResult.get("audioSha256"));
            assertThat(PcmWav.decode(readBack.toByteArray()).sampleRate()).isEqualTo(24_000);
            System.out.println("LOCAL_SPEECH_CANONICAL_TTS_WAV artifact=" + audioId + " version=" + audioVersion
                    + " bytes=" + readBack.size());

            // ---- MP3 (the tool's default encoding): real FFmpeg encoding, registered, decodable; else typed refusal ----
            Map<String, Object> mp3Input = new HashMap<>(Map.of(
                    "text", "Encoding check, as an MP3 file.", "voiceId", "af_heart",
                    "sourceArtifactId", source.artifactId(), "sourceArtifactVersion", source.version().value()));
            ToolExecutionResult mp3 = runTool(host, caller, "av.text-to-speech", mp3Input); // default MP3
            if (tts.supportedEncodings().contains("MP3")) {
                assertThat(mp3.status()).as("MP3 tool result: %s / %s", mp3.status(), mp3.failure())
                        .isEqualTo(ToolExecutionStatus.SUCCESS);
                @SuppressWarnings("unchecked") Map<String, Object> mp3Out = (Map<String, Object>) mp3.output();
                @SuppressWarnings("unchecked") Map<String, Object> mp3Result = (Map<String, Object>) mp3Out.get("result");
                assertThat(mp3Result).containsEntry("audioContentType", "audio/mpeg").containsEntry("audioEncoding", "MP3");
                MediaArtifact mp3Artifact = runtime.artifact(TENANT, PRINCIPAL, (String) mp3Out.get("audioArtifactId"))
                        .orElseThrow();
                assertThat(mp3Artifact.contentType()).isEqualTo("audio/mpeg");
                assertThat(mp3Artifact.fileName()).endsWith(".mp3");
                java.io.ByteArrayOutputStream mp3Bytes = new java.io.ByteArrayOutputStream();
                runtime.copyArtifactContent(TENANT, PRINCIPAL, mp3Artifact.artifactId(), mp3Artifact.version(),
                        mp3Bytes, 8L * 1024 * 1024).orElseThrow();
                assertThat(sha(mp3Bytes.toByteArray())).isEqualTo(mp3Artifact.sha256());
                assertThat(mp3Bytes.size()).isGreaterThan(5_000).isLessThan(((Number) ttsResult.get("sizeBytes")).intValue());
                Path mp3File = Files.createTempFile("tts-out-", ".mp3");
                Files.write(mp3File, mp3Bytes.toByteArray());
                System.out.println("LOCAL_SPEECH_CANONICAL_TTS_MP3 artifact=" + mp3Artifact.artifactId()
                        + " bytes=" + mp3Bytes.size() + " file=" + mp3File);
            } else {
                assertThat(mp3.status()).as("an encoding the profile cannot produce must never report success")
                        .isNotEqualTo(ToolExecutionStatus.SUCCESS);
                assertThat(mp3.failure().code()).isEqualTo("TTS_AUDIO_ENCODING_NOT_SUPPORTED");
            }

            // ---- input the provider can prove it never acted on (a pitch shift Kokoro cannot do) is a typed
            //      no-effect failure of the job, never an endless OUTCOME_UNKNOWN ----
            ToolExecutionResult pitch = runTool(host, caller, "av.text-to-speech", Map.of(
                    "text", "Pitch check.", "voiceId", "af_heart", "audioEncoding", "LINEAR16", "pitch", 5.0,
                    "sourceArtifactId", source.artifactId(), "sourceArtifactVersion", source.version().value()));
            assertThat(pitch.status()).as("pitch refusal: %s / %s", pitch.status(), pitch.failure())
                    .isEqualTo(ToolExecutionStatus.FAILED);
            assertThat(pitch.failure().code()).isEqualTo("PROVIDER_NO_EFFECT_PROVEN");

            // ---- an encoding the host's profile cannot honour is refused before any job exists ----
            if (!tts.supportedEncodings().contains("OGG_OPUS")) {
                ToolExecutionResult ogg = runTool(host, caller, "av.text-to-speech", Map.of(
                        "text", "Encoding check.", "voiceId", "af_heart", "audioEncoding", "OGG_OPUS",
                        "sourceArtifactId", source.artifactId(), "sourceArtifactVersion", source.version().value()));
                assertThat(ogg.status()).isEqualTo(ToolExecutionStatus.FAILED);
                assertThat(ogg.failure().code()).isEqualTo("TTS_AUDIO_ENCODING_NOT_SUPPORTED");
            }

            // Reopen only after all tool calls: MediaRuntime owns and closes its injected stores/providers.
            // Fresh store clients prove the successful canonical job and transcript CAS lineage survived restart.
            runtime.close();
            try (var restartedArtifacts = new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot);
                 var restartedJobs = new PostgresqlMediaJobStore();
                 var restartedStreams = new PostgresqlMediaStreamSessionStore();
                 var restartedConsent = new PostgresqlMediaConsentAuthority();
                 var restartedAuthority = new PostgresqlMediaSourceAuthorizationAuthority(
                         new AllowPolicy(), "policy-v1");
                 var restartedTranscripts = new PostgresqlMediaTranscriptStore();
                 var restartedRuntime = new MediaRuntime(
                         new MediaRuntimeConfig(true, "test", 8094, 8 * 1024 * 1024, 4 * 1024 * 1024,
                                 64L * 1024 * 1024, Duration.ofMinutes(5), 4, "", "", false, false,
                                 Files.createTempDirectory("media-speech-restart-root")),
                         restartedArtifacts, restartedJobs, restartedStreams, restartedConsent,
                         MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                         MediaLifecyclePublisher.disabled(),
                         List.of(LocalWhisperCppSttProvider.fromEnvironment(speechEnvironment()),
                                 LocalKokoroTtsProvider.fromEnvironment(speechEnvironment())),
                         List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                         restartedAuthority, restartedTranscripts, Clock.systemUTC())) {
                var persistedJob = restartedRuntime.job(TENANT, PRINCIPAL, successfulStt[0]).orElseThrow();
                var persistedAttempt = restartedJobs.latestAttempt(TENANT, successfulStt[0]).orElseThrow();
                var persistedBinding = restartedTranscripts.readAttemptBinding(
                        TENANT, PRINCIPAL, "transcript:" + successfulStt[0], 1);
                var persistedTranscript = restartedTranscripts.revisionByVersionRef(
                        TENANT, PRINCIPAL, successfulStt[2]).orElseThrow();
                assertThat(persistedJob.status()).isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED);
                assertThat(persistedAttempt.status()).isEqualTo(
                        com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus.COMPLETED);
                assertThat(persistedBinding.jobId()).isEqualTo(successfulStt[0]);
                assertThat(persistedBinding.fencingToken()).isEqualTo(persistedAttempt.fencingToken());
                assertThat(persistedBinding.sourceArtifactVersionRef()).isEqualTo(successfulStt[1]);
                assertThat(persistedBinding.transcriptVersionRef()).isEqualTo(successfulStt[2]);
                assertThat(persistedTranscript.draft().sourceVersion()).isEqualTo(successfulStt[1]);
                assertThat(persistedTranscript.draft().sourceSha256()).isEqualTo(successfulStt[3]);
                assertThat(persistedTranscript.draft().text()).isEqualTo(successfulStt[4]);
                assertThat(persistedTranscript.admissionStatus()).isEqualTo("ADMITTED");
                var persistedSource = restartedRuntime.artifact(TENANT, PRINCIPAL, source.artifactId()).orElseThrow();
                assertThat(persistedSource.version().value()).isEqualTo(successfulStt[1]);
                assertThat(persistedSource.sha256()).isEqualTo(successfulStt[3]);

                // Reconstruct the actual Tools host and its durable stores, then replay without dispatch.
                var restartedBridge = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(restartedRuntime), "test",
                        new MediaToolJobBridge.SpeechProfilePin(profile.profileId(), profile.profileVersion(),
                                profile.configurationDigest()), Duration.ofMinutes(5),
                        Map.of(com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT, governance()));
                var restartedGrants = new FileMediaDelegationGrantStore(toolState.resolve("grants"));
                var restartedLedger = new FileInvocationLedger(toolState.resolve("ledger"), key,
                        Duration.ofMinutes(30), Clock.systemUTC());
                var restartedHost = new MediaCanonicalDelegatedToolHost(newMediaToolRuntime(), restartedLedger, restartedBridge,
                        restartedGrants, mediaToolContracts(), Clock.systemUTC());
                int jobsBeforeReplay = restartedJobs.list(TENANT, 100).size();
                var restartedReplay = runPromise(() -> restartedHost.execute(sttEnvelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(30));
                assertThat(restartedReplay.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
                assertThat(restartedReplay.output()).isEqualTo(stto.output());
                assertThat(restartedJobs.list(TENANT, 100)).hasSize(jobsBeforeReplay);

                // Revoking the actual source-rights record withholds a previously recorded result.
                assertThat(administration.revoke(TENANT, source.artifactId(), source.versionId(), caller,
                        "revoke-speech-source").orElseThrow().revoked()).isTrue();
                var revokedSource = runPromise(() -> restartedHost.execute(sttEnvelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(30));
                assertThat(revokedSource.status()).isEqualTo(ToolExecutionStatus.DENIED);
                assertThat(revokedSource.output()).isNull();
                assertThat(restartedJobs.list(TENANT, 100)).hasSize(jobsBeforeReplay);

                assertThat(restartedGrants.revoke("stt-grant", Instant.now())).isTrue();
                var revokedGrant = runPromise(() -> restartedHost.execute(sttEnvelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(30));
                assertThat(revokedGrant.status()).isEqualTo(ToolExecutionStatus.DENIED);
                assertThat(revokedGrant.output()).isNull();
                assertThat(restartedJobs.list(TENANT, 100)).hasSize(jobsBeforeReplay);
            }
        }
    }

    /** Real Florence inference through the same scoped Tools host. The generated image and
     * source-rights registration are isolated test fixtures, not production qualification. */
    @Test
    void agentVisionToolRunsRealLocalModelAndRechecksExactSourceRights(
            @org.junit.jupiter.api.io.TempDir Path toolState) throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        Path models = home.resolve(".local/share/ghatana-media/models");
        Path python = home.resolve(".local/share/ghatana-media/runtimes/vision-venv/bin/python");
        Path script = Path.of("").toAbsolutePath().getParent().resolve("tools/model-runtimes/vision/vision_sidecar.py");
        assumeTrue(Files.isExecutable(python) && Files.isRegularFile(script)
                && Files.isRegularFile(models.resolve("florence-2-large/ghatana-model-manifest.json")),
                "Local Florence runtime and verified manifest are required");
        var image = new java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(0, 0, 640, 360);
        graphics.setColor(java.awt.Color.RED);
        graphics.fillOval(80, 80, 180, 180);
        graphics.setColor(java.awt.Color.BLUE);
        graphics.fillRect(350, 80, 180, 180);
        graphics.dispose();
        var imageBytes = new java.io.ByteArrayOutputStream();
        assertThat(javax.imageio.ImageIO.write(image, "png", imageBytes)).isTrue();
        byte[] png = imageBytes.toByteArray();
        String digest = sha(png);
        try (var sidecar = com.ghatana.audio.video.vision.local.LocalVisionSidecarProcess.start(
                     python, script, models, Duration.ofSeconds(120));
             AutoCloseable installed = TestAwsStateInstall.install(environment());
             var artifactStore = localArtifactStoreWithPostgresRows(
                     new LocalMediaRuntimeSupport.FileArtifactStore(toolState.resolve("artifacts")));
             var jobs = new PostgresqlMediaJobStore();
             var streams = new PostgresqlMediaStreamSessionStore();
             var consents = new PostgresqlMediaConsentAuthority();
             var authority = new PostgresqlMediaSourceAuthorizationAuthority(new AllowPolicy(), "policy-v1");
             var transcripts = new PostgresqlMediaTranscriptStore();
             var rights = new PostgresqlMediaSourceRightsAdministration();
             var tools = newMediaToolRuntime()) {
            var engine = new com.ghatana.audio.video.vision.local.LocalVisionEngine(
                    sidecar.client(Duration.ofMinutes(8)),
                    new com.ghatana.audio.video.vision.local.LocalModelAdmission(models.resolve("florence-2-large"),
                            com.ghatana.audio.video.vision.local.LocalVisionEngine.FLORENCE_MODEL_ID, "VISION", "MIT"),
                    new com.ghatana.audio.video.vision.local.LocalModelAdmission(toolState.resolve("no-qwen"),
                            com.ghatana.audio.video.vision.local.LocalVisionEngine.QWEN_MODEL_ID, "MULTIMODAL_QA", "Apache-2.0"),
                    com.ghatana.audio.video.vision.local.LocalVisionRightsAuthority.unavailable());
            var vision = new com.ghatana.audio.video.vision.local.LocalOpenModelVisionProvider(engine, null);
            assertThat(vision.ready()).as("verified local Florence and sidecar").isTrue();
            try (var runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "test", 8094, 8 * 1024 * 1024, 4 * 1024 * 1024,
                            64L * 1024 * 1024, Duration.ofMinutes(5), 4, "", "", false, false,
                            toolState.resolve("runtime")), artifactStore, jobs, streams, consents,
                    MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                    List.of(vision), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                    authority, transcripts, Clock.systemUTC())) {
                var caller = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now());
                var upload = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "generated-shapes.png", "image/png",
                        png.length, digest, "CONFIDENTIAL", Duration.ofMinutes(30), Map.of()),
                        "vision-upload", caller, "vision-upload-origin", WORKSPACE);
                runtime.appendChunk(TENANT, PRINCIPAL, upload.uploadId(), 0, png);
                var source = runtime.completeUpload(TENANT, PRINCIPAL, upload.uploadId());
                rights.register(new MediaSourceRightsAdministration.RegisterRequest(TENANT, PRINCIPAL,
                        source.artifactId(), source.versionId(), digest, PRINCIPAL,
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", Set.of("vision"), Set.of("vision-analysis"), Set.of("local"),
                        Set.of(ProviderDataRetention.NONE), "sha256:" + digest, "test-generated-shapes:" + digest,
                        Instant.now().plusSeconds(3600), "correlation-vision"), caller);
                var governance = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext("", "vision-analysis",
                        com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL, "local",
                        Set.of("local"), false, "short-lived-media", false, false, "",
                        com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                        com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
                var bridge = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "test", null,
                        Duration.ofMinutes(8), Map.of(com.ghatana.media.runtime.MediaRuntimeContracts.JobType.VISION, governance));
                var grants = new FileMediaDelegationGrantStore(toolState.resolve("grants"));
                Instant issued = Instant.now().minusSeconds(1);
                grants.issue(new MediaDelegationGrant("vision-grant", TENANT, PRINCIPAL, PRINCIPAL, "av.vision-analysis",
                        Set.of("vision.analyze"), Set.of(source.artifactId()), Map.of(source.artifactId(), source.versionId()),
                        WORKSPACE, issued, issued.plusSeconds(3600), null));
                var ledger = new FileInvocationLedger(toolState.resolve("ledger"),
                        javax.crypto.KeyGenerator.getInstance("AES").generateKey(), Duration.ofMinutes(30), Clock.systemUTC());
                var host = new MediaCanonicalDelegatedToolHost(tools, ledger, bridge, grants, mediaToolContracts(), Clock.systemUTC());
                var envelope = ToolExecutionEnvelope.of("av.vision-analysis", "1.0.0", PRINCIPAL, null, TENANT,
                        ToolActionClass.CALL_EXTERNAL, "1.0", Map.of("mediaSource", Map.of("mediaArtifactId", source.artifactId()),
                                "sourceArtifactVersion", source.version().value(), "analysisTypes", List.of("SCENE_CLASSIFICATION")));
                var result = runPromise(() -> host.execute(envelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofMinutes(9));
                assertThat(result.status()).as("vision result: %s", result.failure()).isEqualTo(ToolExecutionStatus.SUCCESS);
                @SuppressWarnings("unchecked") var output = (Map<String, Object>) result.output();
                assertThat(output).containsEntry("jobType", "VISION").containsEntry("status", "COMPLETED")
                        .containsEntry("sourceArtifactId", source.artifactId()).containsEntry("sourceArtifactVersion", source.version().value());
                @SuppressWarnings("unchecked") var analysis = (Map<String, Object>) output.get("result");
                assertThat(analysis.get("caption")).isInstanceOf(String.class);
                assertThat((String) analysis.get("caption")).isNotBlank();
                assertThat(analysis).containsEntry("sourceArtifactSha256", digest);
                var durable = jobs.find(TENANT, (String) output.get("jobId")).orElseThrow();
                assertThat(durable.result()).isEqualTo(analysis);
                int count = jobs.list(TENANT, 100).size();
                var replay = runPromise(() -> host.execute(envelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(30));
                assertThat(replay.output()).isEqualTo(result.output());
                assertThat(jobs.list(TENANT, 100)).hasSize(count);
                assertThat(rights.revoke(TENANT, source.artifactId(), source.versionId(), caller,
                        "revoke-vision-source").orElseThrow().revoked()).isTrue();
                var revoked = runPromise(() -> host.execute(envelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")), Duration.ofSeconds(30));
                assertThat(revoked.status()).isEqualTo(ToolExecutionStatus.DENIED);
                assertThat(revoked.output()).isNull();
                assertThat(jobs.list(TENANT, 100)).hasSize(count);
            }
        }
    }

    /**
     * The agent {@code av.multimodal-inference} tool receives a generated MP4 with Kokoro audio and a rendered-text
     * frame. The multimodal tool call is currently NOT_ADMITTED pending PXD-239 profile/method authority, even
     * when the source has registered rights; neither parent nor children may be persisted. Source rights remain
     * required: the same call on a source with no registered rights is refused. Skipped with the reason when a runtime,
     * FFmpeg (MEDIA_FFMPEG, MEDIA_FFPROBE) or the vision sidecar is absent.
     */
    @Test
    void agentMultimodalToolIsNotAdmittedEvenWhenSourceRightsAreRegistered() throws Exception {
        Map<String, String> speechEnvironment = new HashMap<>(speechEnvironment());
        String ffmpeg = System.getenv("MEDIA_FFMPEG");
        String ffprobe = System.getenv("MEDIA_FFPROBE");
        assumeTrue(ffmpeg != null && !ffmpeg.isBlank() && ffprobe != null && !ffprobe.isBlank(),
                "SKIPPED: MEDIA_FFMPEG / MEDIA_FFPROBE (absolute paths of a working FFmpeg) are not set");
        LocalWhisperCppSttProvider stt = LocalWhisperCppSttProvider.fromEnvironment(speechEnvironment);
        LocalKokoroTtsProvider tts = LocalKokoroTtsProvider.fromEnvironment(speechEnvironment);
        assumeTrue(stt.ready() && tts.ready(), "SKIPPED: local Whisper/Kokoro runtimes with verified manifests absent");
        Path home = Path.of(System.getProperty("user.home"));
        Path models = home.resolve(".local/share/ghatana-media/models");
        Path python = home.resolve(".local/share/ghatana-media/runtimes/vision-venv/bin/python");
        Path script = Path.of("").toAbsolutePath().getParent().resolve("tools/model-runtimes/vision/vision_sidecar.py");
        assumeTrue(java.nio.file.Files.isExecutable(python) && Files.isRegularFile(script)
                && Files.isRegularFile(models.resolve("florence-2-large/ghatana-model-manifest.json")),
                "SKIPPED: the local vision runtime or Florence-2 manifest is absent");

        // Source: MP4 = rendered text frame + spoken sentence (real Kokoro, resampled to 16 kHz mono).
        var synthesis = tts.synthesizer().synthesize(SENTENCE, "af_heart", 1.0, Duration.ofMinutes(3), () -> false);
        byte[] speech16k = PcmWav.encode(PcmWav.resample(PcmWav.decode(synthesis.wav()), 16_000));
        byte[] mp4 = buildMp4(Path.of(ffmpeg), speech16k);
        assertThat(mp4.length).as("the source must fit the 4 MiB STT staging ceiling").isLessThan(4 * 1024 * 1024);
        String mp4Sha = sha(mp4);

        try (var sidecar = com.ghatana.audio.video.vision.local.LocalVisionSidecarProcess.start(python, script, models,
                Duration.ofSeconds(120));
             AutoCloseable installed = TestAwsStateInstall.install(environment());
             var artifactStore = new LocalMediaRuntimeSupport.FileArtifactStore(
                     Files.createTempDirectory("media-mm-artifacts"));
             var jobStore = new PostgresqlMediaJobStore();
             var streamStore = new PostgresqlMediaStreamSessionStore();
             var consentAuthority = new PostgresqlMediaConsentAuthority();
             var authority = new PostgresqlMediaSourceAuthorizationAuthority(new AllowPolicy(), "policy-v1");
             var transcriptStore = new PostgresqlMediaTranscriptStore();
             var administration = new PostgresqlMediaSourceRightsAdministration()) {
            var engine = new com.ghatana.audio.video.vision.local.LocalVisionEngine(
                    sidecar.client(Duration.ofMinutes(8)),
                    new com.ghatana.audio.video.vision.local.LocalModelAdmission(models.resolve("florence-2-large"),
                            com.ghatana.audio.video.vision.local.LocalVisionEngine.FLORENCE_MODEL_ID, "VISION", "MIT"),
                    new com.ghatana.audio.video.vision.local.LocalModelAdmission(
                            models.resolve("qwen2.5-vl-7b-instruct"),
                            com.ghatana.audio.video.vision.local.LocalVisionEngine.QWEN_MODEL_ID, "MULTIMODAL_QA",
                            "Apache-2.0"),
                    com.ghatana.audio.video.vision.local.LocalVisionRightsAuthority.unavailable());
            var vision = new com.ghatana.audio.video.vision.local.LocalOpenModelVisionProvider(engine,
                    MediaDevFfmpegFrameExtractor.from(Map.of(MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg)));
            var multimodal = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
            try (var runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "test", 8094, 8 * 1024 * 1024, 4 * 1024 * 1024,
                            64L * 1024 * 1024, Duration.ofMinutes(10), 4, "", "", false, false,
                            Files.createTempDirectory("media-mm-root")),
                    artifactStore, jobStore, streamStore, consentAuthority,
                    MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                    MediaLifecyclePublisher.disabled(), List.of(stt, vision, multimodal),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), authority,
                    transcriptStore, Clock.systemUTC());
                 var tools = newMediaToolRuntime()) {
                String metadata = "{\"sourceClockId\":\"fixture-clock\","
                        + "\"sourceClockMappingEvidenceRef\":\"fixture-clock-evidence\","
                        + "\"sourceClockTicksPerSecond\":1,\"sourceDurationTicks\":10}";
                var upload = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "talk.mp4", "video/mp4",
                        mp4.length, mp4Sha, "CONFIDENTIAL", Duration.ofMinutes(30), Map.of(
                        "sourceClockId", "fixture-clock", "sourceClockMappingEvidenceRef", "fixture-clock-evidence",
                        "sourceClockTicksPerSecond", 1, "sourceDurationTicks", 10)), "mm-upload-1");
                runtime.appendChunk(TENANT, PRINCIPAL, upload.uploadId(), 0, mp4);
                MediaArtifact source = runtime.completeUpload(TENANT, PRINCIPAL, upload.uploadId());
                seedArtifactRow(source, metadata);
                var upload2 = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "talk.mp4", "video/mp4",
                        mp4.length, mp4Sha, "CONFIDENTIAL", Duration.ofMinutes(30), Map.of(
                        "sourceClockId", "fixture-clock", "sourceClockMappingEvidenceRef", "fixture-clock-evidence",
                        "sourceClockTicksPerSecond", 1, "sourceDurationTicks", 10)), "mm-upload-2");
                runtime.appendChunk(TENANT, PRINCIPAL, upload2.uploadId(), 0, mp4);
                MediaArtifact unregistered = runtime.completeUpload(TENANT, PRINCIPAL, upload2.uploadId());
                assertThat(unregistered.artifactId()).isNotEqualTo(source.artifactId());
                seedArtifactRow(unregistered, metadata);

                // Rights fixture: only `source` has a current source-owner rights record, for exactly the operations
                // the parent and its two children use. It is a TEST FIXTURE, not a real rights decision.
                administration.register(new MediaSourceRightsAdministration.RegisterRequest(TENANT, PRINCIPAL,
                        source.artifactId(), source.versionId(), mp4Sha, PRINCIPAL,
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                        Set.of("multimodal", "speech_to_text", "vision", "caption_version_write"),
                        Set.of("transcription"), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                        "fixture-clock-evidence", "provenance://fixture/multimodal",
                        Instant.now().plusSeconds(3600), "correlation-multimodal"),
                        new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()));

                var profile = stt.speechToTextProfile().orElseThrow();
                var governance = governance();
                var bridge = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "test",
                        new MediaToolJobBridge.SpeechProfilePin(profile.profileId(), profile.profileVersion(),
                                profile.configurationDigest()), Duration.ofMinutes(9),
                        Map.of(com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT, governance,
                                com.ghatana.media.runtime.MediaRuntimeContracts.JobType.VISION, governance,
                                com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL, governance));
                var host = new MediaAgentToolHost(tools, new MediaToolExecutionBinder(new MemoryLedger(),
                        bridge.readback(), (p, id) -> p.tenantId().equals(id.tenantId())
                                && p.principalId().equals(id.callerAgentId())), bridge, mediaToolContracts());
                var caller = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL,
                        Instant.now());

                // ---- exact canonical input stays NOT_ADMITTED before the Media port, even for a source without
                //      rights; this host boundary does not bypass Media's owner resolvers or runtime admission ----
                ToolExecutionResult unregisteredResult = runTool(host, caller, "av.multimodal-inference",
                        canonicalMultimodalInput(unregistered));
                assertThat(unregisteredResult.status()).isEqualTo(ToolExecutionStatus.FAILED);
                assertThat(unregisteredResult.failure().code()).isEqualTo("MULTIMODAL_NOT_ADMITTED");
                assertThat(jobStore.list(TENANT, 100)).as("unadmitted source creates no jobs").isEmpty();

                // ---- registered rights do not substitute for the missing cross-modal result/profile authorities ----
                ToolExecutionResult result = runTool(host, caller, "av.multimodal-inference",
                        canonicalMultimodalInput(source));
                assertThat(result.status()).as("multimodal tool result: %s / %s", result.status(), result.failure())
                        .isEqualTo(ToolExecutionStatus.FAILED);
                assertThat(result.failure().code()).isEqualTo("MULTIMODAL_NOT_ADMITTED");
                assertThat(jobStore.list(TENANT, 100)).as("NOT_ADMITTED must create no parent or child jobs")
                        .isEmpty();
            }
        }
    }

    /** One still frame of rendered text plus the spoken clip, muxed into a small H.264/AAC MP4 through FFmpeg. */
    private static byte[] buildMp4(Path ffmpeg, byte[] speechWav) throws Exception {
        Path work = Files.createTempDirectory("media-mm-source-");
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(640, 360,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = image.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, 640, 360);
        g.setColor(java.awt.Color.BLACK);
        g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 96));
        g.drawString("GHATANA", 60, 210);
        g.dispose();
        javax.imageio.ImageIO.write(image, "png", work.resolve("frame.png").toFile());
        Files.write(work.resolve("speech.wav"), speechWav);
        Process process = new ProcessBuilder(ffmpeg.toString(), "-nostdin", "-v", "error", "-y", "-loop", "1",
                "-framerate", "5", "-i", work.resolve("frame.png").toString(), "-i", work.resolve("speech.wav").toString(),
                "-c:v", "libx264", "-tune", "stillimage", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "64k",
                "-shortest", "-movflags", "+faststart", work.resolve("talk.mp4").toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(2, java.util.concurrent.TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as("ffmpeg must build the fixture mp4").isZero();
        return Files.readAllBytes(work.resolve("talk.mp4"));
    }

    // ---- helpers ----

    private ToolExecutionResult runTool(MediaAgentToolHost host,
                                        MediaSourceAuthorizationContracts.AuthenticatedPrincipal caller,
                                        String toolId, Map<String, Object> input) {
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.of(toolId, "1.0.0", PRINCIPAL, null, TENANT,
                ToolActionClass.CALL_EXTERNAL, "1.0", input);
        return runPromise(() -> host.execute(envelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")),
                Duration.ofMinutes(6));
    }

    private ToolExecutionResult runTool(MediaCanonicalDelegatedToolHost host,
                                        MediaSourceAuthorizationContracts.AuthenticatedPrincipal caller,
                                        String toolId, Map<String, Object> input) {
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.of(toolId, "1.0.0", PRINCIPAL, null, TENANT,
                ToolActionClass.CALL_EXTERNAL, "1.0", input);
        return runPromise(() -> host.execute(envelope, caller,
                        new MediaJobSubmissionContext(WORKSPACE, "test-only-user-bearer")),
                Duration.ofMinutes(6));
    }

    private static DefaultToolExecutor newMediaToolRuntime() {
        ApprovalGateway approvals = new ApprovalGateway() {
            @Override
            public Promise<Boolean> requiresApproval(String tenantId, String agentId, String actionType) {
                return Promise.of(false);
            }

            @Override
            public Promise<ApprovalSubmission> requestApproval(
                    String tenantId, String agentId, String actionType, Object context) {
                return Promise.ofException(new IllegalStateException("unexpected approval request in test"));
            }
        };
        ToolExecutionMonitor monitor = new ToolExecutionMonitor() {
            @Override
            public Promise<Void> record(String tenantId, String agentId, String toolName,
                                        Duration duration, long outputBytes, boolean success) {
                return Promise.complete();
            }

            @Override
            public Promise<com.ghatana.toolruntime.ToolExecutionStats> getStats(String tenantId, String toolName) {
                return Promise.ofException(new UnsupportedOperationException("statistics are not used by this fixture"));
            }
        };
        ToolPolicyEvaluator policy = (policyName, request) ->
                Promise.of(new ToolPolicyDecision.Allowed(policyName));
        return new DefaultToolExecutor(approvals, monitor, policy);
    }

    /** Test authority for exercising admission with the real provider. Never used in runtime composition. */
    private static final class TestQualifiedWhisper implements MediaProcessingProvider {
        private final LocalWhisperCppSttProvider delegate;
        private final com.ghatana.media.runtime.MediaSpeechToTextAdmission.Profile profile;

        TestQualifiedWhisper(LocalWhisperCppSttProvider delegate) {
            this.delegate = delegate;
            var candidate = delegate.speechToTextProfile().orElseThrow();
            profile = new com.ghatana.media.runtime.MediaSpeechToTextAdmission.Profile(
                    candidate.providerId(), candidate.providerVersion(), candidate.profileId(), candidate.profileVersion(),
                    candidate.configurationDigest(),
                    com.ghatana.media.runtime.MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED,
                    Set.of("en"), false,
                    com.ghatana.media.runtime.MediaSpeechToTextAdmission.TimingDisposition.SOURCE_CLOCK_BOUND,
                    "test-only:whole-decoded-pcm-span");
        }

        @Override public String providerId() { return delegate.providerId(); }
        @Override public String providerVersion() { return delegate.providerVersion(); }
        @Override public String modelVersion(com.ghatana.media.runtime.MediaRuntimeContracts.JobType type) {
            return delegate.modelVersion(type);
        }
        @Override public Set<com.ghatana.media.runtime.MediaRuntimeContracts.JobType> capabilities() {
            return delegate.capabilities();
        }
        @Override public java.util.Optional<com.ghatana.media.runtime.MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
            return java.util.Optional.of(profile);
        }
        @Override public boolean ready() { return delegate.ready(); }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return delegate.priority(); }
        @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary processingBoundary() {
            return delegate.processingBoundary();
        }
        @Override public String processingRegion() { return delegate.processingRegion(); }
        @Override public ProviderDataRetention providerDataRetention() { return delegate.providerDataRetention(); }
        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> process(
                com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext context) {
            return delegate.process(context);
        }
        @Override public java.util.concurrent.CompletableFuture<com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission>
        processAttempt(com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext context,
                       com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext attempt) {
            return delegate.processAttempt(context, attempt);
        }
        @Override public void close() { delegate.close(); }
    }

    /** Test-only admission for the exact installed profile; this is not independent qualification evidence. */
    private static com.ghatana.media.runtime.MediaSttLanguageQualification.Registry testLanguageQualifications(
            MediaProcessingProvider provider) {
        var profile = provider.speechToTextProfile().orElseThrow();
        var now = Instant.now();
        return new com.ghatana.media.runtime.MediaSttLanguageQualification.Registry(List.of(
                new com.ghatana.media.runtime.MediaSttLanguageQualification.Entry("en",
                        com.ghatana.media.runtime.MediaSttLanguageQualification.Status.QUALIFIED,
                        profile.profileId(), profile.profileVersion(), profile.configurationDigest(),
                        "test-only:local-speech-canonical-tool-en", now.minusSeconds(1), now.plusSeconds(3600))));
    }

    private static Map<String, ToolContract> mediaToolContracts() {
        var contracts = new java.util.LinkedHashMap<String, ToolContract>();
        for (String toolId : List.of(
                com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory.TOOL_ID_STT,
                com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory.TOOL_ID_TTS,
                com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory.TOOL_ID_VISION,
                com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL)) {
            contracts.put(toolId, new ToolContract(toolId, "1.0.0", toolId, "Media agent tool",
                    ToolActionClass.CALL_EXTERNAL, false, true, Map.of(), Map.of(), Set.of(),
                    ToolTransport.IN_PROCESS, null, Map.of()));
        }
        return Map.copyOf(contracts);
    }

    private static Map<String, Object> canonicalMultimodalInput(MediaArtifact source) {
        return Map.of(
                "input1", Map.of("artifactType", "authorized-media-artifacts",
                        "payload", Map.of("artifactId", source.artifactId(), "versionId", source.versionId(),
                                "declaredMediaType", source.contentType(), "declaredByteLength", source.sizeBytes())),
                "input2", Map.of("artifactType", "analysis-request",
                        "payload", Map.of("dimensions", List.of("dimension-ref-a", "dimension-ref-b"),
                                "criteria", Map.of("subjectRefs", List.of("subject-version-ref-1"),
                                        "analysisMethodRef", "analysis-method-ref-1",
                                        "profileRef", "profile-version-ref-1",
                                        "configurationDigest", "sha256:" + "a".repeat(64),
                                        "purposeRef", "purpose-ref-1"))));
    }

    private static final class MemoryLedger implements InvocationLedger {
        private final Map<String, LogicalAction> actions = new HashMap<>();
        @Override public synchronized Optional<LogicalAction> find(String id) { return Optional.ofNullable(actions.get(id)); }
        @Override public synchronized void record(LogicalAction action) { actions.put(action.invocationId(), action); }
        @Override public synchronized ClaimResult claim(LogicalAction fence) {
            return actions.putIfAbsent(fence.invocationId(), fence) == null ? ClaimResult.CLAIMED
                    : ClaimResult.ALREADY_CLAIMED;
        }
        @Override public synchronized boolean complete(LogicalAction terminal) {
            actions.put(terminal.invocationId(), terminal);
            return true;
        }
    }

    /** Host-owned purpose for the speech-to-text tool; the rights fixture below allows exactly this purpose. */
    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext governance() {
        return new com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext("", "transcription",
                com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL, "local",
                Set.of("local"), false, "short-lived-media", false, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static MediaArtifact upload(MediaRuntime runtime, byte[] wav, String wavSha, int samples, String key)
            throws Exception {
        var pcm = PcmWav.decode(wav);
        assertThat(pcm.sampleRate()).isEqualTo(16_000);
        assertThat(pcm.samples()).hasSize(samples);
        var caller = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now());
        var upload = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "speech.wav", "audio/wav", wav.length,
                wavSha, "CONFIDENTIAL", Duration.ofMinutes(30), Map.of("sourceClockId", clockId(wavSha, samples),
                "sourceClockMappingEvidenceRef", clockEvidence(wavSha, samples), "sourceClockTicksPerSecond", 16_000,
                "sourceDurationTicks", samples)), key, caller, key + "-origin", WORKSPACE);
        runtime.appendChunk(TENANT, PRINCIPAL, upload.uploadId(), 0, wav);
        return runtime.completeUpload(TENANT, PRINCIPAL, upload.uploadId());
    }

    private static String clockId(String wavSha, int samples) {
        return "pcm-sample-clock:v1:" + MediaDevProjectRenderRuntime.sha256Hex(
                (wavSha + "\u0000" + 16_000 + "\u0000" + samples).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String clockEvidence(String wavSha, int samples) {
        return "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                (clockId(wavSha, samples) + "\n16000\n" + samples).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Mirrors the artifact store's durable admission record for the fixture upload (as the existing STT IT does). */
    private static void seedArtifactRow(MediaArtifact artifact, int samples) throws Exception {
        seedArtifactRow(artifact, "{\"sourceClockId\":\"fixture-clock\","
                + "\"sourceClockMappingEvidenceRef\":\"fixture-clock-evidence\","
                + "\"sourceClockTicksPerSecond\":1,\"sourceDurationTicks\":" + samples + "}");
    }

    private static void seedArtifactRow(MediaArtifact artifact, String metadataJson) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,"
                             + "content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json,scan_status,"
                             + "scan_policy_version,scanner_id,scanned_at) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'CLEAN',?,?,?) ON CONFLICT DO NOTHING")) {
            statement.setString(1, artifact.tenantId());
            statement.setString(2, artifact.artifactId());
            statement.setString(3, artifact.principalId());
            statement.setString(4, artifact.fileName());
            statement.setString(5, artifact.contentType());
            statement.setLong(6, artifact.sizeBytes());
            statement.setString(7, artifact.sha256());
            statement.setString(8, artifact.objectReference());
            statement.setString(9, artifact.classification());
            statement.setLong(10, artifact.createdAt().toEpochMilli());
            statement.setLong(11, artifact.expiresAt().toEpochMilli());
            statement.setString(12, metadataJson);
            statement.setString(13, "fixture-scan-policy/v1");
            statement.setString(14, "fixture-scanner/v1");
            statement.setLong(15, Instant.now().toEpochMilli());
            statement.executeUpdate();
        }
    }

    private static void seedArtifactRowWithVersion(MediaArtifact artifact, String metadataJson) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,version_id,file_name,"
                             + "content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json,scan_status,"
                             + "scan_policy_version,scanner_id,scanned_at) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'CLEAN',?,?,?) ON CONFLICT DO NOTHING")) {
            statement.setString(1, artifact.tenantId());
            statement.setString(2, artifact.artifactId());
            statement.setString(3, artifact.principalId());
            statement.setString(4, artifact.versionId());
            statement.setString(5, artifact.fileName());
            statement.setString(6, artifact.contentType());
            statement.setLong(7, artifact.sizeBytes());
            statement.setString(8, artifact.sha256());
            statement.setString(9, artifact.objectReference());
            statement.setString(10, artifact.classification());
            statement.setLong(11, artifact.createdAt().toEpochMilli());
            statement.setLong(12, artifact.expiresAt().toEpochMilli());
            statement.setString(13, metadataJson);
            statement.setString(14, "fixture-scan-policy/v1");
            statement.setString(15, "fixture-scanner/v1");
            statement.setLong(16, Instant.now().toEpochMilli());
            statement.executeUpdate();
        }
    }

    /**
     * Test-only bridge for this local-file/PostgreSQL composition. The PostgreSQL job store checks that every
     * completed output manifest references a CLEAN artifact version in its metadata database; mirror the local
     * artifact receipt before returning from upload completion, matching the admission boundary of the composed
     * durable store without weakening that check.
     */
    private static MediaArtifactStore localArtifactStoreWithPostgresRows(MediaArtifactStore delegate) {
        return (MediaArtifactStore) java.lang.reflect.Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(), new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    final Object result;
                    try {
                        result = method.invoke(delegate, arguments);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                    MediaArtifact completed = result == null ? null : switch (result) {
                        case MediaArtifact artifact -> artifact;
                        case UploadCompletionResult completion -> completion.artifact();
                        case ArtifactCompletionResult completion -> completion.artifact();
                        default -> null;
                    };
                    if (completed != null) {
                        try {
                            String metadata = JsonMapper.builder().build().writeValueAsString(completed.metadata());
                            seedArtifactRowWithVersion(completed, metadata);
                        } catch (Exception failure) {
                            throw new IllegalStateException(
                                    "Unable to mirror local Media artifact receipt into the PostgreSQL fixture", failure);
                        }
                    }
                    return result;
                });
    }

    private static Map<String, String> environment() {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "integration");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_E2E_DB_PASSWORD");
        env.put("MEDIA_E2E_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_S3_BUCKET", "media-e2e-speech");
        env.put("MEDIA_S3_REGION", "us-east-1");
        env.put("MEDIA_S3_ENDPOINT", stubUrl);
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_E2E_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_E2E_SECRET");
        env.put("MEDIA_E2E_ACCESS", "e2e-access");
        env.put("MEDIA_E2E_SECRET", "e2e-secret");
        return env;
    }

    /** TEST FIXTURE: deterministic ALLOW decision for the source-rights authority under test. */
    private static final class AllowPolicy implements PolicyEngine {
        @Override public CompletionStage<PolicyDecisionRecord> evaluate(
                com.ghatana.governance.PolicyEvaluationRequest request) {
            PolicyEvaluationContext context = new PolicyEvaluationContext(
                    request.principalId(), request.tenantId(), request.actionClass(),
                    request.targetType(), request.targetId(), request.toolId(),
                    request.criticality(), request.reversibility(), request.attributes(),
                    Instant.now(), request.correlationId(), request.verifiedContext());
            return CompletableFuture.completedFuture(new PolicyDecisionRecord(
                    "policy-decision-e2e", PolicyDecisionOutcome.ALLOW,
                    List.of("policy-v1:rule-allow-media"), List.of("rule-allow-media"),
                    List.of("e2e policy evaluation"), context, Instant.now(), null,
                    "policy-v1", List.of(PolicyReasonCode.POLICY_ALLOWED)));
        }
        @Override public CompletionStage<Boolean> policyExists(String policyId) {
            return CompletableFuture.completedFuture("policy-v1".equals(policyId));
        }
        @Override public CompletionStage<Boolean> policyExists(String policyId, String version) { return policyExists(policyId); }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.State lifecycleState() {
            return com.ghatana.governance.PolicyEngineLifecycle.State.OPEN;
        }
        @Override public long inFlightEvaluations() { return 0; }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new com.ghatana.governance.PolicyEngineLifecycle.Result(
                    com.ghatana.governance.PolicyEngineLifecycle.State.DRAINED, 0);
        }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.Result close(Duration timeout) {
            return new com.ghatana.governance.PolicyEngineLifecycle.Result(
                    com.ghatana.governance.PolicyEngineLifecycle.State.CLOSED, 0);
        }
    }
}
