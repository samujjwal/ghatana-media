package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptQuery;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputDescriptor;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Read-only reconciliation contract of the DEV ffmpeg transcode provider over the exact on-disk spool protocol.
 * The files here are the ones the provider itself writes; the end-to-end run with a real FFmpeg and a SIGKILLed
 * launcher is {@code MediaDevJobRestartRecoveryIT}.
 */
class MediaDevFfmpegTranscodeProviderTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FINGERPRINT = "a".repeat(64);
    @TempDir Path spool;

    @Test
    void qualifiedDeploymentChecksBothBinariesAndExactDecisionPins() throws Exception {
        Path ffmpeg = Files.writeString(spool.resolve("ffmpeg"), "encoder");
        Path probe = Files.writeString(spool.resolve("ffprobe"), "probe");
        var env = new LinkedHashMap<String, String>();
        env.put(MediaDevFfmpegTranscodeProvider.SPOOL_ENV, spool.toString());
        env.put(MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg.toString());
        env.put(MediaDevProjectRenderRuntime.FFPROBE_ENV, probe.toString());
        env.put("MEDIA_DEV_TRANSCODE_FFMPEG_DIGEST", "sha256:" + sha("encoder"));
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.from(env)).isInstanceOf(IllegalArgumentException.class);
        env.put("MEDIA_DEV_TRANSCODE_FFPROBE_DIGEST", "sha256:" + sha("probe"));
        String config = "sha256:" + sha("config");
        String schema = "sha256:" + sha("schema");
        env.put("MEDIA_DEV_TRANSCODE_CONFIGURATION_DIGEST", config);
        env.put("MEDIA_DEV_TRANSCODE_SCHEMA_DIGEST", schema);
        var provider = MediaDevFfmpegTranscodeProvider.from(env).orElseThrow();
        assertThat(provider.matchesDeployment(config, schema)).isTrue();
        assertThat(provider.matchesDeployment(schema, config)).isFalse();
        Files.writeString(probe, "other");
        assertThat(provider.matchesDeployment(config, schema)).isFalse();
        Files.writeString(probe, "probe");
        Files.writeString(ffmpeg, "drifted");
        assertThat(provider.matchesDeployment(config, schema)).isFalse();
    }

    @Test
    void reusedReadOnlyCodecPinRejectsInPlaceChangesReplacementAndSymlinks() throws Exception {
        Path codec = Files.writeString(spool.resolve("codec"), "encoder");
        FileTime modified = Files.getLastModifiedTime(codec);
        var pin = new MediaDevFfmpegTranscodeProvider.PinnedDigest(
                codec, "sha256:" + sha("encoder"), ignored -> true);
        assertThat(pin.matches()).isTrue();
        assertThat(pin.matches()).isTrue();

        // Restoring mtime cannot restore the filesystem change time.
        Files.writeString(codec, "changed");
        Files.setLastModifiedTime(codec, modified);
        assertThat(pin.matches()).isFalse();
        Files.writeString(codec, "encoder");
        assertThat(pin.matches()).isTrue();

        Path replacement = Files.writeString(spool.resolve("replacement"), "changed");
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(codec));
        Files.move(replacement, codec, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThat(pin.matches()).isFalse();

        Path original = Files.writeString(spool.resolve("original"), "encoder");
        Files.delete(codec);
        Files.createSymbolicLink(codec, original);
        assertThat(pin.matches()).isFalse();
    }

    @Test
    void writableCodecFilesAreRehashedAndMissingIdentityFailsClosed() throws Exception {
        Path codec = Files.writeString(spool.resolve("codec"), "encoder");
        var pin = new MediaDevFfmpegTranscodeProvider.PinnedDigest(
                codec, "sha256:" + sha("encoder"), ignored -> false);
        assertThat(pin.matches()).isTrue();
        Files.writeString(codec, "changed");
        assertThat(pin.matches()).isFalse();
        Files.delete(codec);
        assertThat(pin.matches()).isFalse();
    }

    @Test
    void codecReuseRequiresAProtectedPath() throws Exception {
        Path codec = Files.writeString(spool.resolve("codec"), "encoder");
        Path alias = Files.createSymbolicLink(spool.resolve("alias"), codec);
        assertThat(MediaDevFfmpegTranscodeProvider.PinnedDigest.protectedPath(codec)).isFalse();
        assertThat(MediaDevFfmpegTranscodeProvider.PinnedDigest.protectedPath(alias)).isFalse();
    }

    @Test
    void rootOwnedSystemCodecCanReuseItsVerifiedPin() throws Exception {
        Path codec = Path.of("/usr/bin/ffmpeg");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(codec), "requires a system codec");
        var store = Files.getFileStore(codec);
        org.junit.jupiter.api.Assumptions.assumeTrue(store.isReadOnly()
                || Set.of("ext4", "xfs", "btrfs").contains(store.type()), "requires a supported local filesystem");
        for (Path component = codec; component != null; component = component.getParent()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(component)
                    && !Files.isSymbolicLink(component) && !Files.isWritable(component),
                    "requires a protected system codec path");
            var attributes = Files.readAttributes(component, "unix:uid,mode");
            org.junit.jupiter.api.Assumptions.assumeTrue(((Number) attributes.get("uid")).longValue() == 0
                    && (((Number) attributes.get("mode")).intValue() & 0022) == 0,
                    "requires a root-owned system codec path");
        }
        assertThat(MediaDevFfmpegTranscodeProvider.PinnedDigest.protectedPath(codec)).isTrue();
        String digest = "sha256:" + sha(Files.readAllBytes(codec));
        var pin = new MediaDevFfmpegTranscodeProvider.PinnedDigest(codec, digest);
        assertThat(pin.matches()).isTrue();
        assertThat(pin.matches()).isTrue();
    }

    private MediaDevFfmpegTranscodeProvider provider() {
        return new MediaDevFfmpegTranscodeProvider(Path.of("/bin/true"), Path.of("/bin/true"), spool, null);
    }

    private static String sha(String value) { return sha(value.getBytes(StandardCharsets.UTF_8)); }

    private static String sha(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static ProviderAttemptQuery query(String jobId, String fingerprint) {
        String operation = "local-ffmpeg-transcode:" + jobId + ":1";
        return new ProviderAttemptQuery("tenant-a", jobId, "request-" + jobId, 1, 1, fingerprint,
                MediaDevFfmpegTranscodeProvider.PROVIDER_ID, operation, sha(operation + ":" + fingerprint));
    }

    private Path dir(ProviderAttemptQuery query) {
        return spool.resolve(sha(query.providerOperationId()).substring(0, 40));
    }

    private ProviderAttemptObservation observe(ProviderAttemptQuery query) throws Exception {
        return provider().reconcileAttempt(query).get();
    }

    private static String liveOwner() { return MediaDevRequestLedger.localOwner(); }

    private static String deadLocalOwner() throws Exception {
        Process finished = new ProcessBuilder("/bin/true").start();
        finished.waitFor();
        String[] mine = MediaDevRequestLedger.localOwner().split("/");
        return "launcher/" + mine[1] + "/" + finished.pid() + "/0/deadbeef";
    }

    private void writeBegin(ProviderAttemptQuery query, String owner) throws Exception {
        Files.createDirectories(dir(query));
        Files.write(dir(query).resolve("begin.json"), JSON.writeValueAsBytes(Map.of("owner", owner)));
    }

    private void writeCommit(ProviderAttemptQuery query, byte[] output, String tenant) throws Exception {
        Files.createDirectories(dir(query));
        Files.write(dir(query).resolve("out.bin"), output);
        Instant committedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        long retentionMillis = Duration.ofDays(MediaDevFfmpegTranscodeProvider.DEFAULT_RETENTION_DAYS).toMillis();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("outputSha256", sha(output));
        result.put("outputBytes", output.length);
        result.put("outputContentType", "audio/flac");
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("tenantId", tenant);
        receipt.put("jobId", query.jobId());
        receipt.put("requestId", query.requestId());
        receipt.put("attemptNumber", query.attemptNumber());
        receipt.put("requestFingerprint", query.requestFingerprint());
        receipt.put("operationId", query.providerOperationId());
        receipt.put("receiptId", query.providerReceiptId());
        receipt.put("result", result);
        receipt.put("committedAt", committedAt.toString());
        receipt.put("retentionMillis", retentionMillis);
        receipt.put("expiresAt", committedAt.plusMillis(retentionMillis).toString());
        Files.write(dir(query).resolve("receipt.json"), JSON.writeValueAsBytes(receipt));
    }

    @Test
    void verifiesActualAudioProfileBeforeAcceptingOutputMetadata() throws Exception {
        var narrowFlac = MediaDevFfmpegTranscodeProvider.params(
                Map.of("container", "flac", "sampleRateHz", 8_000, "channels", 1));
        String probe = """
                codec_name=flac
                sample_rate=8000
                channels=1
                duration=1.000000
                format_name=flac
                """;
        assertThat(MediaDevFfmpegTranscodeProvider.verifiedAudioMetadata(probe, narrowFlac))
                .containsEntry("codec", "flac").containsEntry("durationMillis", 1_000L);
        for (String mismatched : List.of(
                probe.replace("sample_rate=8000", "sample_rate=16000"),
                probe.replace("channels=1", "channels=2"),
                probe.replace("codec_name=flac", "codec_name=pcm_s16le"),
                probe.replace("format_name=flac", "format_name=wav"),
                probe.replace("channels=1", ""))) {
            assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.verifiedAudioMetadata(mismatched, narrowFlac))
                    .isInstanceOf(IOException.class).hasMessageContaining("requested audio profile");
        }
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.verifiedAudioMetadata(probe + "channels=1\n", narrowFlac))
                .isInstanceOf(IOException.class).hasMessageContaining("ambiguous");
    }

    @Test
    void anOperationThatNeverStartedIsProvenNoEffectAndNothingIsInvented() throws Exception {
        ProviderAttemptObservation observed = observe(query("job-never", FINGERPRINT));
        assertThat(observed.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        assertThat(observed.result()).isEmpty();
    }

    @Test
    void nonRegularReceiptOrBeginMarkerKeepsReconciliationUnknownAndPreservesEvidence() throws Exception {
        for (String markerName : List.of("receipt.json", "begin.json")) {
            ProviderAttemptQuery query = query("job-marker-directory-" + markerName, FINGERPRINT);
            Path operation = dir(query);
            Path marker = Files.createDirectories(operation.resolve(markerName));
            Path partial = operation.resolve("out.part");
            Files.writeString(partial, "partial");

            ProviderAttemptObservation observed = observe(query);

            assertThat(observed.finality()).as("non-regular %s", markerName).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(observed.result()).isEmpty();
            assertThat(operation).isDirectory();
            assertThat(marker).isDirectory();
            assertThat(Files.readString(partial)).isEqualTo("partial");
        }
    }

    @Test
    void aVerifiedReceiptIsSucceededWithTheOutputDigestRecomputedFromTheFile() throws Exception {
        ProviderAttemptQuery query = query("job-done", FINGERPRINT);
        writeBegin(query, deadLocalOwner());
        writeCommit(query, "fLaC-bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        ProviderAttemptObservation observed = observe(query);
        assertThat(observed.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
        assertThat(observed.result()).containsEntry("outputSha256", sha("fLaC-bytes"));
        assertThat(observed.provenanceDigest()).matches("[0-9a-f]{64}");
        // Reading back is repeatable and changes nothing.
        assertThat(observe(query)).usingRecursiveComparison().ignoringFields("observedAt").isEqualTo(observed);
        assertThat(dir(query).resolve("out.bin")).exists();
    }

    @Test
    void aTamperedOutputAForeignTenantOrAWrongFingerprintIsUnknownNotSucceeded() throws Exception {
        ProviderAttemptQuery tampered = query("job-tampered", FINGERPRINT);
        writeCommit(tampered, "original".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Files.write(dir(tampered).resolve("out.bin"), "changed".getBytes(StandardCharsets.UTF_8));
        assertThat(observe(tampered).finality()).isEqualTo(AttemptFinality.UNKNOWN);

        ProviderAttemptQuery foreign = query("job-foreign", FINGERPRINT);
        writeCommit(foreign, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-b");
        assertThat(observe(foreign).finality()).isEqualTo(AttemptFinality.UNKNOWN);

        writeCommit(query("job-fingerprint", FINGERPRINT), "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        ProviderAttemptQuery other = query("job-fingerprint", "b".repeat(64));
        assertThat(observe(other).finality()).isEqualTo(AttemptFinality.UNKNOWN);
    }

    @Test
    void aCommittedOutputIsDescribedAndStreamedOnlyAfterReceiptAndBytesVerify() throws Exception {
        ProviderAttemptQuery query = query("job-output", FINGERPRINT);
        byte[] bytes = "verified-flac-output".getBytes(StandardCharsets.UTF_8);
        writeCommit(query, bytes, "tenant-a");
        Path receiptFile = dir(query).resolve("receipt.json");
        Map<String, Object> receipt = JSON.readValue(Files.readAllBytes(receiptFile), new tools.jackson.core.type.TypeReference<>() { });
        Map<String, Object> resultWithUntrustedFields = new LinkedHashMap<>();
        ((Map<?, ?>) receipt.get("result")).forEach((key, value) -> resultWithUntrustedFields.put(String.valueOf(key), value));
        resultWithUntrustedFields.put("outputPath", dir(query).resolve("out.bin").toString());
        resultWithUntrustedFields.put("outputBytesBase64", java.util.Base64.getEncoder().encodeToString(bytes));
        receipt.put("result", resultWithUntrustedFields);
        Files.write(receiptFile, JSON.writeValueAsBytes(receipt));
        ByteArrayOutputStream tooSmall = new ByteArrayOutputStream();
        assertThat(provider().copyCommittedOutput(query, tooSmall, bytes.length - 1L)).isEmpty();
        assertThat(tooSmall.toByteArray()).isEmpty();
        ByteArrayOutputStream target = new ByteArrayOutputStream();

        var descriptor = provider().copyCommittedOutput(query, target, 1024);

        assertThat(descriptor).contains(new ProviderOutputDescriptor(
                ProviderOutputKind.DELIVERY_PACKAGE, "audio/flac", bytes.length, sha(bytes),
                Instant.parse((String) JSON.readValue(Files.readAllBytes(receiptFile),
                        new tools.jackson.core.type.TypeReference<Map<String, Object>>() { }).get("expiresAt"))));
        assertThat(target.toByteArray()).containsExactly(bytes);
        Map<String, Object> observedResult = observe(query).result();
        assertThat(observedResult.keySet()).doesNotContain("outputPath", "outputBytesBase64");
    }

    @Test
    void outputCopyFailsClosedForTamperedForeignWrongAttemptAndMissingBindings() throws Exception {
        ProviderAttemptQuery tampered = query("job-copy-tampered", FINGERPRINT);
        writeCommit(tampered, "original".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Files.write(dir(tampered).resolve("out.bin"), "changed".getBytes(StandardCharsets.UTF_8));
        assertCopyRejected(tampered);

        ProviderAttemptQuery foreign = query("job-copy-foreign", FINGERPRINT);
        writeCommit(foreign, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-b");
        assertCopyRejected(foreign);

        ProviderAttemptQuery wrongAttempt = query("job-copy-attempt", FINGERPRINT);
        writeCommit(wrongAttempt, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Path receiptFile = dir(wrongAttempt).resolve("receipt.json");
        Map<String, Object> receipt = JSON.readValue(Files.readAllBytes(receiptFile), new tools.jackson.core.type.TypeReference<>() { });
        receipt.put("attemptNumber", 2);
        Files.write(receiptFile, JSON.writeValueAsBytes(receipt));
        assertCopyRejected(wrongAttempt);

        ProviderAttemptQuery wrongRequest = query("job-copy-request", FINGERPRINT);
        writeCommit(wrongRequest, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Path wrongRequestReceipt = dir(wrongRequest).resolve("receipt.json");
        Map<String, Object> wrongRequestValue = JSON.readValue(Files.readAllBytes(wrongRequestReceipt),
                new tools.jackson.core.type.TypeReference<>() { });
        wrongRequestValue.put("requestId", "foreign-request");
        Files.write(wrongRequestReceipt, JSON.writeValueAsBytes(wrongRequestValue));
        assertCopyRejected(wrongRequest);

        ProviderAttemptQuery bound = query("job-copy-binding", FINGERPRINT);
        writeCommit(bound, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        assertCopyRejected(query(bound.jobId(), "b".repeat(64)));
        ProviderAttemptQuery wrongOperation = new ProviderAttemptQuery(bound.tenantId(), bound.jobId(), bound.requestId(),
                bound.attemptNumber(), bound.fencingToken(), bound.requestFingerprint(), bound.providerId(),
                "local-ffmpeg-transcode:some-other-job:1", bound.providerReceiptId());
        assertCopyRejected(wrongOperation);
        ProviderAttemptQuery wrongReceipt = new ProviderAttemptQuery(bound.tenantId(), bound.jobId(), bound.requestId(),
                bound.attemptNumber(), bound.fencingToken(), bound.requestFingerprint(), bound.providerId(),
                bound.providerOperationId(), "0".repeat(64));
        assertCopyRejected(wrongReceipt);
        ProviderAttemptQuery missing = query("job-copy-missing", FINGERPRINT);
        assertCopyRejected(missing);
        ProviderAttemptQuery missingOutput = query("job-copy-no-file", FINGERPRINT);
        writeCommit(missingOutput, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Files.delete(dir(missingOutput).resolve("out.bin"));
        assertCopyRejected(missingOutput);

        ProviderAttemptQuery expired = query("job-copy-expired", FINGERPRINT);
        writeCommit(expired, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Path expiredReceipt = dir(expired).resolve("receipt.json");
        Map<String, Object> expiredValue = JSON.readValue(Files.readAllBytes(expiredReceipt),
                new tools.jackson.core.type.TypeReference<>() { });
        Instant oldCommit = Instant.now().minus(Duration.ofDays(8)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        expiredValue.put("committedAt", oldCommit.toString());
        expiredValue.put("expiresAt", oldCommit.plus(Duration.ofDays(7)).toString());
        Files.write(expiredReceipt, JSON.writeValueAsBytes(expiredValue));
        assertCopyRejected(expired);

        ProviderAttemptQuery malformedExpiry = query("job-copy-malformed-expiry", FINGERPRINT);
        writeCommit(malformedExpiry, "bytes".getBytes(StandardCharsets.UTF_8), "tenant-a");
        Path malformedReceipt = dir(malformedExpiry).resolve("receipt.json");
        Map<String, Object> malformedValue = JSON.readValue(Files.readAllBytes(malformedReceipt),
                new tools.jackson.core.type.TypeReference<>() { });
        malformedValue.remove("expiresAt");
        Files.write(malformedReceipt, JSON.writeValueAsBytes(malformedValue));
        assertCopyRejected(malformedExpiry);
    }

    private void assertCopyRejected(ProviderAttemptQuery query) throws Exception {
        ByteArrayOutputStream target = new ByteArrayOutputStream();
        assertThat(provider().copyCommittedOutput(query, target, 1024)).isEmpty();
        assertThat(target.toByteArray()).as("invalid output must not reach caller").isEmpty();
    }

    @Test
    void anUncommittedRunWhoseOwnerIsGoneIsNoEffectAndItsPartialIsDiscarded() throws Exception {
        ProviderAttemptQuery query = query("job-dead", FINGERPRINT);
        writeBegin(query, deadLocalOwner());
        Files.writeString(dir(query).resolve("out.part"), "partial");
        ProviderAttemptObservation observed = observe(query);
        assertThat(observed.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        assertThat(dir(query)).doesNotExist();
    }

    @Test
    void anUncommittedRunWhoseOwnerMayStillBeAliveOrIsOnAnotherHostStaysUnknown() throws Exception {
        ProviderAttemptQuery live = query("job-live", FINGERPRINT);
        writeBegin(live, liveOwner());
        Files.writeString(dir(live).resolve("out.part"), "partial");
        assertThat(observe(live).finality()).isEqualTo(AttemptFinality.UNKNOWN);
        assertThat(dir(live).resolve("out.part")).exists();

        ProviderAttemptQuery remote = query("job-remote", FINGERPRINT);
        writeBegin(remote, "launcher/another-host/4242/1/cafebabe");
        assertThat(observe(remote).finality()).isEqualTo(AttemptFinality.UNKNOWN);
        assertThat(dir(remote).resolve("begin.json")).exists();
    }

    @Test
    void aQueryForAnotherProviderOrAForgedOperationIdentityIsUnknown() throws Exception {
        ProviderAttemptQuery base = query("job-forged", FINGERPRINT);
        ProviderAttemptQuery otherProvider = new ProviderAttemptQuery(base.tenantId(), base.jobId(), base.requestId(), 1, 1,
                FINGERPRINT, "other-provider", base.providerOperationId(), base.providerReceiptId());
        assertThat(observe(otherProvider).finality()).isEqualTo(AttemptFinality.UNKNOWN);
        ProviderAttemptQuery forged = new ProviderAttemptQuery(base.tenantId(), base.jobId(), base.requestId(), 1, 1,
                FINGERPRINT, base.providerId(), "local-ffmpeg-transcode:someone-else:1", base.providerReceiptId());
        assertThat(observe(forged).finality()).isEqualTo(AttemptFinality.UNKNOWN);
    }

    @Test
    void transcodeParametersAreClosedAndBounded() {
        assertThat(MediaDevFfmpegTranscodeProvider.params(Map.of()))
                .isEqualTo(new MediaDevFfmpegTranscodeProvider.Params("flac", 16_000, 1));
        assertThat(MediaDevFfmpegTranscodeProvider.params(Map.of("container", "wav", "sampleRateHz", 48_000, "channels", 2))
                .contentType()).isEqualTo("audio/wav");
        for (Map<String, Object> bad : java.util.List.<Map<String, Object>>of(
                Map.of("container", "mp3"), Map.of("sampleRateHz", 7_999), Map.of("sampleRateHz", 48_001),
                Map.of("channels", 3), Map.of("channels", 1.5), Map.of("extra", "x"), Map.of("sampleRateHz", "8000"))) {
            assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.params(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theProviderIsOnlyComposedWhenSpoolAndAbsoluteFfmpegPathsAreConfigured() {
        assertThat(MediaDevFfmpegTranscodeProvider.from(Map.of())).isEmpty();
        assertThat(MediaDevFfmpegTranscodeProvider.from(Map.of(
                MediaDevFfmpegTranscodeProvider.SPOOL_ENV, spool.toString()))).isEmpty();
        assertThat(MediaDevFfmpegTranscodeProvider.from(Map.of(
                MediaDevFfmpegTranscodeProvider.SPOOL_ENV, spool.toString(),
                MediaDevProjectRenderRuntime.FFMPEG_ENV, "/bin/true",
                MediaDevProjectRenderRuntime.FFPROBE_ENV, "/bin/true"))).isPresent();
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.from(Map.of(
                MediaDevFfmpegTranscodeProvider.SPOOL_ENV, "relative/spool",
                MediaDevProjectRenderRuntime.FFMPEG_ENV, "/bin/true",
                MediaDevProjectRenderRuntime.FFPROBE_ENV, "/bin/true"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyTheExplicitDevLibraryPathIsPassedToFfmpegChildren() {
        assertThat(MediaDevFfmpegTranscodeProvider.childProcessEnvironment(Map.of(
                "LD_LIBRARY_PATH", "/ambient/must/not/leak",
                "PATH", "/ambient/bin",
                "AWS_SECRET_ACCESS_KEY", "must-not-leak"))).isEmpty();
        assertThat(MediaDevFfmpegTranscodeProvider.childProcessEnvironment(Map.of(
                MediaDevFfmpegTranscodeProvider.LIBRARY_PATH_ENV, "/opt/media-codecs/lib",
                "LD_LIBRARY_PATH", "/ambient/must/not/leak",
                "PATH", "/ambient/bin",
                "AWS_SECRET_ACCESS_KEY", "must-not-leak")))
                .containsOnlyKeys("LD_LIBRARY_PATH")
                .containsEntry("LD_LIBRARY_PATH", "/opt/media-codecs/lib");
        assertThat(MediaDevFfmpegTranscodeProvider.childProcessEnvironment(Map.of(
                MediaDevFfmpegTranscodeProvider.LIBRARY_PATH_ENV, "  "))).isEmpty();
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.childProcessEnvironment(Map.of(
                MediaDevFfmpegTranscodeProvider.LIBRARY_PATH_ENV, "/opt/lib\0/extra")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MediaDevFfmpegTranscodeProvider.LIBRARY_PATH_ENV);
    }

    private static ProcessingJobRequest transcodeRequest(Map<String, Object> parameters) {
        return new ProcessingJobRequest("request-validate", "tenant-a", "principal-a", "corr-validate", "artifact-1",
                "sha256:" + "a".repeat(64), JobType.TRANSCODE, MediaDevFfmpegTranscodeProvider.PROVIDER_ID,
                parameters, null);
    }

    @Test
    void anInvalidTranscodeParameterIsRefusedAtSubmissionBeforeAnyEffect() {
        // The runtime calls this hook before creating a job, an attempt or a spool directory.
        MediaDevFfmpegTranscodeProvider provider = provider();
        assertThatThrownBy(() -> provider.validateSubmission(transcodeRequest(Map.of("container", "mp3"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("container");
        assertThatThrownBy(() -> provider.validateSubmission(transcodeRequest(Map.of("sampleRateHz", 96_000))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sampleRateHz");
        assertThatThrownBy(() -> provider.validateSubmission(transcodeRequest(Map.of("channels", 6))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("channels");
        provider.validateSubmission(transcodeRequest(Map.of("container", "wav", "sampleRateHz", 16_000, "channels", 2)));
        try (java.util.stream.Stream<Path> spooled = Files.list(spool)) {
            assertThat(spooled.count()).as("validation never touches the spool").isZero();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void retentionDefaultsToSevenDaysAndRejectsMalformedOrOutOfRangeValues() {
        assertThat(MediaDevFfmpegTranscodeProvider.retention(Map.of())).isEqualTo(Duration.ofDays(7));
        assertThat(MediaDevFfmpegTranscodeProvider.retention(Map.of(
                MediaDevFfmpegTranscodeProvider.RETENTION_ENV, " 30 "))).isEqualTo(Duration.ofDays(30));
        for (String bad : new String[] {"0", "-1", "3651", "soon", "1.5"}) {
            assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.retention(Map.of(
                    MediaDevFfmpegTranscodeProvider.RETENTION_ENV, bad)))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** Writes a marked attempt the provider itself would write; {@code committed} adds the receipt. */
    private ProviderAttemptQuery markedAttempt(String jobId, boolean committed) throws Exception {
        ProviderAttemptQuery query = query(jobId, FINGERPRINT);
        Files.createDirectories(dir(query));
        Map<String, Object> marker = new java.util.LinkedHashMap<>();
        marker.put("owner", deadLocalOwner());
        marker.put("tenantId", "tenant-a");
        marker.put("jobId", jobId);
        marker.put("operationId", query.providerOperationId());
        Files.write(dir(query).resolve("begin.json"), JSON.writeValueAsBytes(marker));
        if (committed) {
            writeCommit(query, ("out-" + jobId).getBytes(StandardCharsets.UTF_8), "tenant-a");
        }
        return query;
    }

    @Test
    void exactTerminalErasureRejectsForeignTenantAndSurvivesLostAcknowledgement() throws Exception {
        var selected = markedAttempt("erase-one", true);
        var other = markedAttempt("erase-two", true);
        String operation = selected.providerOperationId();
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.eraseTerminalCopy(spool, "tenant-b", operation))
                .isInstanceOf(IllegalStateException.class);
        assertThat(dir(selected).resolve("out.bin")).exists();
        String digest = MediaDevFfmpegTranscodeProvider.eraseTerminalCopy(spool, "tenant-a", operation);
        assertThat(dir(selected)).doesNotExist();
        assertThat(MediaDevFfmpegTranscodeProvider.eraseTerminalCopy(spool, "tenant-a", operation)).isEqualTo(digest);
        assertThat(dir(other).resolve("out.bin")).exists();
    }

    @Test
    void interruptedReceiptErasurePreservesIdentityUntilAllCopiesAreKnown() throws Exception {
        var attempt = markedAttempt("partial-receipt", false);
        Path directory = dir(attempt);
        Files.writeString(directory.resolve("receipt.json.tmp"), "{");
        Files.writeString(directory.resolve("out.bin"), "interrupted");
        Path unknown = Files.writeString(directory.resolve("unresolved"), "unknown");
        String operation = attempt.providerOperationId();
        assertThatThrownBy(() -> MediaDevFfmpegTranscodeProvider.eraseTerminalCopy(spool, "tenant-a", operation))
                .isInstanceOf(IllegalStateException.class);
        assertThat(directory.resolve("begin.json")).exists();
        assertThat(directory.resolve("out.bin")).exists();
        Files.delete(unknown);
        MediaDevFfmpegTranscodeProvider.eraseTerminalCopy(spool, "tenant-a", operation);
        assertThat(directory).doesNotExist();
    }

    private static void age(Path directory, Duration by) throws Exception {
        Files.setLastModifiedTime(directory, FileTime.from(Instant.now().minus(by)));
    }

    private int prune(Set<String> terminalJobs, int maximum) throws Exception {
        return provider().pruneTerminalAttempts((tenant, jobId) -> terminalJobs.contains(jobId),
                Instant.now(), maximum);
    }

    @Test
    void aTerminalJobsOldAttemptIsPrunedWhetherItCommittedOrNeverFinished() throws Exception {
        ProviderAttemptQuery committed = markedAttempt("job-prune-committed", true);
        ProviderAttemptQuery begun = markedAttempt("job-prune-begun", false);
        age(dir(committed), Duration.ofDays(8));
        age(dir(begun), Duration.ofDays(8));

        assertThat(prune(Set.of("job-prune-committed", "job-prune-begun"), 10)).isEqualTo(2);
        assertThat(dir(committed)).doesNotExist();
        assertThat(dir(begun)).doesNotExist();
    }

    @Test
    void aCommittedAttemptWhoseJobIsStillRunningIsKeptBecauseItStillNeedsReconciliation() throws Exception {
        // A launcher can die after the commit; reconciliation must still see the receipt to report SUCCEEDED.
        ProviderAttemptQuery running = markedAttempt("job-still-running", true);
        age(dir(running), Duration.ofDays(30));
        assertThat(prune(Set.of("job-other-terminal"), 10)).isZero();
        assertThat(dir(running).resolve("receipt.json")).exists();
        assertThat(observe(running).finality()).isEqualTo(AttemptFinality.SUCCEEDED);
    }

    @Test
    void recentOrUnprovableDirectoriesAreKeptEvenForTerminalJobs() throws Exception {
        ProviderAttemptQuery recent = markedAttempt("job-recent", true);
        ProviderAttemptQuery mismatched = markedAttempt("job-mismatch", true);
        age(dir(mismatched), Duration.ofDays(30));
        Files.move(dir(mismatched), spool.resolve("0".repeat(40)));
        Path unidentifiable = spool.resolve("1".repeat(40));
        Files.createDirectories(unidentifiable);
        Files.writeString(unidentifiable.resolve("out.part"), "partial");
        age(unidentifiable, Duration.ofDays(30));
        Path notAnAttempt = spool.resolve("not-an-attempt");
        Files.createDirectories(notAnAttempt);
        age(notAnAttempt, Duration.ofDays(30));

        assertThat(prune(Set.of("job-recent", "job-mismatch"), 10)).isZero();
        assertThat(dir(recent)).exists();
        assertThat(unidentifiable).exists();
        assertThat(notAnAttempt).exists();
    }

    @Test
    void theExaminationBoundLimitsOnePassAndTheRemainderIsPrunedLater() throws Exception {
        for (int index = 0; index < 3; index++) {
            age(dir(markedAttempt("job-bound-" + index, true)), Duration.ofDays(8));
        }
        Set<String> terminal = Set.of("job-bound-0", "job-bound-1", "job-bound-2");
        assertThat(prune(terminal, 2)).isEqualTo(2);
        assertThat(prune(terminal, 2)).isEqualTo(1);
        assertThat(prune(terminal, 2)).isZero();
    }

    @Test
    void theJobStoreIsConsultedForEveryCandidateAndAFailingLookupKeepsTheDirectory() throws Exception {
        ProviderAttemptQuery query = markedAttempt("job-lookup-fails", true);
        age(dir(query), Duration.ofDays(8));
        assertThat(provider().pruneTerminalAttempts((tenant, jobId) -> {
            throw new IllegalStateException("store unavailable");
        }, Instant.now(), 10)).isZero();
        assertThat(dir(query)).exists();
    }

    @Test
    void aSpoolThatHasNoDirectoryYetPrunesNothing() throws Exception {
        Path empty = spool.resolve("not-yet-created");
        MediaDevFfmpegTranscodeProvider provider = new MediaDevFfmpegTranscodeProvider(
                Path.of("/bin/true"), Path.of("/bin/true"), empty, null);
        Files.delete(empty);
        assertThat(provider.pruneTerminalAttempts((tenant, jobId) -> true, Instant.now(), 10)).isZero();
    }
}
