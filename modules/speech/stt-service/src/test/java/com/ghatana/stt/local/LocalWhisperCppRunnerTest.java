package com.ghatana.stt.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.mockito.Mockito.*;

class LocalWhisperCppRunnerTest {
    @TempDir Path dir;

    @Test
    void pinnedRuntimeRejectsChangedExtraOrLinkedLibrariesAndWritableMounts() throws Exception {
        Path runtime = Files.createDirectory(dir.resolve("runtime"));
        Path cli = LocalSpeechTestSupport.fakeCli(runtime, GOOD, 0, "");
        Path library = Files.writeString(runtime.resolve("libfixture.so.1"), "library");
        Path model = Files.writeString(dir.resolve("model.bin"), "model");
        var manifest = mock(LocalModelManifest.class);
        when(manifest.runtime()).thenReturn(new LocalModelManifest.RuntimeBinding("whisper.cpp", "test", "",
                LocalModelManifest.sha256(cli), "", Set.of(), Map.of(library.getFileName().toString(),
                LocalModelManifest.sha256(library))));
        when(manifest.first(LocalModelManifest.FileRole.WEIGHTS)).thenReturn(
                new LocalModelManifest.FileEntry(LocalModelManifest.FileRole.WEIGHTS, "model.bin", "a".repeat(64), 5));
        var runner = LocalWhisperCppRunner.forVerified(manifest, model, cli, 1, Duration.ofSeconds(10));
        assertThat(runner).isNotNull();
        if (!Files.getFileStore(model).isReadOnly()) {
            assertThat(LocalWhisperCppRunner.forVerified(manifest, model, cli, 1, Duration.ofSeconds(10), true)).isNull();
        }
        Path extra = Files.writeString(runtime.resolve("libextra.so"), "extra");
        assertThat(runner.executableMatchesPin()).isFalse();
        Files.delete(extra);
        Files.writeString(library, "changed");
        assertThat(runner.executableMatchesPin()).isFalse();
        Files.delete(library);
        Files.createSymbolicLink(library, model);
        assertThat(runner.executableMatchesPin()).isFalse();
    }

    private LocalWhisperCppRunner runner(Path cli) throws Exception {
        Path model = Files.writeString(dir.resolve("m.bin"), "weights");
        return new LocalWhisperCppRunner(new LocalWhisperCppRunner.Config(cli, model, "a".repeat(64), 2,
                Duration.ofSeconds(20)));
    }

    private static final String GOOD = """
            {"transcription":[
              {"offsets":{"from":0,"to":1500},"text":" Hello there."},
              {"offsets":{"from":1500,"to":3000},"text":" General Kenobi."},
              {"offsets":{"from":3000,"to":3200},"text":"   "}]}""";

    @Test
    void parsesSegmentsAndJoinsTrimmedText() throws Exception {
        LocalWhisperCppRunner runner = runner(LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, ""));
        var result = runner.transcribe(LocalSpeechTestSupport.tinyWav16k(), "en", Duration.ofSeconds(10),
                BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(result.text()).isEqualTo("Hello there. General Kenobi.");
        assertThat(result.segments()).extracting(LocalWhisperCppRunner.Segment::startMillis)
                .containsExactly(0L, 1500L);
        assertThat(result.modelSha256()).isEqualTo("a".repeat(64));
    }

