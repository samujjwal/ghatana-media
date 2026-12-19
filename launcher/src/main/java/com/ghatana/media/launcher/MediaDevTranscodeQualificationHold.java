package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

/** Isolated DEV control-plane load profile. Held attempts can only finish with no effect. */
final class MediaDevTranscodeQualificationHold {
    private final String sourceSha256;
    private final Path directory;
    private final Semaphore permits;

    record Held(CompletableFuture<ProviderSubmission> result, Runnable cancel) { }

    static MediaDevTranscodeQualificationHold from(Map<String, String> env, Path gateDirectory) {
        String source = env.getOrDefault(MediaDevFfmpegTranscodeProvider.QUALIFICATION_SOURCE_ENV, "");
        String limit = env.getOrDefault(MediaDevFfmpegTranscodeProvider.QUALIFICATION_LIMIT_ENV, "");
        if (source.isEmpty() && limit.isEmpty()) return null;
        if (!source.matches("[0-9a-f]{64}") || !limit.matches("1|16|64") || gateDirectory == null
                || !Files.isDirectory(gateDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("invalid isolated transcode qualification profile");
        }
        return new MediaDevTranscodeQualificationHold(source, Integer.parseInt(limit), gateDirectory);
    }

    MediaDevTranscodeQualificationHold(String sourceSha256, int limit, Path directory) {
        if (!sourceSha256.matches("[0-9a-f]{64}") || (limit != 1 && limit != 16 && limit != 64)
                || !directory.isAbsolute()) throw new IllegalArgumentException("invalid qualification hold");
        this.sourceSha256 = sourceSha256;
        this.directory = directory;
        this.permits = new Semaphore(limit, true);
    }

    Held begin(String sourceDigest, ProviderAttemptContext attempt, Cancellation cancellation) {
        if (!sourceSha256.equals(sourceDigest) || !attempt.jobId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || attempt.providerOperationId().isBlank() || attempt.providerReceiptId().isBlank()) {
            throw new IllegalArgumentException("qualification source or attempt does not match");
        }
        if (!permits.tryAcquire()) throw new IllegalStateException("qualification held-job limit reached");
        Path marker = directory.resolve("qualification-" + attempt.jobId());
        try {
            String evidence = attempt.jobId() + "\n" + attempt.requestId() + "\n" + sourceDigest + "\n";
            publishMarker(marker, evidence);
        } catch (IOException | RuntimeException failure) {
            permits.release();
            throw new IllegalStateException("qualification hold marker unavailable", failure);
        }
        CompletableFuture<ProviderSubmission> result = new CompletableFuture<>();
        Runnable cancel = () -> result.complete(new ProviderSubmission(AttemptFinality.NO_EFFECT_PROVEN,
                attempt.providerOperationId(), attempt.providerReceiptId(), Map.of(),
                MediaDevProjectRenderRuntime.sha256Hex(("qualification-no-effect:" + attempt.providerOperationId()
                        + ":" + sourceDigest).getBytes(StandardCharsets.UTF_8)), Instant.now()));
        AutoCloseable listener = cancellation.onCancel(cancel);
        result.whenComplete((ignored, failure) -> {
            try { listener.close(); } catch (Exception ignoredClose) { }
            try { Files.deleteIfExists(marker); } catch (IOException ignoredCleanup) { }
            permits.release();
        });
        return new Held(result, cancel);
    }

    /** Publish complete evidence without replacing an existing marker. */
    private void publishMarker(Path marker, String evidence) throws IOException {
        Path temporary = Files.createTempFile(directory, ".qualification-", ".tmp");
        try {
            Files.writeString(temporary, evidence, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            // A hard link makes the complete file visible atomically and fails if the
            // destination already exists. Both paths are on the same filesystem.
            Files.createLink(marker, temporary);
        } finally {
            // A cleanup failure must not turn a successfully published marker into
            // a failed admission and release its still-owned permit.
            try { Files.deleteIfExists(temporary); }
            catch (IOException cleanup) {
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Could not remove a temporary qualification marker", cleanup);
            }
        }
    }
}
