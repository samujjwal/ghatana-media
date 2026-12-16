package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaErasureContracts.SpeechSpoolRef;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Bounded, owner-only DEV_ONLY byte cache of synthesized speech keyed by (tenant, principal, requestId).
 *
 * <p>This is only a byte cache; the requestId to output mapping is the durable {@link MediaDevRequestLedger}.
 * Local neural synthesis is not byte-stable, so a crash between synthesis and artifact registration would otherwise
 * make the retry synthesize different audio that the idempotent upload registration refuses. The cache keeps the exact
 * bytes and lineage of the first synthesis (with the digest of the request that produced it) so that retry registers
 * the SAME bytes instead of running the model again. It holds user content, is created owner-read-write only, is
 * bounded by entry count (oldest evicted first) and is never an evidence record. Eviction loses nothing that matters
 * for replay: a completed request replays the registered artifact through the ledger, not these bytes.</p>
 */
final class MediaDevSpeechSpool {
    static final String ENV_DIR = "MEDIA_DEV_SPEECH_SPOOL_DIR";
    static final int MAX_ENTRIES = 256;
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    record Entry(String fingerprint, byte[] wav, Map<String, Object> lineage) { }

    private final Path directory;

    MediaDevSpeechSpool(Path directory) {
        this.directory = directory;
    }

    static MediaDevSpeechSpool fromEnvironment(Map<String, String> environment) {
        String configured = environment.get(ENV_DIR);
        Path directory = configured != null && !configured.isBlank() ? Path.of(configured)
                : Path.of(System.getProperty("java.io.tmpdir"), "media-dev-speech-spool-" + System.getProperty("user.name", "user"));
        if (!directory.isAbsolute()) throw new IllegalArgumentException(ENV_DIR + " must be an absolute path");
        return new MediaDevSpeechSpool(directory);
    }

