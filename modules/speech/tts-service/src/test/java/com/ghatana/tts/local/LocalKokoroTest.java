package com.ghatana.tts.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Synthetic fixtures (fake python, synthetic voice packs). Proves wiring and bounds, not voice quality. */
class LocalKokoroTest {
    @TempDir Path dir;

    @Test void workerCpuThreadSettingIsBoundedAndDefaultsToFour() {
        assertThat(LocalKokoroTtsProvider.cpuThreadsFrom(Map.of())).isEqualTo(4);
        for (int threads = 1; threads <= 4; threads++) {
            assertThat(LocalKokoroTtsProvider.cpuThreadsFrom(Map.of(
                    LocalKokoroTtsProvider.ENV_CPU_THREADS, Integer.toString(threads)))).isEqualTo(threads);
        }
        for (String invalid : List.of("0", "5", "-1", "two", "2.0")) {
            assertThatThrownBy(() -> LocalKokoroTtsProvider.cpuThreadsFrom(Map.of(
                    LocalKokoroTtsProvider.ENV_CPU_THREADS, invalid))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] wav24k(int samples) throws Exception {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) pcm[i * 2] = (byte) i;
        AudioFormat format = new AudioFormat(24_000, 16, 1, true, false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), format, samples),
                AudioFileFormat.Type.WAVE, out);
        return out.toByteArray();
    }

    /** Fake "python": copies a prepared WAV to the --out argument (ignores everything else). */
    private Path fakePython(Path wav, String preamble) throws Exception {
        Path script = dir.resolve("fake-python");
        Files.writeString(script, """
                #!/bin/bash
                %s
                out=""
                while [ $# -gt 0 ]; do if [ "$1" = "--out" ]; then out="$2"; fi; shift; done
                cp "%s" "$out"
                echo '{"sampleRate":24000}'
                """.formatted(preamble, wav));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }

    private LocalModelInstall install(Path sidecar, String spdx) throws Exception {
        Path modelDir = Files.createDirectories(dir.resolve("kokoro-82m/voices"));
        modelDir = modelDir.getParent();
        byte[] weights = "synthetic-kokoro-weights".getBytes(StandardCharsets.UTF_8);
        byte[] voice = "synthetic-voice".getBytes(StandardCharsets.UTF_8);
        byte[] licence = "synthetic apache".getBytes(StandardCharsets.UTF_8);
        Files.write(modelDir.resolve("kokoro-v1_0.pth"), weights);
        Files.write(modelDir.resolve("voices/af_heart.pt"), voice);
        Files.write(modelDir.resolve("LICENSE-Apache-2.0.txt"), licence);
        String json = """
                {"schema":"ghatana.media.local-model-manifest.v1","modelKey":"kokoro-82m",
                 "modality":"TEXT_TO_SPEECH","modelId":"fixture/kokoro","source":{"url":"https://example.invalid/k","revision":"rev-k"},
                 "files":[{"role":"WEIGHTS","path":"kokoro-v1_0.pth","sha256":"%s","sizeBytes":%d},
                          {"role":"VOICE","path":"voices/af_heart.pt","sha256":"%s","sizeBytes":%d},
                          {"role":"LICENSE","path":"LICENSE-Apache-2.0.txt","sha256":"%s","sizeBytes":%d}],
                 "license":{"spdx":"%s","licenseSourceUrl":"https://example.invalid/l","verifiedOn":"2026-11-14"},
                 "ownerDecision":{"date":"2026-11-14","quote":"%s","licenseStatement":"%s"},
                 "attribution":{"noticeRequired":true,"notice":"fixture"},
                 "admission":{"scope":"ARTIFACT_IDENTITY_AND_LICENSE_ONLY","productionEligible":false},
                 "verifiedLanguages":["en"],"voiceCloning":"NOT_SUPPORTED",
                 "runtime":{"name":"kokoro","version":"fixture","executableSha256":"%s"}}
                """.formatted(sha(weights), weights.length, sha(voice), voice.length, sha(licence), licence.length,
                spdx, LocalModelManifest.OWNER_DECISION_QUOTE, LocalModelManifest.OWNER_LICENSE_STATEMENT,
                LocalModelManifest.sha256(sidecar));
        Files.writeString(modelDir.resolve("manifest.json"), json);
        return LocalModelInstall.inspect(modelDir, LocalKokoroTtsProvider.MODEL_KEY,
                LocalModelManifest.Modality.TEXT_TO_SPEECH);
    }

    private LocalKokoroSynthesizer synthesizer(String preamble) throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(2400)), preamble);
        LocalModelInstall install = install(sidecar, "Apache-2.0");
        return LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, sidecar,
                Duration.ofSeconds(20));
    }

    @Test
    void synthesizesValidatesAndExposesOnlyManifestListedVoices() throws Exception {
        var synthesizer = synthesizer("");
        assertThat(synthesizer.voices()).containsExactly("af_heart");
        var result = synthesizer.synthesize("hello world", "af_heart", 1.0, Duration.ofSeconds(10),
                BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(result.sampleRate()).isEqualTo(24_000);
        assertThat(result.samples()).isEqualTo(2400);
        assertThat(result.durationMillis()).isEqualTo(100);
        assertThat(result.wav()).startsWith('R', 'I', 'F', 'F');
    }

    @Test
    void voiceCapabilitiesReflectTheConfiguredSidecarMode() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)), "");
        LocalModelInstall install = install(sidecar, "Apache-2.0");
        byte[] spanish = "synthetic Spanish voice".getBytes(StandardCharsets.UTF_8);
        Files.write(install.modelDir().resolve("voices/ef_dora.pt"), spanish);
        Path manifest = install.modelDir().resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest).replace("\"files\":[", "\"files\":["
                + "{\"role\":\"VOICE\",\"path\":\"voices/ef_dora.pt\",\"sha256\":\"" + sha(spanish)
                + "\",\"sizeBytes\":" + spanish.length + "},"));
        install = LocalModelInstall.inspect(install.modelDir(), LocalKokoroTtsProvider.MODEL_KEY,
                LocalModelManifest.Modality.TEXT_TO_SPEECH);
        assertThat(install.usable()).isTrue();
        var oneShot = LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, sidecar,
                Duration.ofSeconds(10));
        assertThat(oneShot.voices()).containsExactly("af_heart");
        assertThatThrownBy(() -> oneShot.synthesize("hola", "ef_dora", 1.0, Duration.ofSeconds(5),
                BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalTtsException.class,
                        error -> assertThat(error.code()).isEqualTo(LocalTtsException.Code.VOICE_NOT_ADMITTED));
        var config = LocalKokoroWorker.Config.of(python, sidecar, install.modelDir(), manifest);
        try (var worker = new LocalKokoroWorker(config, "0".repeat(64), () -> true)) {
            var persistent = LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, sidecar,
                    Duration.ofSeconds(10), worker);
            assertThat(persistent.voices()).containsExactlyInAnyOrder("af_heart", "ef_dora");
            assertThat(worker.startCount()).isZero();
        }
    }

    @Test
    void configuredVoiceSelectionIsBoundToVerifiedPacksAndFailsClosed() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)), "");
        LocalModelInstall install = install(sidecar, "Apache-2.0");
        byte[] otherVoice = "another verified voice".getBytes(StandardCharsets.UTF_8);
        Files.write(install.modelDir().resolve("voices/am_michael.pt"), otherVoice);
        Path manifest = install.modelDir().resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest).replace("\"files\":[", "\"files\":["
                + "{\"role\":\"VOICE\",\"path\":\"voices/am_michael.pt\",\"sha256\":\"" + sha(otherVoice)
                + "\",\"sizeBytes\":" + otherVoice.length + "},"));
        Files.createDirectories(dir.resolve("models"));
        Files.move(install.modelDir(), dir.resolve("models/kokoro-82m"));
        var base = new java.util.HashMap<>(java.util.Map.of("MEDIA_LOCAL_MODEL_ROOT", dir.toString(),
                "MEDIA_KOKORO_PYTHON", python.toString(), "MEDIA_KOKORO_SCRIPT", sidecar.toString()));
        var unrestricted = LocalKokoroTtsProvider.fromEnvironment(base);
        assertThat(unrestricted.voices()).containsExactlyInAnyOrder("af_heart", "am_michael");
        unrestricted.close();
        base.put("MEDIA_KOKORO_VOICES", "af_heart");
        var selected = LocalKokoroTtsProvider.fromEnvironment(base);
        assertThat(selected.voices()).containsExactly("af_heart");
        assertThatThrownBy(() -> selected.synthesizer().synthesize("hello", "am_michael", 1.0,
                Duration.ofSeconds(5), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalTtsException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.VOICE_NOT_ADMITTED));
        selected.close();
        for (String invalid : new String[]{"", "unknown_voice", "af_heart,", "af_heart,af_heart", "../af_heart"}) {
            base.put("MEDIA_KOKORO_VOICES", invalid);
            var refused = LocalKokoroTtsProvider.fromEnvironment(base);
            assertThat(refused.ready()).as(invalid).isFalse();
            assertThat(refused.voices()).isEmpty();
            refused.close();
        }
    }

    @Test
    void unlistedVoicesBadSpeedAndHostileTextAreRefusedBeforeAnyProcessStarts() throws Exception {
        var synthesizer = synthesizer("touch " + dir.resolve("started"));
        for (String voice : new String[]{"af_bella", "../voices/af_heart", "af_heart;id", ""}) {
            assertThatThrownBy(() -> synthesizer.synthesize("hi", voice, 1.0, Duration.ofSeconds(5),
                    BoundedProcessRunner.CancellationToken.NEVER))
                    .isInstanceOfSatisfying(LocalTtsException.class,
                            e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.VOICE_NOT_ADMITTED));
        }
        for (double speed : new double[]{0.1, 5.0, Double.NaN}) {
            assertThatThrownBy(() -> synthesizer.synthesize("hi", "af_heart", speed, Duration.ofSeconds(5),
                    BoundedProcessRunner.CancellationToken.NEVER)).isInstanceOf(LocalTtsException.class);
        }
        for (String text : new String[]{"", "   ", "a".repeat(LocalKokoroSynthesizer.MAX_TEXT_CHARS + 1), "nul\0byte"}) {
            assertThatThrownBy(() -> synthesizer.synthesize(text, "af_heart", 1.0, Duration.ofSeconds(5),
                    BoundedProcessRunner.CancellationToken.NEVER))
                    .isInstanceOfSatisfying(LocalTtsException.class,
                            e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.INVALID_INPUT));
        }
        assertThat(dir.resolve("started")).doesNotExist();
    }

    @Test
    void jobLaneRejectsMalformedExplicitControlsBeforeStartingTheWorker() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path started = dir.resolve("started");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(2400)), "touch " + started);
        var provider = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar);
        try {
            var artifact = new MediaArtifact("tenant", "principal", "source", "source.txt", "text/plain", 4,
                    "a".repeat(64), "local://source", "INTERNAL", Instant.now(), Instant.now().plusSeconds(60), Map.of());
            var attempt = new ProviderAttemptContext("tenant", "job", "request", 1, 1, "a".repeat(64));
            for (var controls : List.of(Map.<String, Object>of("voice", 42), Map.<String, Object>of("voice", " "),
                    Map.<String, Object>of("voice", "unlisted"), Map.<String, Object>of("speakingRate", "fast"),
                    Map.<String, Object>of("speakingRate", 3.0),
                    java.util.Collections.<String, Object>singletonMap("voice", null),
                    java.util.Collections.<String, Object>singletonMap("speakingRate", null),
                    java.util.Collections.<String, Object>singletonMap("audioEncoding", null),
                    java.util.Collections.<String, Object>singletonMap("pitch", null))) {
                var parameters = new java.util.HashMap<String, Object>(controls);
                parameters.put("text", "Hello world.");
                var request = new ProcessingJobRequest("request", "tenant", "principal", "correlation", "source",
                        JobType.TEXT_TO_SPEECH, "", parameters);
                var result = provider.processAttempt(new ProcessingContext(request, artifact, new Cancellation()), attempt).join();
                assertThat(result.finality()).as(controls.toString()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                assertThat(started).doesNotExist();
            }
            var request = new ProcessingJobRequest("request", "tenant", "principal", "correlation", "source",
                    JobType.TEXT_TO_SPEECH, "", Map.of("text", "Hello world.", "voice", "en-US-default", "speakingRate", 1.0));
            var result = provider.processAttempt(new ProcessingContext(request, artifact, new Cancellation()), attempt).join();
            assertThat(result.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(result.result()).containsEntry("voice", "af_heart");
            assertThat(started).exists();
        } finally {
            provider.close();
        }
    }

    @Test
    void readbackRejectsMissingSamplesSilenceAndConstantOffsets() throws Exception {
        byte[] complete = wav24k(5000);
        assertThat(LocalKokoroSynthesizer.validate(complete)).containsExactly(24_000L, 5000L);
        for (int missing : new int[]{1, 2, 100}) {
            byte[] truncated = java.util.Arrays.copyOf(complete, complete.length - missing);
            assertThatThrownBy(() -> LocalKokoroSynthesizer.validate(truncated))
                    .isInstanceOfSatisfying(LocalTtsException.class,
                            e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.OUTPUT_INVALID));
        }
        for (byte value : new byte[]{0, 1, -1}) {
            java.util.Arrays.fill(complete, complete.length - 10_000, complete.length, value);
            assertThatThrownBy(() -> LocalKokoroSynthesizer.validate(complete))
                    .isInstanceOfSatisfying(LocalTtsException.class,
                            e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.OUTPUT_INVALID));
        }
    }

    @Test
    void timeoutAndGarbageOutputAreTypedFailures() throws Exception {
        assertThatThrownBy(() -> synthesizer("sleep 30").synthesize("hi", "af_heart", 1.0,
                Duration.ofMillis(400), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalTtsException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.TIMEOUT));
        assertThatThrownBy(() -> LocalKokoroSynthesizer.validate("not a wav".getBytes()))
                .isInstanceOfSatisfying(LocalTtsException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalTtsException.Code.OUTPUT_INVALID));
    }

    @Test
    void sidecarScriptThatDoesNotMatchThePinnedDigestIsNotUsable() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)), "");
        LocalModelInstall install = install(sidecar, "Apache-2.0");
        Files.writeString(sidecar, "# tampered\n");
        assertThat(LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, sidecar,
                Duration.ofSeconds(5))).isNull();
    }

    @Test
    void supportedEncodingsReflectWhatTheHostCanReallyProduce() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)), "");
        Path lame = dir.resolve("fake-ffmpeg-lame");
        Files.writeString(lame, "#!/bin/bash\necho ' A....D libmp3lame'\n");
        Files.setPosixFilePermissions(lame, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path bare = dir.resolve("fake-ffmpeg-bare");
        Files.writeString(bare, "#!/bin/bash\necho ' A....D aac'\n");
        Files.setPosixFilePermissions(bare, PosixFilePermissions.fromString("rwxr-xr-x"));

        var wavOnly = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar);
        assertThat(wavOnly.supportedEncodings()).containsExactlyInAnyOrder("LINEAR16", "WAV");
        var noCodec = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar, bare);
        assertThat(noCodec.supportedEncodings()).containsExactlyInAnyOrder("LINEAR16", "WAV");
        var withMp3 = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar, lame);
        assertThat(withMp3.supportedEncodings()).containsExactlyInAnyOrder("LINEAR16", "WAV", "MP3");
        assertThat(new LocalKokoroTtsProvider(LocalModelInstall.absent("none"), python, sidecar, lame)
                .supportedEncodings()).isEmpty();
    }

    @Test
    void warmUpRunsOneRealSynthesisOnlyWhenTheProfileIsReady() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)),
                "echo run >> " + dir.resolve("runs"));
        var provider = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar);
        assertThat(provider.warmUp().get(30, java.util.concurrent.TimeUnit.SECONDS)).isGreaterThanOrEqualTo(0L);
        assertThat(Files.readAllLines(dir.resolve("runs"))).hasSize(1);
        provider.close();
        var notReady = new LocalKokoroTtsProvider(LocalModelInstall.absent("none"), python, sidecar);
        assertThat(notReady.warmUp().get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(-1L);
        assertThat(Files.readAllLines(dir.resolve("runs"))).hasSize(1);
    }

    @Test
    void providerIsReadyOnlyForAVerifiedApacheManifestAndStaysNonProductionEligible() throws Exception {
        Path sidecar = Files.writeString(dir.resolve("kokoro_synth.py"), "# sidecar fixture\n");
        Path python = fakePython(Files.write(dir.resolve("clip.wav"), wav24k(240)), "");
        var provider = new LocalKokoroTtsProvider(install(sidecar, "Apache-2.0"), python, sidecar);
        assertThat(provider.ready()).isTrue();
        assertThat(provider.capabilities()).containsExactly(JobType.TEXT_TO_SPEECH);
        assertThat(provider.productionEligible()).isFalse();
        assertThat(provider.voices()).containsExactly("af_heart");
        provider.close();

        var wrongLicence = new LocalKokoroTtsProvider(install(sidecar, "GPL-3.0-only"), python, sidecar);
        assertThat(wrongLicence.ready()).isFalse();
        assertThat(wrongLicence.voices()).isEmpty();
        assertThat(new LocalKokoroTtsProvider(LocalModelInstall.absent("none"), python, sidecar).ready()).isFalse();
        assertThat(new LocalKokoroTtsProvider(java.util.Map.of()).ready()).isFalse();
    }
}
