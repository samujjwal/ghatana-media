package com.ghatana.media.tts.engine.onnx;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.config.TtsConfig;
import com.ghatana.media.tts.api.SynthesisOptions;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import com.ghatana.media.tts.phoneme.PiperPhonemizeProcessConverter;
import com.ghatana.media.tts.phoneme.TextToPhonemeConverter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in local evaluation of the exact LJSpeech-medium Piper candidate pinned
 * in wave2-reference-candidates.v1.json. Proves real decodable 22,050 Hz PCM,
 * exact phoneme symbol coverage against the sidecar map, and engine honesty.
 * This candidate remains REVIEW_ONLY: this test does not establish voice
 * likeness/distribution rights, independent quality, or production admission.
 * The opt-in configuration pins the model, model card, binary, bundled
 * libraries, and espeak-ng data tree.
 */
class PiperOnnxEngineRealSynthesisTest {

    private static final String MODEL_ENV = "GHATANA_MEDIA_PIPER_VOICE_MODEL";
    private static final String MODEL_SHA256 =
            "6f52a751e2349abe7a76735eb09dc1875298c77ea2342ffd2fef79ff81b87f22";
    private static final String SIDECAR_SHA256 =
            "141d612cc0a95ed7efc1ca936b845c2364967f2e9217c5dbfcf69fc4d6c65860";
    private static final String MODEL_CARD_SHA256 =
            "fbee1529c89d36b3fe76d7e9f3f832dce17f44900a52d76a9bda735654766b4d";
    private static final String PHONEMIZE_SHA256 =
            "57b9048572c14926eea17d9b0c6d6035a26ea7605af850d000dcd97dbd91b501";
    private static final int VOICE_SAMPLE_RATE = 22_050;

    @Test
    void canonicalPhonemizationUsesOnlySidecarMappedSymbols() throws Exception {
        Optional<TextToPhonemeConverter> created = phonemizeConverter();
        assertThat(created).isPresent();
        TextToPhonemeConverter converter = created.get();
        assertThat(converter.qualityTier()).isEqualTo(10);
        String phonemes = converter.convert("Hello world.", Locale.ENGLISH);
        assertThat(phonemes).isNotBlank();
        var sidecar = sidecarMap();
        for (String symbol : phonemes.split("")) {
            if (symbol.isBlank()) continue;
            assertThat(sidecar.containsKey(symbol))
                    .as("phoneme symbol %s must exist in the voice sidecar map", symbol)
                    .isTrue();
        }
    }

    @Test
    void pinnedVoiceSynthesizesRealDecodablePcm() throws Exception {
        Path model = pinnedModel();
        Path sidecar = model.resolveSibling(model.getFileName() + ".json");
        assertThat(sha256(sidecar)).isEqualTo(SIDECAR_SHA256);
        Path modelCard = model.resolveSibling("en_US-ljspeech-medium.MODEL_CARD");
        assertThat(sha256(modelCard)).isEqualTo(MODEL_CARD_SHA256);

        TtsConfig config = TtsConfig.builder()
                .voiceModelPath(model)
                .defaultVoiceId("en_US-ljspeech-medium")
                .availableVoices(List.of("en_US-ljspeech-medium"))
                .sampleRate(VOICE_SAMPLE_RATE)
                .maxConcurrentRequests(2)
                .enableProsody(false)
                .enableVoiceCloning(false)
                .enableStreaming(true)
                .build();

        try (PiperOnnxEngine engine = new PiperOnnxEngine(config, new AudioVideoLibrary.LibraryState())) {
            AudioData audio = engine.synthesize("Hello world.", SynthesisOptions.defaults());
            assertThat(audio).isNotNull();
            assertThat(audio.sampleRate()).isEqualTo(VOICE_SAMPLE_RATE);
            assertThat(audio.channels()).isEqualTo(1);
            assertThat(audio.bitsPerSample()).isEqualTo(16);
            assertThat(audio.data().length).isGreaterThan(VOICE_SAMPLE_RATE / 4);
            ByteBuffer pcm = ByteBuffer.wrap(audio.data()).order(ByteOrder.LITTLE_ENDIAN);
            int nonZero = 0;
            int peak = 0;
            while (pcm.remaining() >= 2) {
                int sample = pcm.getShort();
                peak = Math.max(peak, Math.abs(sample));
                if (sample != 0) nonZero++;
            }
            assertThat(nonZero).as("synthesized PCM must contain real samples")
                    .isGreaterThan(VOICE_SAMPLE_RATE / 10);
            assertThat(peak).as("synthesized PCM must be non-silent").isGreaterThan(100);
            AudioData repeatedAudio = engine.synthesize("Repeated use.", SynthesisOptions.defaults());
            assertThat(repeatedAudio).isNotNull();
            assertThat(repeatedAudio.sampleRate()).isEqualTo(VOICE_SAMPLE_RATE);
            assertThat(repeatedAudio.channels()).isEqualTo(1);
            assertThat(repeatedAudio.bitsPerSample()).isEqualTo(16);
            assertThat(repeatedAudio.data().length).isGreaterThan(VOICE_SAMPLE_RATE / 10);
            ByteBuffer repeatedPcm = ByteBuffer.wrap(repeatedAudio.data()).order(ByteOrder.LITTLE_ENDIAN);
            boolean repeatedHasSignal = false;
            while (repeatedPcm.remaining() >= 2) {
                if (repeatedPcm.getShort() != 0) repeatedHasSignal = true;
            }
            assertThat(repeatedHasSignal).as("repeated synthesis must return non-silent PCM").isTrue();
            double seconds = audio.data().length / 2.0 / VOICE_SAMPLE_RATE;
            System.out.printf("PIPER_REAL_SYNTH voice=en_US-ljspeech-medium usage=LOCAL_EVALUATION "
                            + "status=REVIEW_ONLY modelSha256=%s sidecarSha256=%s modelCardSha256=%s "
                            + "phonemizerSha256=%s engineUses=2 "
                            + "sampleRate=%d pcmSeconds=%.3f peak=%d nonZeroSamples=%d%n",
                    MODEL_SHA256, SIDECAR_SHA256, MODEL_CARD_SHA256, PHONEMIZE_SHA256,
                    VOICE_SAMPLE_RATE, seconds, peak, nonZero);
        }
    }

