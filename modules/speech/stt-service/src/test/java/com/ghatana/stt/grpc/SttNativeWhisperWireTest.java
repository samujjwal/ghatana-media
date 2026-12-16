package com.ghatana.stt.grpc;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.EngineStatus;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.SttEngineFactory;
import org.mockito.Mockito;
import java.util.ArrayList;
import com.ghatana.media.stt.api.TranscriptionOptions;
import com.ghatana.media.stt.engine.native_whisper.WhisperCppAdapter;
import com.ghatana.stt.core.grpc.proto.ConfidenceCalibration;
import com.ghatana.stt.core.grpc.proto.TimestampTimebase;
import com.ghatana.stt.core.grpc.proto.TranscribeRequest;
import com.ghatana.stt.core.grpc.proto.TranscribeResponse;
import com.ghatana.stt.core.grpc.proto.WordTiming;
import com.ghatana.stt.service.SttAudioInputDecoder;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in synthetic audio through the real decoder, JNI and wire mapper. No RPC or corpus admission. */
class SttNativeWhisperWireTest {
    @Test
    @EnabledIfSystemProperty(named = "media.whisper.tinySpeechFixture.enabled", matches = "true")
    void exportedTinyReturnsBoundedOrderedWordsWithoutInventingClockOrCalibration() throws Exception {
        Path model = Path.of(System.getenv("MEDIA_WHISPER_TINY_GGML"));
        Path fixture = Path.of(System.getenv("MEDIA_LOCAL_SPEECH_FIXTURE"));
        assertThat(Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.isRegularFile(fixture, LinkOption.NOFOLLOW_LINKS)).isTrue();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(model)) {
            byte[] block = new byte[65536];
            for (int count; (count = stream.read(block)) != -1;) digest.update(block, 0, count);
        }
        assertThat(HexFormat.of().formatHex(digest.digest()))
                .isEqualTo("a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059");
        String expected = normalize(System.getProperty("media.whisper.nativeSpeechFixture.expectedText", ""));
        assertThat(expected).isNotBlank();
        assertThat(Files.size(fixture)).isBetween(1L, SttAudioInputDecoder.MAX_INPUT_BYTES);
        var request = TranscribeRequest.newBuilder().setAudioData(ByteString.copyFrom(Files.readAllBytes(fixture)))
                .setSampleRate(16_000).setLanguage("en").build();
        var audio = SttAudioInputDecoder.decode(request.getAudioData().toByteArray(), null, request.getSampleRate(), 30);
        var config = SttConfig.builder().modelPath(model).modelId("whisper-tiny-dev-speech-fixture")
                .maxConcurrentRequests(1).maxAudioLengthSeconds(30).timeout(Duration.ofMinutes(3)).build();
        // Only the factory selection is substituted. Both generations own real JNI model handles.
        var workers = new ArrayList<WhisperCppAdapter>();
        try (var factory = Mockito.mockStatic(SttEngineFactory.class);
             var owner = AudioVideoLibrary.builder().withSttConfig(config).build()) {
            factory.when(() -> SttEngineFactory.create(Mockito.eq(config), Mockito.any())).thenAnswer(call -> {
                var worker = new WhisperCppAdapter(config, call.getArgument(1));
                workers.add(worker);
                return worker;
            });
            for (int generation = 0; generation < 2; generation++) {
                var engine = generation == 0 ? owner.getSttEngine() : owner.reloadSttModel(config.modelId());
                var result = engine.transcribe(audio, TranscriptionOptions.builder()
                        .language(Locale.forLanguageTag(request.getLanguage())).enableTimestamps(true)
                        .timeout(Duration.ofMinutes(3)).build());
                var response = TranscribeResponse.parseFrom(SttTranscriptionResponseMapper.toProto(result, audio)
                        .build().toByteArray());
                assertThat(normalize(response.getText())).isEqualTo(expected);
                assertThat(response.getLanguage()).isEqualTo("en");
                assertThat(response.getModelUsed()).isEqualTo(config.modelId());
                assertThat(response.getConfidenceCalibration()).isEqualTo(ConfidenceCalibration.CONFIDENCE_CALIBRATION_UNKNOWN);
                assertThat(response.getWordTimingTimebase()).isEqualTo(TimestampTimebase.TIMESTAMP_TIMEBASE_UNKNOWN);
                assertThat(normalize(response.getWordTimingsList().stream().map(WordTiming::getWord)
                        .collect(Collectors.joining(" ")))).isEqualTo(expected);
                long previousEnd = 0;
                for (WordTiming word : response.getWordTimingsList()) {
                    assertThat(word.getStartMs()).isGreaterThanOrEqualTo(previousEnd);
                    assertThat(word.getEndMs()).isGreaterThan(word.getStartMs());
                    assertThat(word.getEndMs() * audio.sampleRate()).isLessThanOrEqualTo(audio.getSampleCount() * 1000L);
                    previousEnd = word.getEndMs();
                }
                engine.close();
                assertThat(workers.get(generation).getStatus().state()).isEqualTo(EngineStatus.State.READY);
                assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.UNLOADED);
                assertThat(workers.get(generation).getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
            }
            assertThat(workers).hasSize(2);
        }
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ").strip();
    }
}
