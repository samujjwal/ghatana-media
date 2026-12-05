package com.ghatana.audio.video.infrastructure.cache;

import com.ghatana.audio.video.infrastructure.persistence.entity.TranscriptionEntity;
import com.ghatana.core.async.AsyncOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * @doc.type class
 * @doc.purpose Source-backed transcription reads with opt-in scope-bound
 *              caching; unscoped cache access remains disabled. The current
 *              source and authority readers remain authoritative for mutable
 *              job, deletion, consent, retention, and revision state.
 * @doc.layer infrastructure
 * @doc.pattern Cache Service
 */
public class TranscriptionCacheService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TranscriptionCacheService.class);
    private static final int MAX_PENDING_INVALIDATIONS = 1_024;
    public static final String DEV_CACHE_ENABLED = "MEDIA_DEV_TRANSCRIPTION_CACHE_ENABLED";
    public static final String DEV_CACHE_REDIS_HOST = "MEDIA_DEV_TRANSCRIPTION_CACHE_REDIS_HOST";
    public static final String DEV_CACHE_REDIS_PORT = "MEDIA_DEV_TRANSCRIPTION_CACHE_REDIS_PORT";
    public static final String DEV_CACHE_REDIS_PASSWORD = "MEDIA_DEV_TRANSCRIPTION_CACHE_REDIS_PASSWORD";
    public static final String DEV_CACHE_REDIS_DATABASE = "MEDIA_DEV_TRANSCRIPTION_CACHE_REDIS_DATABASE";

    private final AudioVideoCache<String, String> cache;
    private final tools.jackson.databind.ObjectMapper objectMapper;
    private final AutoCloseable ownedBackend;
    /** Same-key invalidations join; the registry is bounded and released on completion. */
    private final ConcurrentMap<String, CompletableFuture<Void>> pendingInvalidations = new ConcurrentHashMap<>();
    private final AtomicInteger pendingInvalidationReservations = new AtomicInteger();

    public TranscriptionCacheService(
            com.ghatana.cache.DistributedCachePort<String, String> cachePort,
            tools.jackson.databind.ObjectMapper objectMapper) {
        this(cachePort, objectMapper, null);
    }

    private TranscriptionCacheService(
            com.ghatana.cache.DistributedCachePort<String, String> cachePort,
            tools.jackson.databind.ObjectMapper objectMapper,
            AutoCloseable ownedBackend) {
        this.cache = new AudioVideoCache<>(cachePort, "transcription");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper cannot be null");
        this.ownedBackend = ownedBackend;
    }

    /**
     * Creates the opt-in DEV_ONLY Redis adapter using Shared's existing Redis backend. No cache is created unless
     * explicitly enabled with a dev profile and dev identity; production compositions must use their separately
     * admitted cache owner. Invalid or unavailable optional cache configuration is handled by the host as bypass.
     */
    public static TranscriptionCacheService createDevOnlyRedisIfEnabled(
            Map<String, String> environment,
            tools.jackson.databind.ObjectMapper objectMapper) {
        Objects.requireNonNull(environment, "environment cannot be null");
        if (!"true".equalsIgnoreCase(environment.getOrDefault(DEV_CACHE_ENABLED, "false"))) return null;
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(java.util.Locale.ROOT);
        if (!"dev".equals(profile)
                || !"true".equalsIgnoreCase(environment.getOrDefault("MEDIA_DEV_IDENTITY_ENABLED", "false"))) {
            throw new IllegalArgumentException(DEV_CACHE_ENABLED
                    + " requires profile=dev and MEDIA_DEV_IDENTITY_ENABLED=true");
        }
        String host = environment.get(DEV_CACHE_REDIS_HOST);
        if (host == null || host.isBlank() || !host.equals(host.strip())) {
            throw new IllegalArgumentException(DEV_CACHE_REDIS_HOST + " must be configured when cache is enabled");
        }
        int port = boundedInt(environment.get(DEV_CACHE_REDIS_PORT), 6379, 1, 65_535, DEV_CACHE_REDIS_PORT);
        int database = boundedInt(environment.get(DEV_CACHE_REDIS_DATABASE), 0, 0, 15, DEV_CACHE_REDIS_DATABASE);
        String password = environment.get(DEV_CACHE_REDIS_PASSWORD);
        com.ghatana.cache.backend.AsyncRedisCacheBackend backend =
                new com.ghatana.cache.backend.AsyncRedisCacheBackend(host, port,
                        password == null || password.isBlank() ? null : password, database, 2_000);
        try {
            return new TranscriptionCacheService(
                    new com.ghatana.cache.DistributedCacheService(backend, "media-transcription-dev-v1"),
                    objectMapper, backend);
        } catch (RuntimeException failure) {
            backend.close();
            throw failure;
        }
    }

    private static int boundedInt(String raw, int defaultValue, int minimum, int maximum, String name) {
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value < minimum || value > maximum) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer in [" + minimum + ", " + maximum + "]");
        }
    }

    @Override public void close() {
        if (ownedBackend == null) return;
        try { ownedBackend.close(); }
        catch (Exception failure) { throw new IllegalStateException("transcription cache backend close failed", failure); }
    }

    /**
     * Combined source-and-rights identity returned with a protected transcript read. The host
     * loader must populate {@code observedScope} from immutable source/transcript records and
     * owner-authority evidence it actually read; echoing the requested cache key is not
     * independent readback. The cache adapter compares the complete value before storing or
     * returning the transcript.
     */
    public record ScopedTranscriptionSnapshot(
            AudioVideoCache.CacheKeyScope observedScope,
            UUID transcriptionId,
            TranscriptionEntity transcription) {
        public ScopedTranscriptionSnapshot {
            Objects.requireNonNull(observedScope, "observedScope cannot be null");
            Objects.requireNonNull(transcriptionId, "transcriptionId cannot be null");
            Objects.requireNonNull(transcription, "transcription cannot be null");
        }
    }

    /** A host source reader that returns the immutable identity it observed with the entity. */
    @FunctionalInterface
    public interface ScopedTranscriptionLoader {
        AsyncOperation<Optional<ScopedTranscriptionSnapshot>> load(UUID transcriptionId);
    }

    /**
     * Exact immutable artifact readback used by the Media runtime cache path. The loader supplies these identities
     * from owner-scoped artifact records and verified bytes; the adapter validates them before writing or returning
     * any payload. This deliberately avoids mapping canonical Media artifacts onto the legacy JPA entity model.
     */
    public record ImmutableTranscriptSnapshot(
            AudioVideoCache.CacheKeyScope observedScope,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            String payloadBase64) {
        public ImmutableTranscriptSnapshot {
            Objects.requireNonNull(observedScope, "observedScope cannot be null");
            sourceArtifactId = requiredSnapshotValue(sourceArtifactId, "sourceArtifactId");
            sourceArtifactVersionId = requiredSnapshotValue(sourceArtifactVersionId, "sourceArtifactVersionId");
            sourceSha256 = requiredDigest(sourceSha256, "sourceSha256");
            transcriptArtifactId = requiredSnapshotValue(transcriptArtifactId, "transcriptArtifactId");
            transcriptArtifactVersionId = requiredSnapshotValue(transcriptArtifactVersionId,
                    "transcriptArtifactVersionId");
            transcriptSha256 = requiredDigest(transcriptSha256, "transcriptSha256");
            payloadBase64 = Objects.requireNonNull(payloadBase64, "payloadBase64 cannot be null");
        }

        public static ImmutableTranscriptSnapshot fromBytes(
                AudioVideoCache.CacheKeyScope observedScope,
                String sourceArtifactId,
                String sourceArtifactVersionId,
                String sourceSha256,
                String transcriptArtifactId,
                String transcriptArtifactVersionId,
                String transcriptSha256,
                byte[] payload) {
            Objects.requireNonNull(payload, "payload cannot be null");
            return new ImmutableTranscriptSnapshot(observedScope, sourceArtifactId, sourceArtifactVersionId,
                    sourceSha256, transcriptArtifactId, transcriptArtifactVersionId, transcriptSha256,
                    Base64.getEncoder().encodeToString(payload));
        }
    }

    /** A source reader that returns bytes together with the exact immutable artifact identities it observed. */
    @FunctionalInterface
    public interface ImmutableTranscriptLoader {
        AsyncOperation<Optional<ImmutableTranscriptSnapshot>> load();
    }

    private record ScopedTranscriptionEnvelope(
            int formatVersion,
            String scopedKey,
            UUID transcriptionId,
            Long entityVersion,
            TranscriptionEntity transcription) { }

    private record ImmutableTranscriptEnvelope(
            int formatVersion,
            String scopedKey,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            String payloadBase64) { }

    /** Returns a miss until protected transcript scope can be revalidated. */
    public AsyncOperation<Optional<TranscriptionEntity>> getTranscription(String tenantId, UUID transcriptionId) {
        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (transcriptionId == null) return AsyncOperation.failure(requiredIdentifier("transcriptionId"));
        // Tenant and entity identity do not prove that consent, retention, source
        // revision, or transcript revision are still current. The cache contract
        // has no trusted authority for those facts, so a hit is not safe to expose.
        // Retire any legacy snapshot under this exact key as well. This also
        // evicts malformed/obsolete serialized values without parsing or
        // exposing bytes that have no current source authorization.
        invalidateStaleSnapshot(buildKey(tenantId, transcriptionId.toString()));
        LOG.debug("Transcription cache hit cannot be revalidated; treating as a miss");
        return AsyncOperation.success(Optional.empty());
    }

    /** Preserves the legacy write API as a no-op until complete protected scope is supplied. */
    public AsyncOperation<Void> cacheTranscription(String tenantId, TranscriptionEntity entity) {
        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (!isWritableForTenant(tenantId, entity)) {
            return AsyncOperation.failure(identityMismatch());
        }
        // This legacy API carries tenant and entity identity only. It cannot
        // partition protected transcript bytes by authenticated principal,
        // rights/purpose/classification, immutable revisions, or source
        // fingerprint, so it deliberately remains a no-op until callers can
        // supply the full trusted scope.
        LOG.debug("Transcription cache write lacks complete protected scope; skipping");
        return AsyncOperation.success(null);
    }

    /** Preserves the legacy custom-TTL write API as a no-op for unscoped transcript bytes. */
    public AsyncOperation<Void> cacheTranscription(String tenantId, TranscriptionEntity entity, Duration ttl) {
        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return AsyncOperation.failure(new IllegalArgumentException("ttl must be positive"));
        }
        if (!isWritableForTenant(tenantId, entity)) {
            return AsyncOperation.failure(identityMismatch());
        }
        LOG.debug("Transcription cache write lacks complete protected scope; skipping");
        return AsyncOperation.success(null);
    }

    /**
     * Get or load transcription using provided loader.
     */
    public AsyncOperation<TranscriptionEntity> getOrLoadTranscription(
            String tenantId,
            UUID transcriptionId,
            Function<UUID, AsyncOperation<Optional<TranscriptionEntity>>> loader) {

        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (transcriptionId == null) return AsyncOperation.failure(requiredIdentifier("transcriptionId"));
        String key = buildKey(tenantId, transcriptionId.toString());
        Objects.requireNonNull(loader, "loader cannot be null");
        // Always consult the caller's current source/authorization path. A cached
        // entity contains no trusted current scope, consent, retention, source
        // version, or immutable transcript revision to validate before exposure.
        // This API also cannot safely write the returned protected content under
        // its tenant/entity-only key. On a validated source hit, it only issues
        // best-effort invalidation of a legacy snapshot under that exact key.
        return loadCurrentTranscription(tenantId, transcriptionId, key, loader);
    }

    /**
     * Legacy Boolean authority cannot prove an exact current scope. Keep this API source-read-only:
     * a positive Boolean permits a read through the caller's current source path but never a
     * protected cache lookup/write. Unknown or rejected authority fails before the loader. Local
     * callers must not treat this compatibility path as production authority.
     */
    @Deprecated(forRemoval = false)
    public AsyncOperation<TranscriptionEntity> getOrLoadTranscription(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            Function<AudioVideoCache.CacheKeyScope, AsyncOperation<Boolean>> authorityCheck,
            Function<UUID, AsyncOperation<Optional<TranscriptionEntity>>> loader) {
        if (!isValidScopedIdentity(scope, transcriptionId)) {
            return AsyncOperation.failure(identityMismatch());
        }
        Objects.requireNonNull(authorityCheck, "authorityCheck cannot be null");
        Objects.requireNonNull(loader, "loader cannot be null");
        return checkLegacyAuthority(scope, authorityCheck).flatMap(current -> {
            if (!Boolean.TRUE.equals(current)) {
                invalidateScopedBestEffort(scope, transcriptionId);
                return AsyncOperation.failure(new SecurityException(
                        "Boolean cache authority is unavailable; source read was not started"));
            }
            invalidateScopedBestEffort(scope, transcriptionId);
            return loadCurrentTranscription(scope.tenantId(), transcriptionId,
                    buildKey(scope.tenantId(), transcriptionId.toString()), loader);
        });
    }

    /**
     * Compatibility overload retained for source compatibility. The entity-only loader cannot
     * bind its result to the complete protected source scope, so this path now fails closed and
     * never reads the protected cache or invokes the loader.
     */
    @Deprecated(forRemoval = false)
    public AsyncOperation<TranscriptionEntity> getOrLoadTranscriptionWithAuthority(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            AudioVideoCache.ScopedAuthority authority,
            Function<UUID, AsyncOperation<Optional<TranscriptionEntity>>> loader) {
        if (!isValidScopedIdentity(scope, transcriptionId)) {
            return AsyncOperation.failure(identityMismatch());
        }
        Objects.requireNonNull(authority, "authority cannot be null");
        Objects.requireNonNull(loader, "loader cannot be null");
        return AsyncOperation.failure(new SecurityException(
                "Protected transcript caching requires a scoped source snapshot"));
    }

    /**
     * Uses a host owner-backed authority provider and a source snapshot for exact current-scope
     * readback before lookup and disclosure. Fixtures may verify this boundary but do not
     * establish a production source, consent, retention, or policy authority provider.
     */
    public AsyncOperation<TranscriptionEntity> getOrLoadTranscriptionWithScopedSnapshot(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            AudioVideoCache.ScopedAuthority authority,
            ScopedTranscriptionLoader loader) {
        if (!isValidScopedIdentity(scope, transcriptionId)) {
            return AsyncOperation.failure(identityMismatch());
        }
        Objects.requireNonNull(authority, "authority cannot be null");
        Objects.requireNonNull(loader, "loader cannot be null");

        return cache.getOrLoadScopedWithAuthority(scope, transcriptionId.toString(), authority,
                ignoredKey -> loadScopedEnvelope(scope, transcriptionId, loader))
                .flatMap(encoded -> decodeOrRepairScopedEnvelope(scope, transcriptionId, encoded,
                        authority, loader, false));
    }

    /**
     * Reads one exact immutable transcript artifact through the protected cache path. Cache identity is source
     * artifact ID/version/digest + transcript artifact ID/version + every caller/rights/policy/model dimension in
     * {@link AudioVideoCache.CacheKeyScope}; the source loader must independently read the exact artifact record and
     * bytes. The caller supplies a lease-bounded TTL. A missing cache backend is handled by the caller by using its
     * normal source read directly; a cache backend error follows {@link AudioVideoCache}'s source-fallback behavior.
     */
    public AsyncOperation<byte[]> getOrLoadImmutableTranscriptWithScopedSnapshot(
            AudioVideoCache.CacheKeyScope scope,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            Duration cacheTtl,
            AudioVideoCache.ScopedAuthority authority,
            ImmutableTranscriptLoader loader) {
        validateImmutableTranscriptRequest(scope, sourceArtifactId, sourceArtifactVersionId, sourceSha256,
                transcriptArtifactId, transcriptArtifactVersionId, transcriptSha256, cacheTtl);
        Objects.requireNonNull(authority, "authority cannot be null");
        Objects.requireNonNull(loader, "loader cannot be null");
        String objectIdentity = immutableTranscriptObjectIdentity(transcriptArtifactId, transcriptArtifactVersionId);
        return cache.getOrLoadScopedWithAuthority(scope, objectIdentity, cacheTtl, authority,
                        ignoredKey -> loadImmutableTranscriptEnvelope(scope, objectIdentity, sourceArtifactId,
                                sourceArtifactVersionId, sourceSha256, transcriptArtifactId,
                                transcriptArtifactVersionId, transcriptSha256, loader))
                .flatMap(encoded -> decodeOrRepairImmutableTranscript(scope, objectIdentity, sourceArtifactId,
                        sourceArtifactVersionId, sourceSha256, transcriptArtifactId, transcriptArtifactVersionId,
                        transcriptSha256, encoded, cacheTtl, authority, loader, false));
    }

    private AsyncOperation<String> loadImmutableTranscriptEnvelope(
            AudioVideoCache.CacheKeyScope scope,
            String objectIdentity,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            ImmutableTranscriptLoader loader) {
        final AsyncOperation<Optional<ImmutableTranscriptSnapshot>> source;
        try {
            source = Objects.requireNonNull(loader.load(), "loader returned null operation");
        } catch (RuntimeException failure) {
            return AsyncOperation.failure(failure);
        }
        return source.flatMap(result -> {
            ImmutableTranscriptSnapshot snapshot = result == null ? null : result.orElse(null);
            if (snapshot == null) return AsyncOperation.success(null);
            if (!scope.equals(snapshot.observedScope())
                    || !sourceArtifactId.equals(snapshot.sourceArtifactId())
                    || !sourceArtifactVersionId.equals(snapshot.sourceArtifactVersionId())
                    || !sourceSha256.equals(snapshot.sourceSha256())
                    || !transcriptArtifactId.equals(snapshot.transcriptArtifactId())
                    || !transcriptArtifactVersionId.equals(snapshot.transcriptArtifactVersionId())
                    || !transcriptSha256.equals(snapshot.transcriptSha256())) {
                return AsyncOperation.failure(new SecurityException(
                        "Transcript artifact readback does not match the requested immutable cache scope"));
            }
            if (!payloadMatchesDigest(snapshot.payloadBase64(), transcriptSha256)) {
                return AsyncOperation.failure(new SecurityException(
                        "Transcript artifact payload digest does not match its immutable version"));
            }
            return AsyncOperation.success(encodeImmutableTranscriptEnvelope(scope, objectIdentity, snapshot));
        });
    }

    private AsyncOperation<byte[]> decodeOrRepairImmutableTranscript(
            AudioVideoCache.CacheKeyScope scope,
            String objectIdentity,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            String encoded,
            Duration cacheTtl,
            AudioVideoCache.ScopedAuthority authority,
            ImmutableTranscriptLoader loader,
            boolean refreshed) {
        if (encoded == null) return AsyncOperation.success(null);
        ImmutableTranscriptEnvelope envelope = decodeImmutableTranscriptEnvelope(encoded);
        if (isValidImmutableTranscriptEnvelope(envelope, scope, objectIdentity, sourceArtifactId,
                sourceArtifactVersionId, sourceSha256, transcriptArtifactId, transcriptArtifactVersionId,
                transcriptSha256)) {
            try {
                return AsyncOperation.success(Base64.getDecoder().decode(envelope.payloadBase64()));
            } catch (IllegalArgumentException malformed) {
                // The validation above checks this too; retain a final fail-closed guard at the disclosure boundary.
            }
        }
        if (refreshed) {
            return AsyncOperation.failure(new IllegalStateException(
                    "Immutable transcript cache entry failed identity validation after refresh"));
        }
        return cache.invalidateScoped(scope, objectIdentity).flatMap(ignored ->
                cache.getOrLoadScopedWithAuthority(scope, objectIdentity, cacheTtl, authority,
                                key -> loadImmutableTranscriptEnvelope(scope, objectIdentity, sourceArtifactId,
                                        sourceArtifactVersionId, sourceSha256, transcriptArtifactId,
                                        transcriptArtifactVersionId, transcriptSha256, loader))
                        .flatMap(reloaded -> decodeOrRepairImmutableTranscript(scope, objectIdentity,
                                sourceArtifactId, sourceArtifactVersionId, sourceSha256, transcriptArtifactId,
                                transcriptArtifactVersionId, transcriptSha256, reloaded, cacheTtl, authority,
                                loader, true)));
    }

    private String encodeImmutableTranscriptEnvelope(
            AudioVideoCache.CacheKeyScope scope,
            String objectIdentity,
            ImmutableTranscriptSnapshot snapshot) {
        try {
            return objectMapper.writeValueAsString(new ImmutableTranscriptEnvelope(1,
                    cache.buildScopedKey(scope, objectIdentity), snapshot.sourceArtifactId(),
                    snapshot.sourceArtifactVersionId(), snapshot.sourceSha256(), snapshot.transcriptArtifactId(),
                    snapshot.transcriptArtifactVersionId(), snapshot.transcriptSha256(), snapshot.payloadBase64()));
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to encode immutable transcript cache entry", failure);
        }
    }

    private ImmutableTranscriptEnvelope decodeImmutableTranscriptEnvelope(String encoded) {
        if (encoded.isBlank()) return null;
        try {
            return objectMapper.readValue(encoded, ImmutableTranscriptEnvelope.class);
        } catch (Exception malformed) {
            return null;
        }
    }

    private boolean isValidImmutableTranscriptEnvelope(
            ImmutableTranscriptEnvelope envelope,
            AudioVideoCache.CacheKeyScope scope,
            String objectIdentity,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256) {
        if (envelope == null || envelope.formatVersion() != 1
                || !Objects.equals(envelope.scopedKey(), cache.buildScopedKey(scope, objectIdentity))
                || !Objects.equals(envelope.sourceArtifactId(), sourceArtifactId)
                || !Objects.equals(envelope.sourceArtifactVersionId(), sourceArtifactVersionId)
                || !Objects.equals(envelope.sourceSha256(), sourceSha256)
                || !Objects.equals(envelope.transcriptArtifactId(), transcriptArtifactId)
                || !Objects.equals(envelope.transcriptArtifactVersionId(), transcriptArtifactVersionId)
                || !Objects.equals(envelope.transcriptSha256(), transcriptSha256)) {
            return false;
        }
        return payloadMatchesDigest(envelope.payloadBase64(), transcriptSha256);
    }

    private static boolean payloadMatchesDigest(String payloadBase64, String expectedSha256) {
        if (payloadBase64 == null) return false;
        try {
            byte[] bytes = Base64.getDecoder().decode(payloadBase64);
            return sha256Hex(bytes).equals(expectedSha256);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static void validateImmutableTranscriptRequest(
            AudioVideoCache.CacheKeyScope scope,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String sourceSha256,
            String transcriptArtifactId,
            String transcriptArtifactVersionId,
            String transcriptSha256,
            Duration cacheTtl) {
        Objects.requireNonNull(scope, "scope cannot be null");
        requiredSnapshotValue(sourceArtifactId, "sourceArtifactId");
        requiredSnapshotValue(sourceArtifactVersionId, "sourceArtifactVersionId");
        requiredDigest(sourceSha256, "sourceSha256");
        requiredSnapshotValue(transcriptArtifactId, "transcriptArtifactId");
        requiredSnapshotValue(transcriptArtifactVersionId, "transcriptArtifactVersionId");
        requiredDigest(transcriptSha256, "transcriptSha256");
        if (!Objects.equals(scope.artifactId(), sourceArtifactId)
                || !Objects.equals(scope.artifactRevision(), sourceArtifactVersionId)
                || !Objects.equals(scope.sourceFingerprint(), sourceSha256)
                || !Objects.equals(scope.transcriptRevision(), transcriptArtifactVersionId)) {
            throw new IllegalArgumentException("Cache scope does not bind the exact immutable source and transcript versions");
        }
        if (cacheTtl == null || cacheTtl.isZero() || cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must be positive");
        }
    }

    private static String immutableTranscriptObjectIdentity(String artifactId, String versionId) {
        // Framing in AudioVideoCache hashes this composite identity as one distinct component.
        return requiredSnapshotValue(artifactId, "transcriptArtifactId") + "@"
                + requiredSnapshotValue(versionId, "transcriptArtifactVersionId");
    }

    private static String requiredSnapshotValue(String value, String name) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(name + " must be nonblank and canonical");
        }
        return value;
    }

    private static String requiredDigest(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 digest");
        }
        return value;
    }

    private static String sha256Hex(byte[] value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private AsyncOperation<Boolean> checkLegacyAuthority(
            AudioVideoCache.CacheKeyScope scope,
            Function<AudioVideoCache.CacheKeyScope, AsyncOperation<Boolean>> authorityCheck) {
        CompletableFuture<Boolean> checked = new CompletableFuture<>();
        try {
            AsyncOperation<Boolean> result = authorityCheck.apply(scope);
            if (result == null) return AsyncOperation.success(false);
            result.whenComplete((current, failure) -> checked.complete(failure == null && Boolean.TRUE.equals(current)));
        } catch (Throwable unavailable) {
            checked.complete(false);
        }
        return AsyncOperation.from(checked);
    }

    private void invalidateScopedBestEffort(
            AudioVideoCache.CacheKeyScope scope, UUID transcriptionId) {
        try {
            cache.invalidateScoped(scope, transcriptionId.toString()).whenComplete((ignored, failure) -> {
                if (failure != null) LOG.debug(
                        "Scoped transcription cache invalidation failed: causeType={}",
                        failure.getClass().getSimpleName());
            });
        } catch (RuntimeException failure) {
            LOG.debug("Scoped transcription cache invalidation failed: causeType={}",
                    failure.getClass().getSimpleName());
        }
    }

    /** Invalidates one exact transcript and immutable authority/source scope. */
    public AsyncOperation<Void> invalidateTranscriptionScoped(
            AudioVideoCache.CacheKeyScope scope, UUID transcriptionId) {
        if (!isValidScopedIdentity(scope, transcriptionId)) {
            return AsyncOperation.failure(identityMismatch());
        }
        return cache.invalidateScoped(scope, transcriptionId.toString());
    }

    private AsyncOperation<String> loadScopedEnvelope(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            ScopedTranscriptionLoader loader) {
        final AsyncOperation<Optional<ScopedTranscriptionSnapshot>> source;
        try {
            source = Objects.requireNonNull(loader.load(transcriptionId), "loader returned null operation");
        } catch (RuntimeException failure) {
            return AsyncOperation.failure(failure);
        }
        return source.flatMap(result -> {
            ScopedTranscriptionSnapshot snapshot = result == null ? null : result.orElse(null);
            if (snapshot == null) return AsyncOperation.success(null);
            if (!scope.equals(snapshot.observedScope()) || !transcriptionId.equals(snapshot.transcriptionId())) {
                return AsyncOperation.failure(new SecurityException(
                        "Transcription source identity does not match requested cache scope"));
            }
            TranscriptionEntity entity = snapshot.transcription();
            if (!matchesIdentity(entity, scope.tenantId(), transcriptionId)) {
                return AsyncOperation.failure(identityMismatch());
            }
            if (entity.isDeleted()) return AsyncOperation.success(null);
            if (entity.getVersion() == null) {
                return AsyncOperation.failure(new IllegalStateException(
                        "A protected transcription cache entry requires a persisted entity version"));
            }
            return AsyncOperation.success(encodeEnvelope(scope, transcriptionId, entity));
        });
    }

    private AsyncOperation<TranscriptionEntity> decodeOrRepairScopedEnvelope(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            String encoded,
            AudioVideoCache.ScopedAuthority authority,
            ScopedTranscriptionLoader loader,
            boolean refreshed) {
        // getOrLoadScoped rechecks authority after the cache/source operation and
        // before returning this encoded value. Decode only after that final check.
        // A null loader result is an authoritative miss and is never negative-cached.
        if (encoded == null) return AsyncOperation.success(null);
        ScopedTranscriptionEnvelope envelope = decodeEnvelope(encoded);
        if (isValidEnvelope(envelope, scope, transcriptionId)) {
            return AsyncOperation.success(envelope.transcription());
        }
        if (refreshed) {
            return AsyncOperation.failure(new IllegalStateException(
                    "Scoped transcription cache entry failed identity validation after refresh"));
        }
        // Malformed or scope-mismatched values are never exposed. Retire the exact
        // key and use the same bounded, authority-checked single-flight path again.
        return cache.invalidateScoped(scope, transcriptionId.toString()).flatMap(ignored ->
                cache.getOrLoadScopedWithAuthority(scope, transcriptionId.toString(), authority,
                        key -> loadScopedEnvelope(scope, transcriptionId, loader))
                        .flatMap(reloaded -> decodeOrRepairScopedEnvelope(scope, transcriptionId, reloaded,
                                authority, loader, true)));
    }

    private String encodeEnvelope(
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId,
            TranscriptionEntity entity) {
        try {
            return objectMapper.writeValueAsString(new ScopedTranscriptionEnvelope(
                    2, cache.buildScopedKey(scope, transcriptionId.toString()), transcriptionId,
                    entity.getVersion(), entity));
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to encode scoped transcription cache entry", failure);
        }
    }

    private ScopedTranscriptionEnvelope decodeEnvelope(String encoded) {
        if (encoded == null || encoded.isBlank()) return null;
        try {
            return objectMapper.readValue(encoded, ScopedTranscriptionEnvelope.class);
        } catch (Exception malformed) {
            return null;
        }
    }

    private boolean isValidEnvelope(
            ScopedTranscriptionEnvelope envelope,
            AudioVideoCache.CacheKeyScope scope,
            UUID transcriptionId) {
        if (envelope == null || envelope.formatVersion() != 2
                || !Objects.equals(envelope.scopedKey(), cache.buildScopedKey(scope, transcriptionId.toString()))
                || !transcriptionId.equals(envelope.transcriptionId())) {
            return false;
        }
        TranscriptionEntity entity = envelope.transcription();
        return entity != null
                && matchesIdentity(entity, scope.tenantId(), transcriptionId)
                && !entity.isDeleted()
                && entity.getVersion() != null
                && Objects.equals(envelope.entityVersion(), entity.getVersion());
    }

    private static boolean isValidScopedIdentity(
            AudioVideoCache.CacheKeyScope scope, UUID transcriptionId) {
        return scope != null && transcriptionId != null
                && hasTenantId(scope.tenantId());
    }

    private AsyncOperation<TranscriptionEntity> loadCurrentTranscription(
            String tenantId,
            UUID transcriptionId,
            String key,
            Function<UUID, AsyncOperation<Optional<TranscriptionEntity>>> loader) {
        final AsyncOperation<Optional<TranscriptionEntity>> load;
        try {
            load = Objects.requireNonNull(loader.apply(transcriptionId), "loader returned null operation");
        } catch (RuntimeException loaderFailure) {
            return AsyncOperation.failure(loaderFailure);
        }
        return load.flatMap(source -> {
            if (source.isEmpty() || source.get() == null) {
                return invalidateAfterSourceDenial(key);
            }
            if (!matchesIdentity(source.get(), tenantId, transcriptionId)) {
                // A source identity violation cannot authorize a read. Retire any
                // legacy snapshot under the requested identity as a best-effort
                // defense against a later stale read, while keeping the mismatch
                // failure authoritative and avoiding tenant-wide invalidation.
                invalidateStaleSnapshot(key);
                return AsyncOperation.failure(identityMismatch());
            }
            if (source.get().isDeleted()) {
                return invalidateAfterSourceDenial(key);
            }
            // Evict any legacy tenant/entity-keyed snapshot after the current
            // source has been checked. Its key carries no source version, so
            // retaining it would let a later cache consumer observe an older
            // transcript revision. Cache cleanup is best effort; the value
            // returned here remains the authoritative source result.
            invalidateStaleSnapshot(key);
            return AsyncOperation.success(source.get());
        });
    }

    private void invalidateStaleSnapshot(String key) {
        try {
            invalidateSnapshot(key).whenComplete((ignored, invalidationFailure) -> {
                if (invalidationFailure != null) {
                    LOG.debug("Stale transcription cache invalidation failed; source result remains authoritative: causeType={}",
                            invalidationFailure.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException invalidationFailure) {
            LOG.debug("Stale transcription cache invalidation failed; source result remains authoritative: causeType={}",
                    invalidationFailure.getClass().getSimpleName());
        }
    }

    /** Best-effort cleanup never delays or changes the authoritative source denial. */
    private AsyncOperation<TranscriptionEntity> invalidateAfterSourceDenial(String key) {
        try {
            invalidateSnapshot(key).whenComplete((ignored, invalidationFailure) -> {
                if (invalidationFailure != null) {
                    LOG.debug("Stale transcription cache invalidation failed; source denial remains authoritative: causeType={}",
                            invalidationFailure.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException invalidationFailure) {
            LOG.debug("Stale transcription cache invalidation failed; source denial remains authoritative: causeType={}",
                    invalidationFailure.getClass().getSimpleName());
        }
        return AsyncOperation.success(null);
    }

    /**
     * Runs at most one invalidation per exact key and lets callers join it.
     * A source read may start cleanup immediately before an explicit delete;
     * joining avoids reporting a spurious mutation conflict for that race.
     */
    private AsyncOperation<Void> invalidateSnapshot(String key) {
        CompletableFuture<Void> existing = pendingInvalidations.get(key);
        if (existing != null) return AsyncOperation.from(existing);
        if (!reserveInvalidationSlot()) {
            existing = pendingInvalidations.get(key);
            if (existing != null) return AsyncOperation.from(existing);
            return AsyncOperation.failure(new IllegalStateException(
                    "Transcription cache invalidation coordination capacity reached"));
        }

        CompletableFuture<Void> candidate = new CompletableFuture<>();
        existing = pendingInvalidations.putIfAbsent(key, candidate);
        if (existing != null) {
            pendingInvalidationReservations.decrementAndGet();
            return AsyncOperation.from(existing);
        }

        try {
            AsyncOperation<Void> operation = Objects.requireNonNull(
                    cache.invalidate(key), "cache invalidation returned null operation");
            operation.whenComplete((ignored, failure) -> {
                pendingInvalidations.remove(key, candidate);
                pendingInvalidationReservations.decrementAndGet();
                if (failure == null) candidate.complete(null);
                else candidate.completeExceptionally(failure);
            });
        } catch (RuntimeException failure) {
            pendingInvalidations.remove(key, candidate);
            pendingInvalidationReservations.decrementAndGet();
            candidate.completeExceptionally(failure);
        }
        return AsyncOperation.from(candidate);
    }

    private boolean reserveInvalidationSlot() {
        while (true) {
            int current = pendingInvalidationReservations.get();
            if (current >= MAX_PENDING_INVALIDATIONS) return false;
            if (pendingInvalidationReservations.compareAndSet(current, current + 1)) return true;
        }
    }

    /**
     * Invalidate cached transcription.
     */
    public AsyncOperation<Void> invalidateTranscription(String tenantId, UUID transcriptionId) {
        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (transcriptionId == null) return AsyncOperation.failure(requiredIdentifier("transcriptionId"));
        String key = buildKey(tenantId, transcriptionId.toString());
        return invalidateSnapshot(key).thenRun(__ ->
            LOG.debug("Invalidated transcription cache: scopeRef={}",
                    scopeReference(tenantId, transcriptionId.toString())));
    }

    /**
     * Invalidate all transcriptions for a tenant.
     */
    public AsyncOperation<Void> invalidateAllForTenant(String tenantId) {
        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        // DistributedCachePort only exposes port-wide invalidation. Calling it
        // here would evict other tenants' entries while claiming tenant scope.
        // Fail closed until the platform contract supports scoped invalidation.
        return AsyncOperation.failure(new UnsupportedOperationException(
                "Tenant-scoped transcription cache invalidation is not supported"));
    }

    /** Preserves the legacy audio-ID write API as a no-op without complete protected scope. */
    public AsyncOperation<Void> cacheTranscriptionByAudioFileId(
            String tenantId,
            UUID audioFileId,
            TranscriptionEntity entity) {

        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (audioFileId == null) return AsyncOperation.failure(requiredIdentifier("audioFileId"));
        if (!isWritableForAudioFile(tenantId, audioFileId, entity)) {
            return AsyncOperation.failure(identityMismatch());
        }

        // Audio identity alone is also insufficient protected-content scope.
        LOG.debug("Audio transcription cache write lacks complete protected scope; skipping");
        return AsyncOperation.success(null);
    }

    /** Returns a miss until audio identity is joined to current protected scope and source revision. */
    public AsyncOperation<Optional<TranscriptionEntity>> getTranscriptionByAudioFileId(
            String tenantId,
            UUID audioFileId) {

        if (!hasTenantId(tenantId)) return AsyncOperation.failure(invalidTenantId());
        if (audioFileId == null) return AsyncOperation.failure(requiredIdentifier("audioFileId"));
        // Audio identity does not establish current consent, retention, or source
        // and transcript revisions. Do not deserialize or expose a cache hit.
        LOG.debug("Audio transcription cache hit cannot be revalidated; treating as a miss");
        return AsyncOperation.success(Optional.empty());
    }

    private String buildKey(String tenantId, String id) {
        return cache.buildKey(tenantId, id);
    }

    private String scopeReference(String tenantId, String id) {
        return AudioVideoCache.keyReference(buildKey(tenantId, id));
    }

    private static boolean matchesIdentity(TranscriptionEntity entity, String tenantId, UUID transcriptionId) {
        return entity != null && hasTenantId(tenantId) && Objects.equals(entity.getTenantId(), tenantId)
                && Objects.equals(entity.getId(), transcriptionId);
    }

    private static boolean isWritableForTenant(String tenantId, TranscriptionEntity entity) {
        return entity != null && entity.getId() != null && hasTenantId(tenantId)
                && Objects.equals(entity.getTenantId(), tenantId);
    }

    private static boolean isWritableForAudioFile(String tenantId, UUID audioFileId, TranscriptionEntity entity) {
        return entity != null && entity.getId() != null && hasTenantId(tenantId)
                && Objects.equals(entity.getTenantId(), tenantId)
                && Objects.equals(entity.getAudioFileId(), audioFileId);
    }

    private static boolean hasTenantId(String tenantId) {
        return tenantId != null && !tenantId.isBlank() && tenantId.equals(tenantId.strip());
    }

    private static IllegalArgumentException invalidTenantId() {
        return new IllegalArgumentException("tenantId must be nonblank and have no leading or trailing whitespace");
    }

    private static IllegalArgumentException requiredIdentifier(String name) {
        return new IllegalArgumentException(name + " is required");
    }

    /** Does not disclose either requested or returned identities. */
    private static IllegalStateException identityMismatch() {
        return new IllegalStateException("Transcription identity does not match requested scope");
    }
}
