package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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

    @Test void publicationNeverReplacesAnExistingMarkerOrLeaksAPermit() throws Exception {
        Path existing = directory.resolve("qualification-one");
        Files.writeString(existing, "existing evidence");
        var hold = new MediaDevTranscodeQualificationHold(SOURCE, 1, directory);
        assertThatThrownBy(() -> hold.begin(SOURCE, attempt("one"), new Cancellation()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(existing)).isEqualTo("existing evidence");
        var next = hold.begin(SOURCE, attempt("two"), new Cancellation());
        assertThat(Files.readString(directory.resolve("qualification-two")))
                .isEqualTo("two\nrequest-two\n" + SOURCE + "\n");
        next.cancel().run();
        assertThat(next.result().join().finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        try (var files = Files.list(directory)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly("qualification-one");
        }
    }

    @Test void concurrentMarkersContainCompleteExactEvidence() throws Exception {
        var hold = new MediaDevTranscodeQualificationHold(SOURCE, 64, directory);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = java.util.stream.IntStream.range(0, 64).mapToObj(index -> workers.submit(() -> {
                String job = "job-" + index;
                var held = hold.begin(SOURCE, attempt(job), new Cancellation());
                try {
                    assertThat(Files.readString(directory.resolve("qualification-" + job)))
                            .isEqualTo(job + "\nrequest-" + job + "\n" + SOURCE + "\n");
                } finally {
                    held.cancel().run();
                }
                return held.result().join().finality();
            })).toList();
            for (var task : tasks) assertThat(task.get(10, TimeUnit.SECONDS)).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        }
        try (var files = Files.list(directory)) { assertThat(files.toList()).isEmpty(); }
    }
}
