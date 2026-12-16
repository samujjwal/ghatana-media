package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevTranscodeQualificationHoldTest {
    @TempDir Path directory;
    private static final String SOURCE = "a".repeat(64);

    private static ProviderAttemptContext attempt(String job) {
        return new ProviderAttemptContext("tenant", job, "request-" + job, 1, 1, "b".repeat(64),
                "operation-" + job, "receipt-" + job);
    }

    @Test void rejectsUnboundConfigurationAndSources() {
        assertThat(MediaDevTranscodeQualificationHold.from(Map.of(), directory)).isNull();
        assertThatThrownBy(() -> MediaDevTranscodeQualificationHold.from(Map.of(
                MediaDevFfmpegTranscodeProvider.QUALIFICATION_SOURCE_ENV, SOURCE), directory))
                .isInstanceOf(IllegalArgumentException.class);
        var hold = new MediaDevTranscodeQualificationHold(SOURCE, 1, directory);
        assertThatThrownBy(() -> hold.begin("c".repeat(64), attempt("one"), new Cancellation()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void limitsHeldAttemptsAndCancellationProvesNoEffect() throws Exception {
        var hold = new MediaDevTranscodeQualificationHold(SOURCE, 1, directory);
        var cancellation = new Cancellation();
        var first = hold.begin(SOURCE, attempt("one"), cancellation);
        assertThat(first.result()).isNotDone();
        assertThat(Files.readString(directory.resolve("qualification-one"))).contains("request-one", SOURCE);
        assertThatThrownBy(() -> hold.begin(SOURCE, attempt("two"), new Cancellation()))
                .isInstanceOf(IllegalStateException.class);
        cancellation.cancel();
        assertThat(first.result().join().finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        assertThat(directory.resolve("qualification-one")).doesNotExist();
        var second = hold.begin(SOURCE, attempt("two"), new Cancellation());
        second.cancel().run();
        assertThat(second.result().join().finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
    }
}
