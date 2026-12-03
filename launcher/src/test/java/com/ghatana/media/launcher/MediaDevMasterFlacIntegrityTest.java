package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevMasterFlacIntegrityTest {
    @Test
    void flacPlaybackClockAndShapeMustMatchTheExactMaster() {
        int frames = 96_000;
        byte[] exact = streamInfo(48_000, 2, 16, frames);
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(exact, frames)).isTrue();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(streamInfo(44_100, 2, 16, frames), frames)).isFalse();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(streamInfo(48_000, 1, 16, frames), frames)).isFalse();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(streamInfo(48_000, 2, 24, frames), frames)).isFalse();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(streamInfo(48_000, 2, 16, 0), frames)).isFalse();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(exact, frames - 1)).isFalse();
        assertThat(MediaDevMasterRuntime.hasExactFlacStreamInfo(Arrays.copyOf(exact, 41), frames)).isFalse();
    }

    private static byte[] streamInfo(int rate, int channels, int bits, int frames) {
        byte[] data = new byte[42];
        ByteBuffer header = ByteBuffer.wrap(data);
        header.put(new byte[] {'f', 'L', 'a', 'C', 0, 0, 0, 34});
        header.putLong(18, ((long) rate << 44) | ((long) (channels - 1) << 41) | ((long) (bits - 1) << 36) | frames);
        return data;
    }
}
