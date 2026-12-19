package com.ghatana.media.stt.engine.onnx;

import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import com.ghatana.media.common.InferenceError;
import com.ghatana.media.common.ValidationError;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.StringJoiner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhisperDecoderPolicyTest {
    @Test
    void nonSpeechMaskMatchesPinnedOpenAiTokenizerAndPreservesOrdinaryPunctuation() throws Exception {
        StringJoiner ids = new StringJoiner(",");
        int count = 0;
        for (int id = 0; id < 50_257; id++) {
            if (WhisperTokenizer.isNonSpeechToken(id)) {
                ids.add(Integer.toString(id));
                count++;
            }
        }
        assertThat(count).isEqualTo(82);
        // SHA-256 of comma-separated Tokenizer.non_speech_tokens from the pinned source.
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(ids.toString().getBytes(StandardCharsets.US_ASCII))))
                .isEqualTo("80b9d50b1a351742eb17064bbb20188564fa4f8eebca664b93da0b9c1722570b");
        float[] scores = scores();
        scores[1] = 20; // double quote
        scores[0] = 10; // exclamation mark
        assertThat(WhisperOnnxEngine.selectDecoderStep(scores, false).tokenId()).isZero();
    }

    @Test
    void rejectsContainerLabeledBytesAtRawPcmDecoderBoundary() {
        AudioData mislabeled = new AudioData(new byte[]{0, 0}, 16_000, 1, 16,
                java.time.Duration.ofNanos(62_500), AudioFormat.WAV);

        assertThatThrownBy(() -> WhisperOnnxEngine.validatePcmFormat(mislabeled))
                .isInstanceOf(ValidationError.class)
                .hasMessageContaining("raw PCM");
        WhisperOnnxEngine.validatePcmFormat(new AudioData(new byte[]{0, 0}, 16_000, 1, 16,
                java.time.Duration.ofNanos(62_500), AudioFormat.PCM));
    }

    @Test
    void firstGeneratedTokenSuppressesBlankEndOfTextAndControlTokens() {
        float[] scores = scores();
        scores[(int) WhisperTokenizer.blankTokenId()] = 100.0f;
        scores[(int) WhisperTokenizer.endOfTextToken()] = 90.0f;
        scores[50_258] = 80.0f;
        scores[41] = 5.0f;
        float[] firstPromptPosition = scores();
        firstPromptPosition[(int) WhisperTokenizer.noSpeechToken()] = 12.0f;

        WhisperOnnxEngine.DecoderStep result = WhisperOnnxEngine.selectDecoderStep(
                new float[][][] {{firstPromptPosition, scores(), scores(), scores}}, true);

        assertThat(result.tokenId()).isEqualTo(41);
        assertThat(result.noSpeechProbability()).isGreaterThan(0.99d);
    }

    @Test
    void noSpeechProbabilityUsesStartOfTranscriptAndRejectsMissingPromptLogits() {
        float[] firstPromptPosition = scores();
        firstPromptPosition[41] = 3.0f;
        firstPromptPosition[(int) WhisperTokenizer.noSpeechToken()] = 2.0f;
        float[] finalPromptPosition = scores();
        finalPromptPosition[41] = 3.0f;
        finalPromptPosition[(int) WhisperTokenizer.noSpeechToken()] = 12.0f;

        WhisperOnnxEngine.DecoderStep result = WhisperOnnxEngine.selectDecoderStep(
                new float[][][] {{firstPromptPosition, scores(), scores(), finalPromptPosition}}, true);

        assertThat(result.tokenId()).isEqualTo(41);
        assertThat(result.noSpeechProbability()).isCloseTo(0.2689d,
                org.assertj.core.data.Offset.offset(0.001d));
        assertThatThrownBy(() -> WhisperOnnxEngine.selectDecoderStep(
                new float[][] {finalPromptPosition}, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("start-of-transcript");
    }

    @Test
    void laterGeneratedTokenMayTerminateWithEndOfTextAndNoSpeechUsesSourceThresholds() {
        float[] scores = scores();
        scores[(int) WhisperTokenizer.endOfTextToken()] = 3.0f;
        scores[41] = 2.0f;

        WhisperOnnxEngine.DecoderStep result = WhisperOnnxEngine.selectDecoderStep(scores, false);

        assertThat(result.tokenId()).isEqualTo(WhisperTokenizer.endOfTextToken());
        assertThat(result.noSpeechProbability()).isNaN();
        assertThat(WhisperOnnxEngine.shouldSuppressAsNoSpeech(0.61d, -1.01d)).isTrue();
        assertThat(WhisperOnnxEngine.shouldSuppressAsNoSpeech(0.60d, -2.0d)).isFalse();
        assertThat(WhisperOnnxEngine.shouldSuppressAsNoSpeech(0.9d, -1.0d)).isFalse();
        assertThat(WhisperOnnxEngine.shouldSuppressAsNoSpeech(Double.NaN, -2.0d)).isFalse();
    }

    @Test
    void tokenLimitWithoutEndOfTextIsTypedNonRetryableFailure() {
        assertThatThrownBy(() -> { throw WhisperOnnxEngine.incompleteTranscriptAtTokenLimit(); })
                .isInstanceOfSatisfying(InferenceError.class, failure -> {
                    assertThat(failure.isRetryable()).isFalse();
                    assertThat(failure.getCategory()).isEqualTo(InferenceError.ErrorCategory.INFERENCE);
                })
                .hasMessageContaining("bounded token limit without end-of-text");
    }

    private static float[] scores() {
        float[] values = new float[51_865];
        java.util.Arrays.fill(values, -20.0f);
        return values;
    }
}
