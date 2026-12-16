package com.ghatana.media.tts.engine.onnx;

import com.ghatana.media.common.AudioChunk;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PiperPcmStreamingTest {
    @Test
    void framesPreservePcmAndUseSampleClockWithOneFinalMarker() {
        byte[] pcm = new byte[4_412]; // 100 ms and one extra sample at 22,050 Hz
        for (int i = 0; i < pcm.length; i++) pcm[i] = (byte) i;
        var chunks = new ArrayList<AudioChunk>();
        PiperOnnxEngine.emitPcmChunks(new AudioData(pcm, 22_050, 1, 16), chunks::add);
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).sequenceNumber()).isZero();
        assertThat(chunks.get(0).timestampMs()).isZero();
        assertThat(chunks.get(0).isLast()).isFalse();
        assertThat(chunks.get(1).sequenceNumber()).isEqualTo(1);
        assertThat(chunks.get(1).timestampMs()).isEqualTo(100);
        assertThat(chunks.get(1).isLast()).isTrue();
        var restored = new ByteArrayOutputStream();
        chunks.forEach(chunk -> restored.writeBytes(chunk.data()));
        assertThat(restored.toByteArray()).isEqualTo(pcm);
    }

    @Test
    void rejectsEmptyOddOrNonMonoPcmBeforeEmitting() {
        for (AudioData audio : new AudioData[] {
                new AudioData(new byte[0], 16_000, 1, 16),
                new AudioData(new byte[3], 16_000, 1, 16),
                new AudioData(new byte[4], 16_000, 2, 16),
                new AudioData(new byte[4], 16_000, 1, 16, null, AudioFormat.WAV) }) {
            assertThatThrownBy(() -> PiperOnnxEngine.emitPcmChunks(audio, chunk -> {
                throw new AssertionError("invalid PCM must not be emitted");
            })).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