    private static Optional<TextToPhonemeConverter> phonemizeConverter() throws Exception {
        String configured = System.getenv(PiperPhonemizeProcessConverter.PHONEMIZE_ENV);
        Assumptions.assumeTrue(configured != null && !configured.isBlank(),
                "set " + PiperPhonemizeProcessConverter.PHONEMIZE_ENV
                        + " to the pinned piper_phonemize binary");
        requirePin(PiperPhonemizeProcessConverter.PHONEMIZE_SHA_ENV, "binary SHA-256");
        requirePin(PiperPhonemizeProcessConverter.PHONEMIZE_LIB_SHA_ENV, "bundled library-tree SHA-256");
        requirePin(PiperPhonemizeProcessConverter.ESPEAK_DATA_SHA_ENV, "espeak-ng data-tree SHA-256");
        Path binary = Path.of(configured).toRealPath();
        assertThat(sha256(binary)).isEqualTo(PHONEMIZE_SHA256);
        return PiperPhonemizeProcessConverter.tryCreate(binary);
    }

    private static void requirePin(String variable, String description) {
        String configured = System.getenv(variable);
        Assumptions.assumeTrue(configured != null && configured.matches("(?i)[0-9a-f]{64}"),
                "set " + variable + " to the pinned " + description);
    }

    private static Path pinnedModel() throws Exception {
        String configured = System.getenv(MODEL_ENV);
        Assumptions.assumeTrue(configured != null && !configured.isBlank(),
                "set " + MODEL_ENV + " to the pinned LJSpeech local-evaluation model");
        Path model = Path.of(configured).toRealPath();
        assertThat(sha256(model)).isEqualTo(MODEL_SHA256);
        Path modelCard = model.resolveSibling("en_US-ljspeech-medium.MODEL_CARD");
        assertThat(sha256(modelCard)).isEqualTo(MODEL_CARD_SHA256);
        // The phonemizer must be present for a real synthesis; fail loudly otherwise.
        phonemizeConverter().orElseThrow(() -> new IllegalStateException("phonemizer missing"));
        return model;
    }

    private static java.util.Map<String, ?> sidecarMap() throws Exception {
        String configured = System.getenv(MODEL_ENV);
        Path sidecar = Path.of(configured).toRealPath()
                .resolveSibling(Path.of(configured).getFileName() + ".json");
        try (var reader = Files.newBufferedReader(sidecar)) {
            var tree = new tools.jackson.databind.ObjectMapper().readTree(reader);
            java.util.Map<String, ?> map = new java.util.HashMap<>();
            tree.get("phoneme_id_map").properties().forEach(e -> map.put(e.getKey(), null));
            return map;
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(path)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