    Optional<Entry> find(String key) {
        Path meta = directory.resolve(key + ".json");
        Path wav = directory.resolve(key + ".wav");
        // A WAV without metadata can be left by a crash before publication. Once metadata
        // exists, an incomplete or mismatched pair must not trigger a second synthesis.
        if (Files.notExists(meta, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        try {
            if (!Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(wav, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("speech spool entry is incomplete");
            }
            Map<String, Object> document = JSON.readValue(Files.readString(meta, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            Object fingerprint = document.get("fingerprint");
            Object lineage = document.get("lineage");
            Object expectedDigest = document.get("wavSha256");
            byte[] bytes = Files.readAllBytes(wav);
            if (!(fingerprint instanceof String text) || !(lineage instanceof Map<?, ?>)
                    || !MediaDevProjectRenderRuntime.sha256Hex(bytes).equals(expectedDigest)) {
                throw new IllegalStateException("speech spool entry failed integrity validation");
            }
            @SuppressWarnings("unchecked") Map<String, Object> typed = (Map<String, Object>) lineage;
            return Optional.of(new Entry(text, bytes, typed));
        } catch (IOException | RuntimeException unreadable) {
            throw new IllegalStateException("speech spool entry could not be verified", unreadable);
        }
    }

    /** Persists the entry and returns it as it will be read back (JSON-normalised), so first use and replay agree. */
    Entry put(String key, String fingerprint, byte[] wav, Map<String, Object> lineage) {
        try {
            Files.createDirectories(directory);
            try { Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------")); }
            catch (UnsupportedOperationException | IOException ignored) { /* best effort on non-POSIX stores */ }
            Path wavTmp = Files.createTempFile(directory, key, ".wav.tmp");
            Path metaTmp = Files.createTempFile(directory, key, ".json.tmp");
            try {
                Files.write(wavTmp, wav);
                Files.writeString(metaTmp, JSON.writeValueAsString(Map.of("fingerprint", fingerprint, "lineage", lineage,
                                "wavSha256", MediaDevProjectRenderRuntime.sha256Hex(wav))),
                        StandardCharsets.UTF_8);
                for (Path tmp : List.of(wavTmp, metaTmp)) {
                    try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); }
                    catch (UnsupportedOperationException | IOException ignored) { /* best effort */ }
                }
                // The wav lands first: an entry is visible only once its json exists.
                Files.move(wavTmp, directory.resolve(key + ".wav"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Files.move(metaTmp, directory.resolve(key + ".json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(wavTmp);
                Files.deleteIfExists(metaTmp);
            }
            evict();
            return find(key).orElseThrow(() -> new IllegalStateException("speech spool entry was not readable after write"));
        } catch (IOException failure) {
            throw new IllegalStateException("speech spool write failed", failure);
        }
    }

    static String ownerRequestKey(String tenantId, String principalId, String requestId) {
        return MediaDevProjectRenderRuntime.sha256Hex(
                (tenantId + "\u0000" + principalId + "\u0000" + requestId).getBytes(StandardCharsets.UTF_8));
    }

    /** Erases only the registered synthesis request's copy, including an orphan at that exact key. */
    Optional<String> eraseExact(String tenantId, SpeechSpoolRef ref) {
        String key = ownerRequestKey(tenantId, ref.principalId(), ref.requestId());
        Path wav = directory.resolve(key + ".wav");
        Path lineage = directory.resolve(key + ".json");
        try {
            String removed = null;
            if (!Files.notExists(wav, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(wav, LinkOption.NOFOLLOW_LINKS)
                        || !ref.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(wav)))) {
                    throw new IllegalStateException("speech spool copy does not match the erased output");
                }
                if (Files.deleteIfExists(wav)) removed = ref.sha256();
            }
            // A killed writer can leave either createTempFile output behind. Only the
            // exact owner/request key plus the JDK numeric suffix is in this inventory.
            for (Path pending : pendingCopies(key)) {
                if (!Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("unexpected pending speech spool entry");
                }
                if (pending.getFileName().toString().endsWith(".wav.tmp")
                        && !ref.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(pending)))) {
                    throw new IllegalStateException("pending speech spool copy does not match the erased output");
                }
                Files.deleteIfExists(pending);
            }
            Files.deleteIfExists(lineage);
            return Optional.ofNullable(removed);
        } catch (IOException failure) {
            throw new IllegalStateException("speech spool copy could not be erased", failure);
        }
    }

    private List<Path> pendingCopies(String key) {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
        var name = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(key)
                + "[0-9]{1,20}\\.(wav|json)\\.tmp");
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(path -> name.matcher(path.getFileName().toString()).matches()).toList();
        } catch (IOException failure) {
            throw new IllegalStateException("cannot inspect pending speech spool entries", failure);
        }
    }

    String verifyAbsent(String tenantId, SpeechSpoolRef ref) {
        String key = ownerRequestKey(tenantId, ref.principalId(), ref.requestId());
        if (!pendingCopies(key).isEmpty()
                || !Files.notExists(directory.resolve(key + ".wav"), LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(directory.resolve(key + ".json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("speech spool absence is unconfirmed");
        }
        return key;
    }

    private void evict() {
        try (Stream<Path> files = Files.list(directory)) {
            List<Path> entries = new ArrayList<>(files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparingLong(MediaDevSpeechSpool::modified)).toList());
            for (int index = 0; index < entries.size() - MAX_ENTRIES; index++) {
                Path json = entries.get(index);
                String name = json.getFileName().toString();
                Files.deleteIfExists(json);
                Files.deleteIfExists(directory.resolve(name.substring(0, name.length() - ".json".length()) + ".wav"));
            }
        } catch (IOException ignored) {
            // eviction is best effort; the bound is re-applied on the next write
        }
    }

    private static long modified(Path path) {
        try { return Files.getLastModifiedTime(path).toMillis(); }
        catch (IOException unreadable) { return 0L; }
    }
}
