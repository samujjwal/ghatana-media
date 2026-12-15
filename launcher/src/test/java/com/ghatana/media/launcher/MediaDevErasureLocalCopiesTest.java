package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaErasureContracts.DeliveryRef;
import com.ghatana.media.runtime.MediaErasureContracts.LocalWork;
import com.ghatana.media.runtime.MediaErasureContracts.SpeechSpoolRef;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.Key;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Host-local copies of erased content: the speech spool, delivered files and the process-local request ledger. */
class MediaDevErasureLocalCopiesTest {
    @TempDir Path directory;

    @Test
    void erasesOnlyTheExactSynthesisCopyEvenWhenAnotherTenantHasIdenticalBytes() throws Exception {
        MediaDevSpeechSpool spool = new MediaDevSpeechSpool(directory);
        byte[] audio = "identical synthesized audio".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = MediaDevProjectRenderRuntime.sha256Hex(audio);
        String ownerKey = MediaDevSpeechSpool.ownerRequestKey("tenant-a", "principal", "synthesis");
        String foreignKey = MediaDevSpeechSpool.ownerRequestKey("tenant-b", "principal", "synthesis");
        String sameTenantOtherRequest = MediaDevSpeechSpool.ownerRequestKey("tenant-a", "principal", "other-request");
        for (String key : List.of(ownerKey, foreignKey, sameTenantOtherRequest)) {
            spool.put(key, "fingerprint", audio, Map.of("kind", "LOCAL_TTS_AUDIO"));
        }
        // An interrupted sidecar write does not invalidate the authoritative exact request key.
        Files.delete(directory.resolve(ownerKey + ".json"));
        var copy = new SpeechSpoolRef("principal", "synthesis", digest);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> spool.verifyAbsent("tenant-a", copy))
                .isInstanceOf(IllegalStateException.class);
        assertThat(spool.eraseExact("tenant-a", copy)).contains(digest);
        assertThat(spool.verifyAbsent("tenant-a", copy)).isEqualTo(ownerKey);
        Files.writeString(directory.resolve(ownerKey + ".json"), "{}");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> spool.verifyAbsent("tenant-a", copy))
                .isInstanceOf(IllegalStateException.class);
        assertThat(spool.eraseExact("tenant-a", copy)).isEmpty();
        assertThat(directory.resolve(ownerKey + ".wav")).doesNotExist();
        assertThat(spool.find(foreignKey)).isPresent();
        assertThat(spool.find(sameTenantOtherRequest)).isPresent();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> spool.eraseExact("tenant-b",
                new SpeechSpoolRef("principal", "synthesis", "f".repeat(64))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match");
        assertThat(spool.find(foreignKey)).isPresent();
    }

    @Test
    void interruptedSpeechWritesAreScopedAndUncertainCopiesBlockReadback() throws Exception {
        var spool = new MediaDevSpeechSpool(directory);
        byte[] bytes = {1, 2, 3};
        var ref = new SpeechSpoolRef("owner", "request", MediaDevProjectRenderRuntime.sha256Hex(bytes));
        String key = MediaDevSpeechSpool.ownerRequestKey("tenant", "owner", "request");
        Path audio = Files.write(Files.createTempFile(directory, key, ".wav.tmp"), bytes);
        Path metadata = Files.createTempFile(directory, key, ".json.tmp");
        Path other = Files.createTempFile(directory, key + "other", ".wav.tmp");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> spool.verifyAbsent("tenant", ref))
                .isInstanceOf(IllegalStateException.class);
        spool.eraseExact("tenant", ref);
        assertThat(audio).doesNotExist();
        assertThat(metadata).doesNotExist();
        assertThat(other).exists();
        assertThat(spool.verifyAbsent("tenant", ref)).isEqualTo(key);
        Path unknown = Files.createTempFile(directory, key, ".wav.tmp");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> spool.eraseExact("tenant", ref))
                .isInstanceOf(IllegalStateException.class);
        assertThat(unknown).exists();
    }

    @Test
    void aDeliveredObjectAndItsPartialWriteAreErasedByTheirHashedNameOnly() throws Exception {
        String name = MediaDevLocalDirectoryDestination.objectName("tenant-a", "principal-a", "export-1");
        Files.write(directory.resolve(name + ".bin"), new byte[] {1, 2, 3});
        Files.write(directory.resolve(name + ".part"), new byte[] {1});
        String other = MediaDevLocalDirectoryDestination.objectName("tenant-a", "principal-a", "export-2");
        Files.write(directory.resolve(other + ".bin"), new byte[] {9});

        assertThat(MediaDevLocalDirectoryDestination.eraseDelivered(directory, "tenant-a", "principal-a", "export-1")).isEqualTo(2);
        assertThat(MediaDevLocalDirectoryDestination.eraseDelivered(directory, "tenant-a", "principal-a", "export-1")).isZero();
        assertThat(directory.resolve(other + ".bin")).exists();
        // The same request id of another tenant or principal names a different file.
        assertThat(MediaDevLocalDirectoryDestination.eraseDelivered(directory, "tenant-b", "principal-a", "export-2")).isZero();
        assertThat(directory.resolve(other + ".bin")).exists();
        assertThat(new LocalWork(List.of("a"), List.of(), List.of(new DeliveryRef("principal-a", "export-1"))).deliveries())
                .hasSize(1);
    }

    @Test
    void aProcessLocalLedgerRowOfAnErasedOutputAnswersErasedAndNeverReplays() {
        MediaDevRequestLedger ledger = MediaDevRequestLedger.inMemory();
        Key key = new Key("tenant-a", "principal-a", "speech.synthesize", "req-1");
        String fingerprint = "a".repeat(64);
        ledger.run("tenant-a", "principal-a", "speech.synthesize", "req-1", fingerprint,
                outputs -> "replayed", () -> "produced", result -> List.of(new OutputRef("audio", "artifact-1", "sha256:" + "1".repeat(64))),
                () -> new IllegalStateException("mismatch"));
        assertThat(ledger.run("tenant-a", "principal-a", "speech.synthesize", "req-1", fingerprint,
                outputs -> "replayed", () -> "produced-again", result -> List.of(), () -> new IllegalStateException("m")))
                .isEqualTo("replayed");

        assertThat(ledger.eraseOutputs("tenant-b", Set.of("artifact-1"))).as("another tenant is untouched").isZero();
        assertThat(ledger.eraseOutputs("tenant-a", Set.of("artifact-1"))).isEqualTo(1);

        for (String presented : List.of(fingerprint, "b".repeat(64))) {
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> ledger.run("tenant-a", "principal-a",
                    "speech.synthesize", "req-1", presented, outputs -> "replayed", () -> "produced-again",
                    result -> List.of(new OutputRef("audio", "artifact-2", "sha256:" + "2".repeat(64))),
                    () -> new IllegalStateException("mismatch"))))
                    .isInstanceOfSatisfying(MediaDevRequestLedger.LedgerRefusedException.class, refused -> {
                        assertThat(refused.status()).isEqualTo(410);
                        assertThat(refused.code()).isEqualTo("OUTPUT_ERASED");
                    });
        }
        assertThat(Duration.ZERO).isNotNull();
        assertThat(key.requestId()).isEqualTo("req-1");
    }
}