    @Test
    void timedTranscriptionUsesTheSameWordSplitOutputAndWithholdsUncertainTimes() throws Exception {
        String words = """
                {"transcription":[
                  {"offsets":{"from":0,"to":300},"text":" Hello", "tokens":[{"id":100,"text":" Hello","p":0.9}]},
                  {"offsets":{"from":300,"to":600},"text":" there.", "tokens":[{"id":101,"text":" there.","p":0.9}]}]}
                """;
        byte[] audio = LocalSpeechTestSupport.tinyWav16k();
        var timed = runner(LocalSpeechTestSupport.fakeCli(dir, words, 0, ""))
                .transcribeTimed(audio, "en", Duration.ofSeconds(10), BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(timed.transcription().text()).isEqualTo("Hello there.");
        assertThat(timed.alignment()).isPresent();
        assertThat(timed.alignment().orElseThrow().words()).extracting(WhisperWordAlignment.Word::startMillis)
                .containsExactly(0L, 300L);
        var uncertain = runner(LocalSpeechTestSupport.fakeCli(dir, words.replace("0.9", "0.2"), 0, ""))
                .transcribeTimed(audio, "en", Duration.ofSeconds(10), BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(uncertain.transcription().text()).isEqualTo("Hello there.");
        assertThat(uncertain.alignment()).isEmpty();
    }

    @Test
    void oversizedOptionalTokenOutputFallsBackToBoundedOrdinaryTranscript() throws Exception {
        String preamble = """
                for arg in "$@"; do
                  if [ "$arg" = "-ojf" ]; then
                    base=""
                    while [ $# -gt 0 ]; do if [ "$1" = "-of" ]; then base="$2"; fi; shift; done
                    head -c 3145728 /dev/zero > "$base.json"
                    exit 0
                  fi
                done
                """;
        var runner = runner(LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, preamble));
        var result = runner.transcribeWithTokenTiming(LocalSpeechTestSupport.tinyWav16k(), "en",
                Duration.ofSeconds(10), BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(result.transcription().text()).isEqualTo("Hello there. General Kenobi.");
        assertThat(result.alignment()).isEmpty();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "MEDIA_WHISPER_TIMED_TEST_CLI", matches = ".+")
    void nativeTimedTranscriptionReportsOnlyBoundedObservedWords() throws Exception {
        Path cli = Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_CLI"));
        Path model = Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_MODEL"));
        byte[] audio = PcmWav.toMono16k(Files.readAllBytes(Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_WAV"))));
        var nativeRunner = new LocalWhisperCppRunner(new LocalWhisperCppRunner.Config(cli, model,
                LocalModelManifest.sha256(model), 2, Duration.ofSeconds(90)));
        var result = nativeRunner.transcribeTimed(audio, "en", Duration.ofSeconds(90),
                BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(result.transcription().text()).isNotBlank();
        boolean expectAlignment = Boolean.parseBoolean(System.getenv().getOrDefault(
                "MEDIA_WHISPER_TIMED_TEST_EXPECT_ALIGNMENT", "true"));
        assertThat(result.alignment().isPresent()).isEqualTo(expectAlignment);
        if (result.alignment().isEmpty()) return;
        var words = result.alignment().orElseThrow().words();
        assertThat(words).isNotEmpty();
        long previous = 0;
        long duration = PcmWav.decode(audio).samples().length / 16L;
        for (var word : words) {
            assertThat(word.startMillis()).isGreaterThanOrEqualTo(previous);
            assertThat(word.endMillis()).isGreaterThan(word.startMillis()).isLessThanOrEqualTo(duration);
            previous = word.endMillis();
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "MEDIA_WHISPER_TIMED_TEST_CLI", matches = ".+")
    void nativeTokenTimingPreservesSegmentTranscriptAndBindsObservedWords() throws Exception {
        Path cli = Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_CLI"));
        Path model = Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_MODEL"));
        byte[] audio = PcmWav.toMono16k(Files.readAllBytes(Path.of(System.getenv("MEDIA_WHISPER_TIMED_TEST_WAV"))));
        var runner = new LocalWhisperCppRunner(new LocalWhisperCppRunner.Config(cli, model,
                LocalModelManifest.sha256(model), 2, Duration.ofSeconds(90)));
        var timed = runner.transcribeWithTokenTiming(audio, "en", Duration.ofSeconds(90),
                BoundedProcessRunner.CancellationToken.NEVER);
        var ordinary = runner.transcribe(audio, "en", Duration.ofSeconds(90), BoundedProcessRunner.CancellationToken.NEVER);
        assertThat(timed.transcription().text()).isEqualTo(ordinary.text());
        assertThat(timed.transcription().segments()).isEqualTo(ordinary.segments());
        boolean expected = Boolean.parseBoolean(System.getenv().getOrDefault("MEDIA_WHISPER_TIMED_TEST_EXPECT_ALIGNMENT", "true"));
        assertThat(timed.alignment().isPresent()).isEqualTo(expected);
        timed.alignment().ifPresent(alignment -> {
            assertThat(alignment.timingBasis()).isEqualTo("WHISPER_TOKEN_TIMESTAMPS");
            assertThat(alignment.inputWavSha256()).isEqualTo(WhisperWordAlignment.sha256(audio));
            assertThat(alignment.words()).isNotEmpty();
        });
    }

    @Test
    void nonZeroExitTimeoutCancellationAndGarbageOutputAreTypedFailures() throws Exception {
        byte[] wav = LocalSpeechTestSupport.tinyWav16k();
        assertThatThrownBy(() -> runner(LocalSpeechTestSupport.fakeCli(dir, GOOD, 3, "")).transcribe(
                wav, "en", Duration.ofSeconds(10), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalSpeechException.Code.PROCESS_FAILED));
        assertThatThrownBy(() -> runner(LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, "sleep 30")).transcribe(
                wav, "en", Duration.ofMillis(400), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalSpeechException.Code.TIMEOUT));
        assertThatThrownBy(() -> runner(LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, "sleep 30")).transcribe(
                wav, "en", Duration.ofSeconds(10), () -> true))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalSpeechException.Code.CANCELLED));
        assertThatThrownBy(() -> runner(LocalSpeechTestSupport.fakeCli(dir, "not json", 0, "")).transcribe(
                wav, "en", Duration.ofSeconds(10), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        e -> assertThat(e.code()).isEqualTo(LocalSpeechException.Code.OUTPUT_INVALID));
    }

    @Test
    void rejectsNonWavAutoLanguageAndOversizedInputBeforeAnyProcessStarts() throws Exception {
        Path marker = dir.resolve("started");
        LocalWhisperCppRunner runner = runner(
                LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, "touch " + marker));
        byte[] wav = LocalSpeechTestSupport.tinyWav16k();
        for (Runnable attempt : List.<Runnable>of(
                () -> call(runner, "not a wav at all, definitely".repeat(4).getBytes(), "en"),
                () -> call(runner, wav, "auto"),
                () -> call(runner, wav, "en; rm -rf /"),
                () -> call(runner, new byte[LocalWhisperCppRunner.MAX_INPUT_BYTES + 1], "en"))) {
            assertThatThrownBy(attempt::run).hasCauseInstanceOf(LocalSpeechException.class);
        }
        assertThat(marker).doesNotExist();
    }

    private static void call(LocalWhisperCppRunner runner, byte[] audio, String language) {
        try {
            runner.transcribe(audio, language, Duration.ofSeconds(5), BoundedProcessRunner.CancellationToken.NEVER);
        } catch (LocalSpeechException typed) {
            assertThat(typed.code()).isEqualTo(LocalSpeechException.Code.INVALID_INPUT);
            throw new IllegalStateException(typed);
        }
    }

    @Test
    void shellMetacharactersInStagedPathsNeverReachAShell() throws Exception {
        // Arguments are an array, so even a hostile-looking cwd name is passed literally.
        Path odd = Files.createDirectories(dir.resolve("a b;$(touch pwned)"));
        Path cli = LocalSpeechTestSupport.fakeCli(odd, GOOD, 0, "");
        Path model = Files.writeString(odd.resolve("m.bin"), "w");
        var runner = new LocalWhisperCppRunner(new LocalWhisperCppRunner.Config(cli, model, "b".repeat(64), 1,
                Duration.ofSeconds(10)));
        assertThat(runner.transcribe(LocalSpeechTestSupport.tinyWav16k(), "en", Duration.ofSeconds(5),
                BoundedProcessRunner.CancellationToken.NEVER).text()).isEqualTo("Hello there. General Kenobi.");
        assertThat(dir.resolve("pwned")).doesNotExist();
    }

    @Test
    void executableReplacementAfterRunnerCreationIsRefusedBeforeProcessDispatch() throws Exception {
        Path marker = dir.resolve("replaced-runtime-ran");
        Path cli = LocalSpeechTestSupport.fakeCli(dir, GOOD, 0, "touch " + marker);
        LocalWhisperCppRunner runner = runner(cli);
        assertThat(runner.executableMatchesPin()).isTrue();

        Files.writeString(cli, "#!/bin/bash\ntouch '" + marker + "'\necho replaced-runtime\n");
        assertThat(runner.executableMatchesPin()).isFalse();
        assertThatThrownBy(() -> runner.transcribe(LocalSpeechTestSupport.tinyWav16k(), "en",
                Duration.ofSeconds(5), BoundedProcessRunner.CancellationToken.NEVER))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        error -> assertThat(error.code()).isEqualTo(LocalSpeechException.Code.RUNTIME_UNAVAILABLE));
        assertThat(marker).doesNotExist();
    }
}
