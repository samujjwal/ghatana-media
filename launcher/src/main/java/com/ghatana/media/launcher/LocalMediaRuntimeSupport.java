package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobListSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobFinalizationDeadlineExceededException;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTimeStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadBeginResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadCompletionResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaUploadRequestFingerprint;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Explicit local/test implementations; none are production eligible.
 *
 * @doc.type class
 * @doc.purpose Provide Local Media Runtime Support behavior
 * @doc.layer product
 * @doc.pattern Component
 */
public final class LocalMediaRuntimeSupport {
    private LocalMediaRuntimeSupport() { }

    public static final class FileArtifactStore implements MediaArtifactStore {
        private static final String ABSOLUTE_EXPIRY_METADATA_KEY = "__mediaRuntimeAbsoluteExpiresAtEpochMillis";
        @FunctionalInterface
        interface ManifestReplaceHook {
            void beforeReplace(Path manifest) throws IOException;
        }

        private final Path root;
        private final Path metadataRoot;
        private final ObjectMapper manifestMapper =
                JsonMapper.builder().addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();
        private final ConcurrentMap<String, UploadSession> uploads = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, Duration> retention = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, MediaArtifact> artifacts = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, String> completedArtifactByUpload = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, UploadIdempotency> idempotency = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, LocalUploadManifest> manifests = new ConcurrentHashMap<>();
        private final Object beginLock = new Object();
        private final ManifestReplaceHook replaceHook;
        private final java.util.concurrent.atomic.AtomicBoolean failedClosed = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        public FileArtifactStore(Path root) {
            this(root, manifest -> { });
        }

        FileArtifactStore(Path root, ManifestReplaceHook replaceHook) {
            try {
                this.root = root.toAbsolutePath().normalize();
                this.replaceHook = java.util.Objects.requireNonNull(replaceHook, "replaceHook");
                Files.createDirectories(this.root.resolve("uploads"));
                Files.createDirectories(this.root.resolve("artifacts"));
                this.metadataRoot = this.root.resolve("metadata");
                Files.createDirectories(metadataRoot);
                for (Path directory : List.of(this.root, this.root.resolve("uploads"),
                        this.root.resolve("artifacts"), metadataRoot)) {
                    if (Files.isSymbolicLink(directory)
                            || !Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalStateException("Local Media storage paths must be confined regular directories");
                    }
                }
                if (Files.isSymbolicLink(this.root) || Files.isSymbolicLink(metadataRoot)
                        || !Files.isDirectory(metadataRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Local Media metadata path must be a confined regular directory");
                }
                recoverManifests();
            } catch (IOException failure) {
                throw new IllegalStateException("Unable to initialize local media artifact store", failure);
            }
        }

        @Override public String storeId() { return "local-file-artifacts"; }

        @Override
        public UploadSession begin(UploadRequest request, String idempotencyKey) {
            return beginWithDisposition(request, idempotencyKey).session();
        }

        @Override
        public UploadBeginResult beginDeliveryPackage(
                UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId) {
            return beginDeliveryPackage(request, idempotencyKey, eventClassification, originCorrelationId, null);
        }

        @Override
        public UploadBeginResult beginDeliveryPackage(
                UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
                String workspaceId) {
            String attemptId = request == null ? null : (String) request.metadata().get("attemptId");
            String expectedKey = attemptId == null ? "" : "transcode-output:" + sha256(
                    attemptId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (request == null || attemptId == null || !attemptId.matches("media-attempt-v1:[a-f0-9]{64}")
                    || !expectedKey.equals(idempotencyKey) || request.absoluteExpiresAt() == null
                    || eventClassification == null || !java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED")
                            .contains(eventClassification)
                    || originCorrelationId == null || originCorrelationId.isBlank()
                    || originCorrelationId.length() > 255
                    || originCorrelationId.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Exact private delivery package identity and lifecycle are required");
            }
            return beginWithDisposition(request, idempotencyKey, workspaceId, true);
        }

        @Override
        public boolean abortDeliveryPackage(
                String tenantId, String principalId, String uploadId, String attemptId) {
            ensureActive();
            if (attemptId == null || !attemptId.matches("media-attempt-v1:[a-f0-9]{64}")) return false;
            String expectedIdempotencyKey = "transcode-output:" + sha256(
                    attemptId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String key = key(tenantId, uploadId);
            synchronized (key.intern()) {
                UploadSession current = uploads.get(key);
                LocalUploadManifest manifest = manifests.get(key);
                if (current == null || manifest == null || !manifest.deliveryPackage()
                        || !current.principalId().equals(principalId)
                        || !manifest.idempotencyKey().equals(expectedIdempotencyKey)
                        || !attemptId.equals(manifest.metadata().get("attemptId"))) {
                    return false;
                }
                if (current.status() == UploadStatus.OPEN) {
                    UploadSession aborted = copy(current, current.bytesReceived(), current.nextChunkIndex(),
                            UploadStatus.ABORTED);
                    LocalUploadManifest abortedManifest = withSession(manifest, aborted);
                    saveManifest(abortedManifest);
                    manifests.put(key, abortedManifest);
                    uploads.put(key, aborted);
                } else if (current.status() != UploadStatus.ABORTED) {
                    return false;
                }

                Path upload = uploadPath(uploadId);
                if (Files.exists(upload, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    validateUploadFile(upload);
                    try {
                        Files.deleteIfExists(upload);
                    } catch (IOException failure) {
                        failedClosed.set(true);
                        throw unavailable("abort staged delivery package", failure);
                    }
                }
                return true;
            }
        }

        @Override
        public UploadBeginResult beginWithDisposition(UploadRequest request, String idempotencyKey) {
            return beginWithDisposition(request, idempotencyKey, null);
        }

        @Override
        public UploadBeginResult beginWithDisposition(
                UploadRequest request, String idempotencyKey, String workspaceId) {
            return beginWithDisposition(request, idempotencyKey, workspaceId, false);
        }

        private UploadBeginResult beginWithDisposition(
                UploadRequest request, String idempotencyKey, String workspaceId, boolean deliveryPackage) {
            ensureActive();
            java.util.Objects.requireNonNull(request, "request");
            requireIdempotencyKey(idempotencyKey);
            workspaceId = checkedWorkspaceId(workspaceId);
            String fingerprint = MediaUploadRequestFingerprint.compute(request);
            String replayKey = idempotencyKey(request.tenantId(), request.principalId(), idempotencyKey);
            synchronized (beginLock) {
                UploadIdempotency existing = idempotency.get(replayKey);
                if (existing != null) {
                    if (existing.fingerprint() == null || !existing.fingerprint().equals(fingerprint)) {
                        throw new IllegalArgumentException("Idempotency-Key was already used with a different upload request");
                    }
                    UploadSession session = uploads.get(key(request.tenantId(), existing.uploadId()));
                    if (session == null) throw new IllegalStateException("Media upload idempotency index is inconsistent");
                    LocalUploadManifest existingManifest = manifests.get(key(request.tenantId(), existing.uploadId()));
                    if (existingManifest == null || !java.util.Objects.equals(existingManifest.workspaceId(), workspaceId)
                            || existingManifest.deliveryPackage() != deliveryPackage) {
                        throw new IllegalArgumentException(
                                "Idempotency-Key was already used with a different upload target");
                    }
                    if (session.status() == UploadStatus.OPEN) {
                        Path source = uploadPath(session.uploadId());
                        validateUploadFile(source);
                        if (!Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            throw new IllegalStateException("Idempotent Media upload is missing its source bytes");
                        }
                    }
                    if (session.status() == UploadStatus.COMPLETED) {
                        String artifactId = completedArtifactByUpload.get(key(request.tenantId(), session.uploadId()));
                        if (artifactId == null || !artifacts.containsKey(key(request.tenantId(), artifactId))) {
                            throw new IllegalStateException("Completed Media upload is missing its stored artifact");
                        }
                    }
                    return new UploadBeginResult(session, false);
                }
                String uploadId = UUID.randomUUID().toString();
                Instant now = Instant.ofEpochMilli(System.currentTimeMillis());
                Instant sessionExpiresAt = request.absoluteExpiresAt() == null
                        ? now.plusSeconds(3_600) : request.absoluteExpiresAt();
                if (!sessionExpiresAt.isAfter(now)) {
                    throw new IllegalArgumentException("absolute upload expiry must be in the future");
                }
                UploadSession session = new UploadSession(
                        uploadId, request.tenantId(), request.principalId(), safeName(request.fileName()), request.contentType(),
                        request.expectedSizeBytes(), request.expectedSha256(), request.classification(),
                        request.retention(), now, sessionExpiresAt, 0L, 0, UploadStatus.OPEN, request.metadata());
                String uploadKey = key(request.tenantId(), uploadId);
                LocalUploadManifest manifest = manifest(request, idempotencyKey, fingerprint, session,
                        request.retention(), workspaceId, deliveryPackage, null, null, null, null);
                saveManifest(manifest);
                try { Files.createFile(uploadPath(uploadId)); }
                catch (IOException failure) {
                    failedClosed.set(true);
                    throw unavailable("create upload", failure);
                }
                uploads.put(uploadKey, session);
                retention.put(uploadKey, request.retention());
                manifests.put(uploadKey, manifest);
                idempotency.put(replayKey, new UploadIdempotency(uploadId, fingerprint));
                return new UploadBeginResult(session, true);
            }
        }

        @Override
        public UploadSession append(String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes) {
            return append(tenantId, principalId, uploadId, chunkIndex, bytes,
                    MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES);
        }

        @Override
        public UploadSession append(
                String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes,
                long maximumArtifactBytes) {
            ensureActive();
            if (maximumArtifactBytes < 1
                    || maximumArtifactBytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
                throw new IllegalArgumentException("maximumArtifactBytes is outside the Media service limit");
            }
            if (chunkIndex < 0) throw new IllegalArgumentException("chunkIndex must not be negative");
            if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("chunk bytes are required");
            String key = key(tenantId, uploadId);
            synchronized (key.intern()) {
                UploadSession current = uploads.get(key);
                if (current == null || !current.principalId().equals(principalId)) {
                    throw new IllegalArgumentException("Open upload session not found");
                }
                if (current.status() != UploadStatus.OPEN) {
                    throw new IllegalStateException("Upload session is not open");
                }
                if (current.expectedSizeBytes() > maximumArtifactBytes) {
                    throw new IllegalArgumentException("Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
                }
                if (!current.expiresAt().isAfter(Instant.now())) {
                    UploadSession expired = copy(current, current.bytesReceived(), current.nextChunkIndex(), UploadStatus.EXPIRED);
                    LocalUploadManifest manifest = withSession(manifests.get(key), expired);
                    saveManifest(manifest);
                    manifests.put(key, manifest);
                    uploads.put(key, expired);
                    throw new IllegalStateException("Upload session expired");
                }
                LocalUploadManifest currentManifest = manifests.get(key);
                if (currentManifest == null || currentManifest.chunkReceipts() == null) {
                    throw new IllegalStateException("Upload chunk receipts are missing; retry is unsafe");
                }
                String chunkDigest = sha256(bytes);
                if (chunkIndex < current.nextChunkIndex()) {
                    if (chunkIndex >= currentManifest.chunkReceipts().size()) {
                        throw new IllegalStateException("Upload chunk receipt index is inconsistent");
                    }
                    ChunkReceipt receipt = currentManifest.chunkReceipts().get(chunkIndex);
                    if (receipt.chunkIndex() != chunkIndex || receipt.length() != bytes.length
                            || !receipt.sha256().equals(chunkDigest)) {
                        throw new IllegalStateException("Upload chunk index already exists with different content");
                    }
                    Path source = uploadPath(uploadId);
                    if (!matchesChunkReceipt(source, receipt)) {
                        failedClosed.set(true);
                        throw new IllegalStateException("Stored upload chunk does not match its persisted receipt");
                    }
                    return current;
                }
                if (chunkIndex != current.nextChunkIndex()) {
                    throw new IllegalArgumentException("Expected chunk index " + current.nextChunkIndex());
                }
                long total = current.bytesReceived() + bytes.length;
                if (total > current.expectedSizeBytes()) throw new IllegalArgumentException("Upload exceeds expected size");
                try {
                    Path source = uploadPath(uploadId);
                    validateRegularFileIfPresent(source);
                    if (!Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || Files.size(source) != current.bytesReceived()) {
                        throw new IllegalStateException("Upload bytes and persisted chunk progress disagree; retry is unsafe");
                    }
                } catch (IOException failure) {
                    throw unavailable("inspect upload progress", failure);
                } catch (IllegalStateException failure) {
                    if (failure.getMessage() != null && failure.getMessage().contains("non-symlink")) {
                        failedClosed.set(true);
                    }
                    throw failure;
                }
                try {
                    Path source = uploadPath(uploadId);
                    validateRegularFileIfPresent(source);
                    Files.write(source, bytes, StandardOpenOption.APPEND);
                }
                catch (IOException failure) {
                    failedClosed.set(true);
                    throw unavailable("append upload chunk", failure);
                } catch (IllegalStateException failure) {
                    failedClosed.set(true);
                    throw failure;
                }
                UploadSession updated = copy(current, total, chunkIndex + 1, UploadStatus.OPEN);
                List<ChunkReceipt> receipts = new ArrayList<>(currentManifest.chunkReceipts());
                receipts.add(new ChunkReceipt(chunkIndex, current.bytesReceived(), bytes.length, chunkDigest));
                LocalUploadManifest manifest = withSession(currentManifest, updated, receipts);
                try {
                    saveManifest(manifest);
                } catch (RuntimeException failure) {
                    failedClosed.set(true);
                    throw failure;
                }
                manifests.put(key, manifest);
                uploads.put(key, updated);
                return updated;
            }
        }

        @Override
        public MediaArtifact complete(String tenantId, String principalId, String uploadId) {
            return completeWithDisposition(tenantId, principalId, uploadId).artifact();
        }

        @Override
        public UploadCompletionResult completeWithDisposition(String tenantId, String principalId, String uploadId) {
            ensureActive();
            String key = key(tenantId, uploadId);
            synchronized (key.intern()) {
                UploadSession current = uploads.get(key);
                if (current == null || !current.principalId().equals(principalId)) {
                    throw new IllegalArgumentException("Open upload session not found");
                }
                if (current.status() == UploadStatus.COMPLETED) {
                    String artifactId = completedArtifactByUpload.get(key);
                    MediaArtifact existing = artifactId == null ? null : artifacts.get(key(tenantId, artifactId));
                    if (existing != null) return new UploadCompletionResult(existing, false);
                    throw new IllegalStateException("Completed upload is missing its stored artifact");
                }
                if (current.status() == UploadStatus.FINALIZING) {
                    LocalUploadManifest pending = manifests.get(key);
                    if (pending == null) throw new IllegalStateException("Finalizing upload is missing its persisted manifest");
                    return new UploadCompletionResult(finishLocalFinalization(key, pending), false);
                }
                if (current.status() != UploadStatus.OPEN) {
                    throw new IllegalStateException("Upload session is not open");
                }
                if (!current.expiresAt().isAfter(Instant.now())) {
                    UploadSession expired = copy(current, current.bytesReceived(), current.nextChunkIndex(),
                            UploadStatus.EXPIRED);
                    LocalUploadManifest expiredManifest = withSession(manifests.get(key), expired);
                    saveManifest(expiredManifest);
                    manifests.put(key, expiredManifest);
                    uploads.put(key, expired);
                    throw new IllegalStateException("Upload session expired");
                }
                if (current.bytesReceived() != current.expectedSizeBytes()) {
                    throw new IllegalStateException("Upload size does not match expected size");
                }
                Path upload = uploadPath(uploadId);
                validateUploadFile(upload);
                String digest = sha256(upload);
                if (!digest.equals(current.expectedSha256())) {
                    UploadSession aborted = copy(current, current.bytesReceived(), current.nextChunkIndex(),
                            UploadStatus.ABORTED);
                    LocalUploadManifest abortedManifest = withSession(manifests.get(key), aborted);
                    try {
                        saveManifest(abortedManifest);
                    } catch (RuntimeException failure) {
                        failedClosed.set(true);
                        throw failure;
                    }
                    manifests.put(key, abortedManifest);
                    uploads.put(key, aborted);
                    throw new IllegalStateException("Upload checksum does not match expected SHA-256");
                }
                long createdAt = Instant.now().toEpochMilli();
                Duration requestedRetention = retention.getOrDefault(key, Duration.ofDays(1));
                long expiresAt = absoluteExpiry(manifests.get(key)) == null
                        ? Instant.ofEpochMilli(createdAt).plus(requestedRetention).toEpochMilli()
                        : absoluteExpiry(manifests.get(key)).toEpochMilli();
                if (expiresAt <= System.currentTimeMillis()) {
                    throw new IllegalStateException("Absolute Media artifact expiry elapsed before finalization");
                }
                LocalUploadManifest pending = withFinalization(manifests.get(key), UUID.randomUUID().toString(),
                        createdAt, expiresAt);
                saveManifest(pending);
                manifests.put(key, pending);
                UploadSession finalizing = copy(current, current.bytesReceived(), current.nextChunkIndex(), UploadStatus.FINALIZING);
                uploads.put(key, finalizing);
                return new UploadCompletionResult(finishLocalFinalization(key, pending), true);
            }
        }

        @Override public Optional<UploadSession> upload(String tenantId, String uploadId) {
            ensureActive();
            return Optional.ofNullable(uploads.get(key(tenantId, uploadId)));
        }
        @Override
        public Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String uploadId) {
            ensureActive();
            LocalUploadManifest manifest = manifests.get(key(tenantId, uploadId));
            if (manifest == null || !manifest.principalId().equals(principalId)) return Optional.empty();
            return Optional.ofNullable(manifest.workspaceId());
        }
        @Override
        public Optional<String> lifecycleWorkspaceId(
                String tenantId, String principalId, String artifactId, String artifactVersionId) {
            ensureActive();
            return manifests.values().stream()
                    .filter(manifest -> manifest.tenantId().equals(tenantId)
                            && manifest.principalId().equals(principalId)
                            && artifactId.equals(manifest.artifactId())
                            && artifactVersionId.equals(manifest.artifactVersionId())
                            && UploadStatus.COMPLETED.name().equals(manifest.status()))
                    .map(LocalUploadManifest::workspaceId)
                    .filter(java.util.Objects::nonNull)
                    .findFirst();
        }
        @Override public Optional<MediaArtifact> artifact(String tenantId, String artifactId) {
            ensureActive();
            return Optional.ofNullable(artifacts.get(key(tenantId, artifactId)))
                    .filter(value -> value.expiresAt().isAfter(Instant.now()));
        }
        @Override
        public Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
                OutputStream target, long maxBytes) throws IOException {
            java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
            return copyContent(tenantId, principalId, artifactId, expectedVersion, null, target, maxBytes);
        }

        @Override
        public Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, com.ghatana.media.runtime.MediaArtifactVersionReference reference,
                OutputStream target, long maxBytes) throws IOException {
            java.util.Objects.requireNonNull(reference, "reference");
            return copyContent(tenantId, principalId, reference.artifactId(), null, reference.versionId(), target, maxBytes);
        }

        private Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
                String expectedOpaqueVersion, OutputStream target, long maxBytes) throws IOException {
            ensureActive();
            java.util.Objects.requireNonNull(target, "target");
            if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
            MediaArtifact artifact = artifacts.get(key(tenantId, artifactId));
            if (artifact == null || !artifact.expiresAt().isAfter(Instant.now())
                    || !artifact.principalId().equals(principalId)
                    || expectedVersion != null && !artifact.version().equals(expectedVersion)
                    || expectedOpaqueVersion != null && !artifact.versionId().equals(expectedOpaqueVersion)) {
                return Optional.empty();
            }
            if (artifact.sizeBytes() > maxBytes) {
                throw new IllegalArgumentException("MEDIA_ARTIFACT_READ_LIMIT: source exceeds the requested byte ceiling");
            }

            Path source = artifactPath(checkedUuid(artifactId));
            validateRegularFileIfPresent(source);
            if (!Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || Files.size(source) != artifact.sizeBytes()) {
                failedClosed.set(true);
                throw new IOException("Stored Media artifact size does not match its immutable metadata");
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
            long copied = 0;
            byte[] buffer = new byte[64 * 1024];
            try (InputStream input = Files.newInputStream(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    copied = Math.addExact(copied, read);
                    if (copied > maxBytes || copied > artifact.sizeBytes()) {
                        throw new IOException("Stored Media artifact exceeded its immutable byte ceiling");
                    }
                    digest.update(buffer, 0, read);
                    target.write(buffer, 0, read);
                }
            } catch (ArithmeticException overflow) {
                throw new IOException("Media artifact byte count overflow", overflow);
            }
            String actualSha256 = HexFormat.of().formatHex(digest.digest());
            if (copied != artifact.sizeBytes() || !actualSha256.equals(artifact.sha256())) {
                failedClosed.set(true);
                throw new IOException("Stored Media artifact bytes do not match their immutable version");
            }
            return Optional.of(new ArtifactContentReadReceipt(artifact.version(), actualSha256, copied));
        }
        @Override public boolean durable() { return false; }
        @Override public boolean productionEligible() { return false; }
        @Override public boolean ready() {
            return !closed.get() && !failedClosed.get() && writableDirectory(root)
                    && writableDirectory(root.resolve("uploads"))
                    && writableDirectory(root.resolve("artifacts"))
                    && writableDirectory(metadataRoot);
        }
        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            uploads.clear(); retention.clear(); artifacts.clear(); completedArtifactByUpload.clear(); idempotency.clear();
            manifests.clear();
        }

        private Path uploadPath(String id) { return safeResolve(root.resolve("uploads"), id + ".part"); }
        private Path artifactPath(String id) { return safeResolve(root.resolve("artifacts"), id + ".bin"); }
        private static Path safeResolve(Path directory, String file) {
            Path resolved = directory.resolve(file).normalize();
            if (!resolved.startsWith(directory)) throw new SecurityException("Invalid media storage path");
            return resolved;
        }
        private static String safeName(String value) {
            return Path.of(value).getFileName().toString().replaceAll("[\\r\\n]", "_");
        }
        private static UploadSession copy(UploadSession current, long bytes, int next, UploadStatus status) {
            return new UploadSession(current.uploadId(), current.tenantId(), current.principalId(), current.fileName(), current.contentType(),
                    current.expectedSizeBytes(), current.expectedSha256(), current.classification(), current.retention(), current.createdAt(),
                    current.expiresAt(), bytes, next, status, current.metadata());
        }

        private void ensureActive() {
            if (closed.get()) throw new IllegalStateException("Local Media artifact store is closed");
            if (failedClosed.get()) throw new IllegalStateException("Local Media artifact store failed closed after an uncertain metadata write");
            for (Path directory : List.of(root, root.resolve("uploads"), root.resolve("artifacts"), metadataRoot)) {
                if (Files.isSymbolicLink(directory)
                        || !Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    failedClosed.set(true);
                    throw new IllegalStateException("Local Media storage path escaped its confined directory");
                }
            }
        }

        private void validateUploadFile(Path path) {
            try {
                validateRegularFileIfPresent(path);
            } catch (IllegalStateException failure) {
                failedClosed.set(true);
                throw failure;
            }
        }

        private LocalUploadManifest manifest(
                UploadRequest request, String idempotencyKey, String fingerprint, UploadSession session,
                Duration requestedRetention, String workspaceId, boolean deliveryPackage,
                String artifactId, String artifactVersionId,
                Long artifactCreatedAt, Long artifactExpiresAt) {
            return new LocalUploadManifest(4,
                    session.tenantId(), session.principalId(), workspaceId, session.uploadId(),
                    request.fileName(), session.fileName(), session.contentType(), session.expectedSizeBytes(),
                    session.expectedSha256(), session.classification(), requestedRetention.getSeconds(),
                    requestedRetention.getNano(), session.createdAt().toEpochMilli(), session.expiresAt().toEpochMilli(),
                    session.bytesReceived(), session.nextChunkIndex(), List.of(), session.status().name(),
                    persistedUploadMetadata(request),
                    idempotencyKey, fingerprint, deliveryPackage, artifactId, artifactVersionId,
                    artifactCreatedAt, artifactExpiresAt);
        }

        private static Map<String, Object> persistedUploadMetadata(UploadRequest request) {
            Map<String, Object> metadata = new LinkedHashMap<>(request.metadata());
            if (request.absoluteExpiresAt() != null) {
                if (metadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) {
                    throw new IllegalArgumentException("upload metadata contains a reserved runtime field");
                }
                metadata.put(ABSOLUTE_EXPIRY_METADATA_KEY, request.absoluteExpiresAt().toEpochMilli());
            }
            return Map.copyOf(metadata);
        }

        private static Instant absoluteExpiry(LocalUploadManifest manifest) {
            Object value = manifest == null ? null : manifest.metadata().get(ABSOLUTE_EXPIRY_METADATA_KEY);
            if (value == null) return null;
            if (!(value instanceof Number number)) {
                throw new IllegalStateException("Persisted absolute Media expiry is malformed");
            }
            try {
                return Instant.ofEpochMilli(new java.math.BigDecimal(number.toString()).longValueExact());
            } catch (RuntimeException malformed) {
                throw new IllegalStateException("Persisted absolute Media expiry is malformed", malformed);
            }
        }

        private static Map<String, Object> publicUploadMetadata(Map<String, Object> metadata) {
            if (!metadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) return metadata;
            Map<String, Object> publicMetadata = new LinkedHashMap<>(metadata);
            publicMetadata.remove(ABSOLUTE_EXPIRY_METADATA_KEY);
            return Map.copyOf(publicMetadata);
        }

        private LocalUploadManifest withSession(LocalUploadManifest manifest, UploadSession session) {
            return withSession(manifest, session, manifest == null ? null : manifest.chunkReceipts());
        }

        private LocalUploadManifest withSession(
                LocalUploadManifest manifest, UploadSession session, List<ChunkReceipt> chunkReceipts) {
            if (manifest == null) throw new IllegalStateException("Local Media upload is missing its persisted manifest");
            return new LocalUploadManifest(manifest.manifestVersion(), manifest.tenantId(), manifest.principalId(),
                    manifest.workspaceId(), manifest.uploadId(), manifest.requestFileName(), manifest.fileName(), manifest.contentType(),
                    manifest.expectedSizeBytes(), manifest.expectedSha256(), manifest.classification(),
                    manifest.retentionSeconds(), manifest.retentionNanos(), manifest.createdAt(), manifest.expiresAt(),
                    session.bytesReceived(), session.nextChunkIndex(), chunkReceipts, session.status().name(), manifest.metadata(),
                    manifest.idempotencyKey(), manifest.requestFingerprint(), manifest.deliveryPackage(), manifest.artifactId(),
                    manifest.artifactVersionId(), manifest.artifactCreatedAt(), manifest.artifactExpiresAt());
        }

        private LocalUploadManifest withFinalization(LocalUploadManifest manifest, String artifactId,
                long artifactCreatedAt, long artifactExpiresAt) {
            if (manifest == null) throw new IllegalStateException("Local Media upload is missing its persisted manifest");
            return new LocalUploadManifest(manifest.manifestVersion(), manifest.tenantId(), manifest.principalId(),
                    manifest.workspaceId(), manifest.uploadId(), manifest.requestFileName(), manifest.fileName(), manifest.contentType(),
                    manifest.expectedSizeBytes(), manifest.expectedSha256(), manifest.classification(),
                    manifest.retentionSeconds(), manifest.retentionNanos(), manifest.createdAt(), manifest.expiresAt(),
                    manifest.bytesReceived(), manifest.nextChunkIndex(), manifest.chunkReceipts(), UploadStatus.FINALIZING.name(),
                    manifest.metadata(), manifest.idempotencyKey(), manifest.requestFingerprint(), manifest.deliveryPackage(), artifactId,
                    MediaArtifact.issueVersionId(), artifactCreatedAt, artifactExpiresAt);
        }

        private LocalUploadManifest asCompleted(LocalUploadManifest manifest) {
            return new LocalUploadManifest(manifest.manifestVersion(), manifest.tenantId(), manifest.principalId(),
                    manifest.workspaceId(), manifest.uploadId(), manifest.requestFileName(), manifest.fileName(), manifest.contentType(),
                    manifest.expectedSizeBytes(), manifest.expectedSha256(), manifest.classification(),
                    manifest.retentionSeconds(), manifest.retentionNanos(), manifest.createdAt(), manifest.expiresAt(),
                    manifest.bytesReceived(), manifest.nextChunkIndex(), manifest.chunkReceipts(), UploadStatus.COMPLETED.name(),
                    manifest.metadata(), manifest.idempotencyKey(), manifest.requestFingerprint(), manifest.deliveryPackage(), manifest.artifactId(),
                    manifest.artifactVersionId(), manifest.artifactCreatedAt(), manifest.artifactExpiresAt());
        }

        private LocalUploadManifest withArtifactVersionId(LocalUploadManifest manifest, String artifactVersionId) {
            return new LocalUploadManifest(manifest.manifestVersion(), manifest.tenantId(), manifest.principalId(),
                    manifest.workspaceId(), manifest.uploadId(), manifest.requestFileName(), manifest.fileName(), manifest.contentType(),
                    manifest.expectedSizeBytes(), manifest.expectedSha256(), manifest.classification(),
                    manifest.retentionSeconds(), manifest.retentionNanos(), manifest.createdAt(), manifest.expiresAt(),
                    manifest.bytesReceived(), manifest.nextChunkIndex(), manifest.chunkReceipts(), manifest.status(),
                    manifest.metadata(), manifest.idempotencyKey(), manifest.requestFingerprint(), manifest.deliveryPackage(), manifest.artifactId(),
                    artifactVersionId, manifest.artifactCreatedAt(), manifest.artifactExpiresAt());
        }

        private MediaArtifact finishLocalFinalization(String uploadKey, LocalUploadManifest pending) {
            if (pending.artifactId() == null || pending.artifactCreatedAt() == null
                    || pending.artifactExpiresAt() == null) {
                throw new IllegalStateException("Finalizing Media upload has incomplete persisted artifact identity");
            }
            Path source = uploadPath(checkedUuid(pending.uploadId()));
            Path destination = artifactPath(checkedUuid(pending.artifactId()));
            validateRegularFileIfPresent(source);
            validateRegularFileIfPresent(destination);
            boolean sourceExists = Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            boolean destinationExists = Files.exists(destination, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (sourceExists == destinationExists) {
                throw new IllegalStateException("Finalizing Media upload has ambiguous source/destination bytes");
            }
            Path bytes = sourceExists ? source : destination;
            validateBytes(bytes, pending.expectedSizeBytes(), pending.expectedSha256());
            validateChunkReceipts(bytes, pending);
            if (sourceExists) {
                try {
                    Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    failedClosed.set(true);
                    throw new IllegalStateException("Atomic local artifact finalization is not supported", unsupported);
                } catch (IOException failure) {
                    failedClosed.set(true);
                    throw unavailable("finalize artifact", failure);
                }
            }
            MediaArtifact artifact = new MediaArtifact(
                    pending.tenantId(), pending.principalId(), pending.artifactId(), pending.artifactVersionId(),
                    pending.fileName(),
                    pending.contentType(), pending.expectedSizeBytes(), pending.expectedSha256(),
                    destination.toUri().toString(), pending.classification(),
                    Instant.ofEpochMilli(pending.artifactCreatedAt()), Instant.ofEpochMilli(pending.artifactExpiresAt()),
                    publicUploadMetadata(pending.metadata()));
            LocalUploadManifest completed = asCompleted(pending);
            saveManifest(completed);
            manifests.put(uploadKey, completed);
            uploads.put(uploadKey, completed.session());
            retention.remove(uploadKey);
            artifacts.put(key(pending.tenantId(), pending.artifactId()), artifact);
            completedArtifactByUpload.put(uploadKey, pending.artifactId());
            return artifact;
        }

        private void recoverManifests() throws IOException {
            try (var paths = Files.list(metadataRoot)) {
                for (Path path : paths.filter(item -> item.getFileName().toString().endsWith(".json")).toList()) {
                    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalStateException("Local Media upload manifest must be a regular non-symlink file");
                    }
                    LocalUploadManifest manifest = manifestMapper.readValue(path.toFile(), LocalUploadManifest.class);
                    validateManifest(manifest, path);
                }
            }
        }

        private void validateManifest(LocalUploadManifest manifest, Path path) {
            if ((manifest.manifestVersion() != 2 && manifest.manifestVersion() != 3
                    && manifest.manifestVersion() != 4)
                    || (manifest.manifestVersion() == 2 && manifest.workspaceId() != null)
                    || (manifest.manifestVersion() == 3 && checkedWorkspaceId(manifest.workspaceId()) == null)
                    || (manifest.manifestVersion() < 4 && manifest.deliveryPackage())) {
                throw new IllegalStateException("Unsupported local Media manifest version or workspace attribution");
            }
            if (manifest.workspaceId() != null) checkedWorkspaceId(manifest.workspaceId());
            String uploadId = checkedUuid(manifest.uploadId());
            if (!path.equals(manifestPath(uploadId))) throw new IllegalStateException("Local Media manifest identity/path mismatch");
            requireManifestText(manifest.tenantId(), "tenantId");
            requireManifestText(manifest.principalId(), "principalId");
            requireManifestText(manifest.requestFileName(), "requestFileName");
            requireManifestText(manifest.idempotencyKey(), "idempotencyKey");
            requireManifestText(manifest.requestFingerprint(), "requestFingerprint");
            Duration duration = Duration.ofSeconds(manifest.retentionSeconds(), manifest.retentionNanos());
            UploadRequest request = new UploadRequest(manifest.tenantId(), manifest.principalId(),
                    manifest.requestFileName(), manifest.contentType(), manifest.expectedSizeBytes(),
                    manifest.expectedSha256(), manifest.classification(), duration,
                    publicUploadMetadata(manifest.metadata()), absoluteExpiry(manifest));
            if (!MediaUploadRequestFingerprint.compute(request).equals(manifest.requestFingerprint())) {
                throw new IllegalStateException("Local Media upload manifest request fingerprint is invalid");
            }
            String replayKey = idempotencyKey(manifest.tenantId(), manifest.principalId(), manifest.idempotencyKey());
            UploadIdempotency old = idempotency.putIfAbsent(
                    replayKey, new UploadIdempotency(uploadId, manifest.requestFingerprint()));
            if (old != null) throw new IllegalStateException("Duplicate local Media upload idempotency manifest");
            UploadSession session = manifest.session();
            String uploadKey = key(manifest.tenantId(), uploadId);
            UploadStatus status = session.status();
            if (status == UploadStatus.OPEN) {
                Path source = uploadPath(uploadId);
                validateRegularFileIfPresent(source);
                if (!Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || size(source) != manifest.bytesReceived()) {
                    throw new IllegalStateException("Local Media upload bytes and manifest progress disagree");
                }
                validateChunkReceipts(source, manifest);
            } else if (status == UploadStatus.FINALIZING) {
                LocalUploadManifest completed = recoverFinalizingManifest(uploadKey, manifest);
                session = completed.session();
                manifest = completed;
            } else if (status == UploadStatus.COMPLETED) {
                validateCompleted(manifest);
                if (manifest.artifactVersionId() == null) {
                    manifest = withArtifactVersionId(manifest, MediaArtifact.issueVersionId());
                    saveManifest(manifest);
                }
                Path artifactPath = artifactPath(checkedUuid(manifest.artifactId()));
                validateChunkReceipts(artifactPath, manifest);
                artifacts.put(key(manifest.tenantId(), manifest.artifactId()), artifact(manifest, artifactPath));
                completedArtifactByUpload.put(uploadKey, manifest.artifactId());
            }
            uploads.put(uploadKey, session);
            retention.put(uploadKey, duration);
            manifests.put(uploadKey, manifest);
        }

        private static void validateChunkReceipts(Path path, LocalUploadManifest manifest) {
            List<ChunkReceipt> receipts = manifest.chunkReceipts();
            if (receipts == null || receipts.size() != manifest.nextChunkIndex()) {
                throw new IllegalStateException("Local Media chunk receipt count does not match upload progress");
            }
            long offset = 0L;
            for (int index = 0; index < receipts.size(); index++) {
                ChunkReceipt receipt = receipts.get(index);
                if (receipt == null || receipt.chunkIndex() != index || receipt.offset() != offset
                        || receipt.length() < 1 || receipt.sha256() == null
                        || !receipt.sha256().matches("[0-9a-f]{64}")
                        || !matchesChunkReceipt(path, receipt)) {
                    throw new IllegalStateException("Local Media chunk receipt chain is invalid");
                }
                offset = Math.addExact(offset, receipt.length());
            }
            if (offset != manifest.bytesReceived() || size(path) != manifest.bytesReceived()) {
                throw new IllegalStateException("Local Media chunk receipts disagree with stored byte progress");
            }
        }

        private static boolean matchesChunkReceipt(Path path, ChunkReceipt receipt) {
            validateRegularFileIfPresent(path);
            if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
            try (var file = new java.io.RandomAccessFile(path.toFile(), "r")) {
                if (receipt.offset() < 0 || receipt.length() < 1
                        || receipt.offset() + receipt.length() > file.length()) return false;
                byte[] bytes = new byte[receipt.length()];
                file.seek(receipt.offset());
                file.readFully(bytes);
                return sha256(bytes).equals(receipt.sha256());
            } catch (IOException failure) {
                throw unavailable("verify local Media chunk receipt", failure);
            }
        }

        private LocalUploadManifest recoverFinalizingManifest(String uploadKey, LocalUploadManifest pending) {
            if (pending.artifactVersionId() == null) {
                pending = withArtifactVersionId(pending, MediaArtifact.issueVersionId());
                saveManifest(pending);
            }
            LocalUploadManifest completed = asCompleted(pending);
            finishLocalFinalization(uploadKey, pending);
            return completed;
        }

        private void validateCompleted(LocalUploadManifest manifest) {
            if (manifest.artifactId() == null || manifest.artifactCreatedAt() == null
                    || manifest.artifactExpiresAt() == null) {
                throw new IllegalStateException("Completed local Media upload has no persisted artifact identity");
            }
            Path artifact = artifactPath(checkedUuid(manifest.artifactId()));
            validateRegularFileIfPresent(artifact);
            if (!Files.exists(artifact, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Completed local Media artifact bytes are missing");
            }
            validateBytes(artifact, manifest.expectedSizeBytes(), manifest.expectedSha256());
        }

        private MediaArtifact artifact(LocalUploadManifest manifest, Path artifactPath) {
            return new MediaArtifact(manifest.tenantId(), manifest.principalId(), manifest.artifactId(),
                    manifest.artifactVersionId(),
                    manifest.fileName(), manifest.contentType(), manifest.expectedSizeBytes(),
                    manifest.expectedSha256(), artifactPath.toUri().toString(), manifest.classification(),
                    Instant.ofEpochMilli(manifest.artifactCreatedAt()), Instant.ofEpochMilli(manifest.artifactExpiresAt()),
                    publicUploadMetadata(manifest.metadata()));
        }

        private void saveManifest(LocalUploadManifest manifest) {
            Path destination = manifestPath(checkedUuid(manifest.uploadId()));
            Path temporary = null;
            try {
                temporary = Files.createTempFile(metadataRoot, manifest.uploadId() + ".", ".tmp");
                manifestMapper.writeValue(temporary.toFile(), manifest);
                if (Files.isSymbolicLink(temporary) || !Files.isRegularFile(temporary, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Temporary local Media manifest is not a regular file");
                }
                replaceHook.beforeReplace(destination);
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                failedClosed.set(true);
                throw new IllegalStateException("Atomic local Media manifest replacement is not supported", unsupported);
            } catch (IOException failure) {
                failedClosed.set(true);
                throw unavailable("persist upload manifest", failure);
            } catch (RuntimeException failure) {
                failedClosed.set(true);
                throw failure;
            } finally {
                if (temporary != null) {
                    try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
                }
            }
        }

        private void validateBytes(Path path, long expectedSize, String expectedDigest) {
            if (size(path) != expectedSize || !sha256(path).equals(expectedDigest)) {
                throw new IllegalStateException("Local Media artifact bytes failed manifest integrity verification");
            }
        }

        private static long size(Path path) {
            try { return Files.size(path); }
            catch (IOException failure) { throw unavailable("inspect local Media bytes", failure); }
        }

        private static void validateRegularFileIfPresent(Path path) {
            if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(path)
                    || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
                throw new IllegalStateException("Local Media bytes must be a confined regular non-symlink file");
            }
        }

        private Path manifestPath(String id) { return safeResolve(metadataRoot, id + ".json"); }

        private static String checkedUuid(String id) {
            try {
                String parsed = UUID.fromString(id).toString();
                if (!parsed.equalsIgnoreCase(id)) throw new IllegalArgumentException("non-canonical UUID");
                return parsed;
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Local Media manifest contains an invalid opaque identity", failure);
            }
        }

        private static void requireManifestText(String value, String field) {
            if (value == null || value.isBlank()) throw new IllegalStateException("Local Media manifest is missing " + field);
        }

        private static String checkedWorkspaceId(String workspaceId) {
            if (workspaceId == null) return null;
            if (workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip()) || workspaceId.length() > 128
                    || workspaceId.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("workspaceId must be a bounded nonblank opaque identifier");
            }
            return workspaceId;
        }

        private static String idempotencyKey(String tenantId, String principalId, String key) {
            return tenantId.length() + ":" + tenantId + principalId.length() + ":" + principalId + key;
        }

        private record LocalUploadManifest(
                int manifestVersion, String tenantId, String principalId, String workspaceId, String uploadId,
                String requestFileName, String fileName, String contentType, long expectedSizeBytes,
                String expectedSha256, String classification, long retentionSeconds, int retentionNanos,
                long createdAt, long expiresAt, long bytesReceived, int nextChunkIndex,
                List<ChunkReceipt> chunkReceipts, String status,
                Map<String, Object> metadata, String idempotencyKey, String requestFingerprint,
                boolean deliveryPackage,
                String artifactId, String artifactVersionId, Long artifactCreatedAt, Long artifactExpiresAt) {
            UploadSession session() {
                return new UploadSession(uploadId, tenantId, principalId, fileName, contentType,
                        expectedSizeBytes, expectedSha256, classification,
                        Duration.ofSeconds(retentionSeconds, retentionNanos), Instant.ofEpochMilli(createdAt),
                        Instant.ofEpochMilli(expiresAt), bytesReceived, nextChunkIndex,
                        UploadStatus.valueOf(status), publicUploadMetadata(metadata));
            }
        }

        private record ChunkReceipt(int chunkIndex, long offset, int length, String sha256) { }

        private static void requireIdempotencyKey(String value) {
            if (value == null || value.isBlank() || value.length() > 255) {
                throw new IllegalArgumentException("Idempotency-Key must contain between 1 and 255 characters");
            }
        }
        private record UploadIdempotency(String uploadId, String fingerprint) { }
    }

    public static final class JobStore implements MediaJobStore {
        private final ConcurrentMap<String, ProcessingJob> jobs = new ConcurrentHashMap<>();
        private final Object jobSnapshotLock = new Object();
        private final String snapshotIssuer = UUID.randomUUID().toString();
        private long snapshotGeneration;
        private final ConcurrentMap<String, String> requests = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, String> submissionDigests = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, SttSubmissionSnapshot> sttSubmissionSnapshots = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, com.ghatana.media.runtime.MediaRuntimeContracts
                .MultimodalOperationSnapshot> multimodalSnapshots = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, JobLease> leases = new ConcurrentHashMap<>();
        private final boolean clearStateOnClose;
        private final java.time.Clock leaseClock;

        public JobStore() {
            this(true);
        }

        /**
         * Creates the local store with explicit close-state behavior for lifecycle tests.
         *
         * <p>The default clears the in-memory state. A restart test may retain the state to
         * model a durable store while still using the local implementation; it remains
         * non-durable and non-production-eligible.
         */
        JobStore(boolean clearStateOnClose) {
            this(clearStateOnClose, java.time.Clock.systemUTC());
        }

        /**
         * Creates a local store with an explicit lease clock for deterministic recovery tests.
         * The default remains the system clock; tests may advance it to model a worker lease
         * expiring after process loss without weakening live-lease protection.
         */
        JobStore(boolean clearStateOnClose, java.time.Clock leaseClock) {
            this.clearStateOnClose = clearStateOnClose;
            this.leaseClock = java.util.Objects.requireNonNull(leaseClock, "leaseClock");
        }

        @Override public String storeId() { return "local-job-store"; }
        @Override public ProcessingJob create(ProcessingJob job) {
            return create(job, job.requestFingerprint());
        }
        @Override public ProcessingJob create(
                ProcessingJob job, String submissionDigest, SttSubmissionSnapshot snapshot) {
            if (job.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT
                    && snapshot == null) {
                throw new IllegalArgumentException("Speech-to-text jobs require a retained request snapshot");
            }
            if (job.jobType() != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.SPEECH_TO_TEXT
                    && snapshot != null) {
                throw new IllegalArgumentException("STT request snapshot is only valid for speech-to-text jobs");
            }
            String requestKey = key(job.tenantId(), job.requestId());
            synchronized (requestKey.intern()) {
                ProcessingJob stored = create(job, submissionDigest);
                SttSubmissionSnapshot existing = sttSubmissionSnapshots.get(requestKey);
                if (existing != null && !existing.equals(snapshot)) {
                    throw new IllegalStateException("Media request ID was reused with a different STT request snapshot");
                }
                if (snapshot != null) sttSubmissionSnapshots.putIfAbsent(requestKey, snapshot);
                return stored;
            }
        }
        @Override public ProcessingJob create(
                ProcessingJob job, String submissionDigest,
                SttSubmissionSnapshot sttSnapshot,
                com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot mmSnapshot) {
            if (job.jobType() == com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL
                    && mmSnapshot == null) {
                throw new IllegalArgumentException(
                        "Multimodal jobs require a retained operation snapshot");
            }
            if (job.jobType() != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.MULTIMODAL
                    && mmSnapshot != null) {
                throw new IllegalArgumentException(
                        "Multimodal operation snapshot is only valid for multimodal jobs");
            }
            String requestKey = key(job.tenantId(), job.requestId());
            synchronized (requestKey.intern()) {
                ProcessingJob stored = create(job, submissionDigest, sttSnapshot);
                var existing = multimodalSnapshots.get(requestKey);
                if (existing != null && !existing.sameIntent(mmSnapshot)) {
                    throw new IllegalStateException(
                            "Media request ID was reused with a different multimodal operation spec");
                }
                if (mmSnapshot != null) multimodalSnapshots.putIfAbsent(requestKey, mmSnapshot);
                return stored;
            }
        }
        @Override public Optional<ProcessingJob> findByRequest(String tenantId, String requestId) {
            String jobId = requests.get(key(tenantId, requestId));
            return jobId == null ? Optional.empty() : find(tenantId, jobId);
        }
        @Override public Optional<com.ghatana.media.runtime.MediaRuntimeContracts
                .MultimodalOperationSnapshot> findMultimodalOperationSnapshot(
                String tenantId, String jobId) {
            return find(tenantId, jobId)
                    .map(job -> multimodalSnapshots.get(key(tenantId, job.requestId())));
        }
        @Override public ProcessingJob create(ProcessingJob job, String submissionDigest) {
            if (submissionDigest == null || !submissionDigest.isBlank()
                    && !submissionDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Media submission digest must be a lowercase SHA-256 value");
            }
            String requestKey = key(job.tenantId(), job.requestId());
            // Publish the request index and job as one operation. Without this lock, a concurrent
            // idempotent replay can observe the index between putIfAbsent and jobs.put and fail
            // spuriously with "request index is inconsistent".
            synchronized (requestKey.intern()) {
                String existingJobId = requests.get(requestKey);
                if (existingJobId != null) {
                    ProcessingJob existing = jobs.get(key(job.tenantId(), existingJobId));
                    if (existing == null) throw new IllegalStateException("Media request index is inconsistent");
                    verifyRequestIdentity(existing, job);
                    String storedDigest = submissionDigests.get(requestKey);
                    if (storedDigest != null && !storedDigest.equals(submissionDigest)) {
                        throw new IllegalStateException("Media request ID was reused for a different submission");
                    }
                    return existing;
                }
                String jobKey = key(job.tenantId(), job.jobId());
                synchronized (jobSnapshotLock) {
                    long nextGeneration = Math.incrementExact(snapshotGeneration);
                    if (jobs.putIfAbsent(jobKey, job) != null) {
                        throw new IllegalStateException("Media job already exists");
                    }
                    submissionDigests.put(requestKey, submissionDigest);
                    requests.put(requestKey, job.jobId());
                    snapshotGeneration = nextGeneration;
                }
                return job;
            }
        }
        @Override public ProcessingJob update(ProcessingJob expected, ProcessingJob updated) {
            if (!expected.jobId().equals(updated.jobId()) || !expected.tenantId().equals(updated.tenantId())
                    || !expected.expectedArtifactVersion().equals(updated.expectedArtifactVersion())
                    || !expected.requestFingerprint().equals(updated.requestFingerprint())
                    || !java.util.Objects.equals(
                            expected.canonicalTargetOperationRef(), updated.canonicalTargetOperationRef())
                    || !java.util.Objects.equals(
                            expected.canonicalTargetOperationVersion(), updated.canonicalTargetOperationVersion())
                    || updated.version() != expected.version() + 1) {
                throw new IllegalArgumentException("Media job identity/version is invalid");
            }
            // A terminal durable state is a recorded fact: it cannot regress or relabel through
            // an unconditional update. Leaving OUTCOME_UNKNOWN uses the evidence-bound paths.
            if (terminal(expected.status()) && expected.status() != updated.status()) {
                throw new IllegalStateException(
                        "Media terminal job state " + expected.status() + " cannot be rewritten to "
                                + updated.status() + " through an unconditional update");
            }
            synchronized (jobSnapshotLock) {
                long nextGeneration = Math.incrementExact(snapshotGeneration);
                if (!jobs.replace(key(expected.tenantId(), expected.jobId()), expected, updated)) {
                    throw new com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException(
                            "Media job version changed concurrently");
                }
                snapshotGeneration = nextGeneration;
            }
            return updated;
        }
        @Override public ProcessingJob update(JobLease lease, ProcessingJob expected, ProcessingJob updated) {
            if (lease == null || !lease.tenantId().equals(expected.tenantId())
                    || !lease.jobId().equals(expected.jobId())) {
                throw new IllegalArgumentException("Media job lease identity is invalid");
            }
            String jobKey = key(expected.tenantId(), expected.jobId());
            synchronized (jobKey.intern()) {
                if (!leaseValid(lease)) throw new IllegalStateException("Media job lease fence is stale");
                return update(expected, updated);
            }
        }
        @Override public ProcessingJob commitFinalOutcome(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
                ProcessingContext.MonotonicDeadline jobDeadline) {
            synchronized (key(expected.tenantId(), expected.jobId()).intern()) {
                requireBeforeDeadline(jobDeadline);
                throw new UnsupportedOperationException(
                        "local job store cannot atomically persist attempt finality and lifecycle outbox");
            }
        }
        @Override public ProcessingJob commitFinalOutcomeWithTranscript(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
                com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore transcriptStore,
                com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
                String transcriptVersionRef, ProcessingContext.MonotonicDeadline jobDeadline) {
            synchronized (key(expected.tenantId(), expected.jobId()).intern()) {
                requireBeforeDeadline(jobDeadline);
                throw new UnsupportedOperationException(
                        "local job store cannot atomically persist STT, transcript, and lifecycle outboxes");
            }
        }
        private static void requireBeforeDeadline(ProcessingContext.MonotonicDeadline jobDeadline) {
            if (jobDeadline == null) throw new IllegalArgumentException("job deadline is required");
            if (jobDeadline.expired()) {
                throw new MediaJobFinalizationDeadlineExceededException(
                        "Media job processing deadline elapsed before finalization");
            }
        }
        private static boolean terminal(JobStatus status) {
            return status == JobStatus.COMPLETED || status == JobStatus.FAILED
                    || status == JobStatus.CANCELLED || status == JobStatus.OUTCOME_UNKNOWN;
        }
        @Override public Optional<ProcessingJob> find(String tenantId, String jobId) {
            return Optional.ofNullable(jobs.get(key(tenantId, jobId)));
        }
        @Override public List<ProcessingJob> list(String tenantId, int limit) {
            return jobs.values().stream().filter(job -> job.tenantId().equals(tenantId))
                    .sorted(Comparator.comparing(ProcessingJob::createdAt).reversed())
                    .limit(Math.max(1, Math.min(limit, 1_000))).toList();
        }
        @Override public JobListSnapshot listSnapshot(String tenantId, String principalId, int limit) {
            if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()
                    || limit < 1 || limit > 1_000) {
                throw new IllegalArgumentException("Job-list tenant, principal, and bounded limit are required");
            }
            synchronized (jobSnapshotLock) {
                Instant observedAt = Instant.now();
                List<ProcessingJob> scopedJobs = jobs.values().stream()
                        .filter(job -> job.tenantId().equals(tenantId)
                                && job.principalId().equals(principalId))
                        .sorted(Comparator.comparing(ProcessingJob::createdAt).reversed()
                                .thenComparing(ProcessingJob::jobId))
                        .limit(limit)
                        .toList();
                String readVersion;
                try {
                    String identity = "media-job-list-v1\u0000" + snapshotIssuer + "\u0000"
                            + snapshotGeneration + "\u0000" + tenantId + "\u0000" + principalId
                            + "\u0000" + limit;
                    readVersion = HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
                } catch (java.security.NoSuchAlgorithmException impossible) {
                    return JobListSnapshot.unknown();
                }
                return new JobListSnapshot(scopedJobs, readVersion, observedAt);
            }
        }
        @Override public JobLease claim(ProcessingJob expected, String ownerId, Instant expiresAt) {
            String key = key(expected.tenantId(), expected.jobId());
            synchronized (key.intern()) {
                ProcessingJob current = jobs.get(key);
                if (current == null || current.version() != expected.version()
                        || current.status() == JobStatus.OUTCOME_UNKNOWN
                        || Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED)
                        .contains(current.status())) {
                    throw new IllegalStateException("Media job cannot be leased from stale state");
                }
                JobLease previous = leases.get(key);
                if (previous != null && previous.expiresAt().isAfter(Instant.now())
                        && !previous.ownerId().equals(ownerId)) {
                    throw new IllegalStateException("Media job is leased by another worker");
                }
                JobLease lease = new JobLease(expected.tenantId(), expected.jobId(), ownerId,
                        previous == null ? 1L : previous.fencingToken() + 1L, expiresAt);
                leases.put(key, lease);
                return lease;
            }
        }
        @Override public boolean leaseValid(JobLease lease) {
            if (lease == null || !lease.equals(leases.get(key(lease.tenantId(), lease.jobId())))
                    || !lease.expiresAt().isAfter(Instant.now())) {
                return false;
            }
            ProcessingJob current = jobs.get(key(lease.tenantId(), lease.jobId()));
            return current != null && current.status() != JobStatus.OUTCOME_UNKNOWN
                    && !Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED)
                    .contains(current.status());
        }
        @Override public void release(JobLease lease) {
            if (lease != null) {
                String jobKey = key(lease.tenantId(), lease.jobId());
                synchronized (jobKey.intern()) {
                    leases.remove(jobKey, lease);
                }
            }
        }
        @Override public List<ProcessingJob> recoverable(int limit) {
            return jobs.values().stream()
                    .filter(job -> job.status() == JobStatus.ACCEPTED || job.status() == JobStatus.RUNNING)
                    .sorted(Comparator.comparing(ProcessingJob::createdAt))
                    .limit(Math.max(1, Math.min(limit, 1_000)))
                    .toList();
        }
        @Override public List<ProcessingJob> recoverableAfter(int limit, RecoveryCursor cursor) {
            Instant now = Instant.now(leaseClock);
            return jobs.values().stream()
                    .filter(job -> job.status() == JobStatus.ACCEPTED || job.status() == JobStatus.RUNNING)
                    // Match the durable store contract: a live lease proves another
                    // worker still owns this job, so startup reconciliation must not
                    // turn its in-flight outcome into UNKNOWN.
                    .filter(job -> {
                        JobLease lease = leases.get(key(job.tenantId(), job.jobId()));
                        return lease == null || !lease.expiresAt().isAfter(now);
                    })
                    .filter(job -> cursor == null || job.createdAt().isAfter(cursor.createdAt())
                            || (job.createdAt().equals(cursor.createdAt())
                            && job.tenantId().compareTo(cursor.tenantId()) > 0)
                            || (job.createdAt().equals(cursor.createdAt())
                            && job.tenantId().equals(cursor.tenantId())
                            && job.jobId().compareTo(cursor.jobId()) > 0))
                    .sorted(Comparator.comparing(ProcessingJob::createdAt)
                            .thenComparing(ProcessingJob::tenantId).thenComparing(ProcessingJob::jobId))
                    .limit(Math.max(1, Math.min(limit, 1_000)))
                    .toList();
        }
        @Override public long countByStatus(JobStatus status) {
            return jobs.values().stream().filter(job -> job.status() == status).count();
        }
        @Override public long countOverdueLeases(java.time.Instant now) {
            return leases.entrySet().stream()
                    .filter(entry -> !entry.getValue().expiresAt().isAfter(now))
                    .filter(entry -> {
                        ProcessingJob job = jobs.get(entry.getKey());
                        return job != null && job.status() == JobStatus.RUNNING;
                    })
                    .count();
        }
        @Override public boolean durable() { return false; }
        @Override public boolean productionEligible() { return false; }
        @Override public boolean ready() { return true; }
        @Override public void close() {
            if (clearStateOnClose) {
                synchronized (jobSnapshotLock) {
                    snapshotGeneration = Math.incrementExact(snapshotGeneration);
                    jobs.clear();
                }
                requests.clear();
                submissionDigests.clear();
                sttSubmissionSnapshots.clear();
                multimodalSnapshots.clear();
                leases.clear();
            }
        }

        private static void verifyRequestIdentity(ProcessingJob existing, ProcessingJob requested) {
            if (existing.requestFingerprint().isBlank() || requested.requestFingerprint().isBlank()) {
                throw new IllegalStateException(
                        "Media request has no semantic fingerprint; replay safety cannot be established");
            }
            if (!existing.principalId().equals(requested.principalId())
                    || !existing.artifactId().equals(requested.artifactId())
                    || existing.jobType() != requested.jobType()
                    || !java.util.Objects.equals(
                            existing.canonicalTargetOperationRef(), requested.canonicalTargetOperationRef())
                    || !java.util.Objects.equals(
                            existing.canonicalTargetOperationVersion(), requested.canonicalTargetOperationVersion())
                    || !existing.requestFingerprint().equals(requested.requestFingerprint())) {
                throw new IllegalStateException("Media request ID was reused for a different submission");
            }
        }
    }

    public static final class StreamStore implements MediaStreamSessionStore {
        private final ConcurrentMap<String, StoredStream> sessions = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, String> workspaceIds = new ConcurrentHashMap<>();
        private final Map<String, Long> providerCloseReservations = new ConcurrentHashMap<>();
        @Override public String storeId() { return "local-stream-store"; }
        @Override public boolean supportsSourcePresentationTimeCheckpoint() { return true; }
        @Override public boolean supportsPerFrameModalityCheckpoint() { return true; }
        int sessionCount() { return sessions.size(); }
        @Override public StreamSession create(StreamSession session, String tokenHash) {
            java.util.Objects.requireNonNull(session, "session");
            if (session.finality() != StreamFinality.NONE || session.inFlightSequence() != null
                    || session.inFlightFrameModality() != null || session.lastFrameModality() != null) {
                throw new IllegalArgumentException("New Media stream sessions cannot contain provider outcome state");
            }
            if (session.sourceVersion() != null) {
                throw new IllegalArgumentException("New Media stream sessions cannot contain a source checkpoint");
            }
            if (session.sourcePresentationTime() != null) {
                throw new IllegalArgumentException("New Media stream sessions cannot contain source presentation time");
            }
            if (session.leaseExpiresAt() == null) {
                throw new IllegalArgumentException("New Media stream sessions require a connection lease");
            }
            session = new StreamSession(session.tenantId(), session.sessionId(), session.principalId(),
                    session.streamKind(), session.providerId(), session.state(), session.lastSequence(),
                    session.bufferedBytes(), session.maximumBufferedBytes(), session.reconnectCount(),
                    session.leaseExpiresAt(), session.createdAt(), session.updatedAt(), session.closedAt(),
                    session.metadata(), session.version(), tokenHash, session.acknowledgementRevision(),
                    session.finality(), session.inFlightSequence(), session.inFlightAttemptId(), null, null,
                    null, session.clockDomainRef(), session.sourceRef(), session.sequenceStart(), null, null);
            if (sessions.putIfAbsent(key(session.tenantId(), session.sessionId()),
                    new StoredStream(session, tokenHash, "", null)) != null) {
                throw new IllegalStateException("Media stream session already exists");
            }
            return session;
        }
        @Override public StreamSession createWithLifecycleIntent(
                StreamSession session, String tokenHash, MediaLifecycleEventIntent event, String workspaceId) {
            if (event != null) {
                throw new UnsupportedOperationException(
                        "The local stream store does not atomically persist lifecycle events");
            }
            StreamSession created = create(session, tokenHash);
            if (workspaceId != null && workspaceIds.putIfAbsent(
                    key(session.tenantId(), session.sessionId()), workspaceId) != null) {
                sessions.remove(key(session.tenantId(), session.sessionId()));
                throw new IllegalStateException("Media stream workspace attribution already exists");
            }
            return created;
        }
        @Override public Optional<String> lifecycleWorkspaceId(String tenantId, String sessionId) {
            return Optional.ofNullable(workspaceIds.get(key(tenantId, sessionId)));
        }
        @Override public Optional<StreamSession> find(String tenantId, String sessionId) {
            return Optional.ofNullable(sessions.get(key(tenantId, sessionId))).map(StoredStream::session);
        }
        @Override public StreamSession connect(StreamSession expected, String tokenHash, Instant leaseExpiresAt) {
            requireToken(expected, tokenHash);
            if (expected.inFlightSequence() != null) {
                markFrameOutcomeUnknown(expected);
                throw new IllegalStateException(
                        "Media stream provider outcome is unknown; frame replay is blocked");
            }
            if (expected.state() != StreamState.OPEN
                    && expected.state() != StreamState.CONNECTED
                    && expected.state() != StreamState.DEGRADED) {
                throw new IllegalStateException("Media stream state cannot connect: " + expected.state());
            }
            Instant now = Instant.now();
            if (expected.leaseExpiresAt() == null || !expected.leaseExpiresAt().isAfter(now)) {
                throw new IllegalStateException("Media stream connection lease is absent or expired");
            }
            if (leaseExpiresAt == null || !leaseExpiresAt.isAfter(now)) {
                throw new IllegalArgumentException("Media stream lease must expire in the future");
            }
            StreamSession updated = copy(expected, StreamState.CONNECTED, expected.lastSequence(),
                    expected.bufferedBytes(), expected.reconnectCount() + 1, leaseExpiresAt,
                    expected.version() + 1, null, "");
            replace(expected, updated, tokenHash);
            return updated;
        }
        @Override public StreamSession renewLease(
                StreamSession expected, String tokenHash, long sequenceStart, Instant leaseExpiresAt) {
            java.util.Objects.requireNonNull(expected, "expected");
            java.util.Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
            requireToken(expected, tokenHash);
            Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            Instant persistedLeaseExpiry;
            try {
                persistedLeaseExpiry = Instant.ofEpochMilli(leaseExpiresAt.toEpochMilli());
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException(
                        "leaseExpiresAt is outside the supported epoch-millisecond range", overflow);
            }
            validateLeaseRenewal(expected, sequenceStart, persistedLeaseExpiry, now);
            StreamSession updated = new StreamSession(expected.tenantId(), expected.sessionId(),
                    expected.principalId(), expected.streamKind(), expected.providerId(), expected.state(),
                    expected.lastSequence(), expected.bufferedBytes(), expected.maximumBufferedBytes(),
                    expected.reconnectCount(), persistedLeaseExpiry, expected.createdAt(), now,
                    expected.closedAt(), expected.metadata(), expected.version() + 1,
                    expected.sequenceTokenHash(), expected.acknowledgementRevision(), expected.finality(),
                    expected.inFlightSequence(), expected.inFlightAttemptId(),
                    expected.sourceVersion(), expected.sourceCursor(), expected.sourcePresentationTime(),
                    expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                    expected.inFlightFrameModality(), expected.lastFrameModality());
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            replace(expected, updated, current == null ? "" : current.tokenHash());
            return updated;
        }
        private static void validateLeaseRenewal(
                StreamSession current, long sequenceStart, Instant leaseExpiresAt, Instant now) {
            if (current.state() != StreamState.CONNECTED && current.state() != StreamState.DEGRADED) {
                throw new IllegalStateException("Only a connected Media stream lease can be renewed");
            }
            if (current.leaseExpiresAt() == null || !current.leaseExpiresAt().isAfter(now)) {
                throw new IllegalStateException("Expired Media stream lease cannot be renewed");
            }
            if (current.finality() != StreamFinality.NONE || current.inFlightSequence() != null) {
                throw new IllegalStateException("Media stream with terminal or unresolved frame state cannot renew");
            }
            if (current.lastSequence() == Long.MAX_VALUE || sequenceStart != current.lastSequence() + 1) {
                throw new IllegalArgumentException("Media stream renewal sequence must be the exact next sequence");
            }
            if (!leaseExpiresAt.isAfter(current.leaseExpiresAt())) {
                throw new IllegalArgumentException("Renewed Media stream lease must extend the current expiry");
            }
            try {
                if (!leaseExpiresAt.isAfter(now)
                        || java.time.Duration.between(now, leaseExpiresAt)
                                .compareTo(java.time.Duration.ofHours(1)) > 0
                        || leaseExpiresAt.isAfter(current.createdAt().plus(java.time.Duration.ofHours(24)))) {
                    throw new IllegalArgumentException("Renewed Media stream lease exceeds its bounded horizon");
                }
            } catch (java.time.DateTimeException | ArithmeticException overflow) {
                throw new IllegalArgumentException("Renewed Media stream lease exceeds its bounded horizon", overflow);
            }
        }
        @Override public StreamSession beginFrame(StreamSession expected, long sequence, String attemptId) {
            return beginFrame(expected, sequence, attemptId, null);
        }
        @Override public StreamSession beginFrame(
                StreamSession expected, long sequence, String attemptId, StreamFrameModality modality) {
            if (expected.state() != StreamState.CONNECTED && expected.state() != StreamState.DEGRADED) {
                throw new IllegalStateException("Media stream must be connected before reserving a frame");
            }
            if (expected.leaseExpiresAt() == null || !expected.leaseExpiresAt().isAfter(Instant.now())) {
                throw new IllegalStateException("Media stream lease is absent or expired");
            }
            if (expected.finality() != StreamFinality.NONE) {
                throw new IllegalStateException("Media stream finality is already terminal");
            }
            if (expected.inFlightSequence() != null) {
                throw new IllegalStateException("Media stream already has an unresolved provider attempt");
            }
            if (expected.lastSequence() == Long.MAX_VALUE || sequence < 0
                    || sequence != expected.lastSequence() + 1) {
                throw new IllegalArgumentException("Media stream frame sequence is not contiguous");
            }
            if (modality != null && expected.streamKind() != StreamKind.MULTIMODAL) {
                throw new IllegalArgumentException("Per-frame modality is only valid for MULTIMODAL streams");
            }
            if (expected.streamKind() == StreamKind.MULTIMODAL
                    && (expected.sourceRef() != null || expected.sourceVersion() != null)
                    && modality == null) {
                throw new IllegalArgumentException(
                        "Source-bound MULTIMODAL frame reservation requires its modality");
            }
            String boundedAttemptId = requireAttemptId(attemptId);
            StreamSession updated = new StreamSession(expected.tenantId(), expected.sessionId(),
                    expected.principalId(), expected.streamKind(), expected.providerId(), expected.state(),
                    expected.lastSequence(), expected.bufferedBytes(), expected.maximumBufferedBytes(),
                    expected.reconnectCount(), expected.leaseExpiresAt(), expected.createdAt(), Instant.now(),
                    expected.closedAt(), expected.metadata(), expected.version() + 1,
                    expected.sequenceTokenHash(), expected.acknowledgementRevision(), expected.finality(),
                    sequence, boundedAttemptId, expected.sourceVersion(), expected.sourceCursor(),
                    expected.sourcePresentationTime(), expected.clockDomainRef(), expected.sourceRef(),
                    expected.sequenceStart(), modality, expected.lastFrameModality());
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            replace(expected, updated, current == null ? "" : current.tokenHash());
            return updated;
        }
        @Override public StreamSession recordFrame(StreamSession expected, long sequence, long buffered, boolean end) {
            return recordFrame(expected, sequence, buffered, end, null, null);
        }
        @Override public StreamSession recordFrame(
                StreamSession expected, long sequence, long buffered, boolean end,
                String sourceVersion, Long sourceCursor) {
            return recordFrame(expected, sequence, buffered, end, sourceVersion, sourceCursor, null);
        }
        @Override public StreamSession recordFrame(
                StreamSession expected, long sequence, long buffered, boolean end,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime) {
            return recordFrame(expected, sequence, buffered, end, sourceVersion, sourceCursor,
                    sourcePresentationTime, null);
        }
        @Override public StreamSession recordFrame(
                StreamSession expected, long sequence, long buffered, boolean end,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
                StreamFrameModality modality) {
            return commitFrame(expected, sequence, buffered, end, sourceVersion, sourceCursor,
                    sourcePresentationTime, modality, null);
        }

        @Override public StreamSession recordCaptureFrame(StreamSession expected, long sequence, long buffered,
                String sourceVersion, long sourceCursor, SourcePresentationTime pts, StreamFrameModality modality,
                String fingerprint, Runnable revalidateAuthority) {
            if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid source capture fingerprint");
            }
            revalidateAuthority.run();
            return commitFrame(expected, sequence, buffered, false, sourceVersion, sourceCursor, pts, modality, fingerprint);
        }

        @Override public boolean matchesCaptureHistory(StreamSession session,
                java.util.function.LongFunction<com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof> source) {
            var current = sessions.get(key(session.tenantId(), session.sessionId()));
            if (current == null || !session.equals(current.session()) || current.prefix().isEmpty()
                    || session.sourceCursor() == null || session.inFlightSequence() != null) return false;
            String prefix = "";
            for (long sequence = session.sequenceStart(); sequence <= session.lastSequence(); sequence++) {
                var proof = source.apply(sequence);
                if (proof == null || sequence == session.lastSequence()
                        && !java.util.Objects.equals(session.sourcePresentationTime(), proof.presentationTime())) return false;
                prefix = MediaDevProjectRenderRuntime.sha256Hex(prefix + proof.fingerprint());
            }
            return prefix.equals(current.prefix());
        }

        @Override public java.util.Optional<MediaRuntimeContracts.StreamTerminalFrameReceipt> readTerminalFrameReceipt(
                StreamSession expected, long sequence) {
            var current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            if (current == null || !current.session().equals(expected) || current.terminal() == null
                    || current.terminal().sequence() != sequence || !current.terminal().matches(expected)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(current.terminal());
        }

        private StreamSession commitFrame(StreamSession expected, long sequence, long buffered, boolean end,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
                StreamFrameModality modality, String fingerprint) {
            if (expected.state() != StreamState.CONNECTED && expected.state() != StreamState.DEGRADED) {
                throw new IllegalStateException("Media stream must be connected before accepting frames");
            }
            if (expected.leaseExpiresAt() == null || !expected.leaseExpiresAt().isAfter(Instant.now())) {
                throw new IllegalStateException("Media stream lease is absent or expired");
            }
            if (expected.lastSequence() == Long.MAX_VALUE || sequence < 0
                    || sequence != expected.lastSequence() + 1) {
                throw new IllegalArgumentException("Stream frame sequence is not contiguous");
            }
            if (!java.util.Objects.equals(expected.inFlightSequence(), sequence)
                    || expected.inFlightAttemptId().isBlank()) {
                throw new IllegalStateException("Media stream frame has no durable provider reservation");
            }
            if (expected.inFlightFrameModality() != modality) {
                throw new IllegalStateException("Media stream modality does not match its durable reservation");
            }
            if (buffered < 0 || buffered > expected.maximumBufferedBytes()) {
                throw new IllegalStateException("Stream buffer limit exceeded");
            }
            String committedSourceVersion = expected.sourceVersion();
            Long committedSourceCursor = expected.sourceCursor();
            SourcePresentationTime committedPresentationTime = expected.sourcePresentationTime();
            boolean videoFrame = expected.streamKind() == StreamKind.VIDEO
                    || expected.streamKind() == StreamKind.MULTIMODAL
                            && modality == StreamFrameModality.VIDEO;
            boolean audioFrame = expected.streamKind() == StreamKind.AUDIO
                    || expected.streamKind() == StreamKind.MULTIMODAL
                            && modality == StreamFrameModality.AUDIO;
            if (modality != null && expected.streamKind() != StreamKind.MULTIMODAL) {
                throw new IllegalArgumentException("Per-frame modality is only valid for MULTIMODAL streams");
            }
            if (expected.streamKind() == StreamKind.MULTIMODAL
                    && (expected.sourceRef() != null || expected.sourceVersion() != null
                            || sourceVersion != null)
                    && modality == null) {
                throw new IllegalArgumentException(
                        "Source-bound MULTIMODAL frame acknowledgement requires its modality");
            }
            if (end) {
                if (sourceVersion != null || sourceCursor != null || sourcePresentationTime != null) {
                    throw new IllegalArgumentException("Media stream EOS cannot advance a source checkpoint");
                }
            } else {
                if (videoFrame) {
                    if ((sourceVersion != null) != (sourcePresentationTime != null)) {
                        throw new IllegalArgumentException(
                                "Source-bound VIDEO frame requires one source presentation-time observation");
                    }
                    if (sourceVersion != null && expected.clockDomainRef() == null) {
                        throw new IllegalArgumentException(
                                "Source-bound VIDEO frame requires a clockDomainRef bound to its session");
                    }
                    if (sourcePresentationTime != null
                            && sourcePresentationTime.status() == SourcePresentationTimeStatus.KNOWN
                            && !expected.clockDomainRef().equals(sourcePresentationTime.clockId())) {
                        throw new IllegalArgumentException(
                                "Source presentation-time clockId does not match the session clockDomainRef");
                    }
                } else if (sourcePresentationTime != null) {
                    throw new IllegalArgumentException("AUDIO stream frames do not carry source presentation time");
                }
                if (sourcePresentationTime != null && (sourceVersion == null || !videoFrame)) {
                    throw new IllegalArgumentException(
                            "Source presentation time requires a source-bound VIDEO frame");
                }
            }
            if (!end && (sourceVersion != null || sourceCursor != null)) {
                if (sourceVersion == null || sourceCursor == null || sourceCursor < 0
                        || sourceCursor == Long.MAX_VALUE || sourceVersion.isBlank()
                        || sourceVersion.codePointCount(0, sourceVersion.length()) > 384) {
                    throw new IllegalArgumentException("Media stream source checkpoint is invalid");
                }
                if (expected.sourceVersion() == null) {
                    if (expected.lastSequence() != expected.sequenceStart() - 1) {
                        throw new IllegalStateException("Media stream cannot begin source binding after unbound frames");
                    }
                } else if (!expected.sourceVersion().equals(sourceVersion)
                        || expected.sourceCursor() == Long.MAX_VALUE - 1
                        || sourceCursor != expected.sourceCursor() + 1) {
                    throw new IllegalStateException("Media stream source checkpoint is not the exact next position");
                }
                committedSourceVersion = sourceVersion;
                committedSourceCursor = sourceCursor;
                committedPresentationTime = sourcePresentationTime;
            } else if (expected.sourceVersion() != null && !end) {
                throw new IllegalStateException("Source-bound Media stream frame requires its next source position");
            }
            if (audioFrame) committedPresentationTime = null;
            Instant now = Instant.now();
            StreamSession updated = new StreamSession(expected.tenantId(), expected.sessionId(),
                    expected.principalId(), expected.streamKind(), expected.providerId(),
                    end ? StreamState.DRAINING : expected.state(), sequence, buffered,
                    expected.maximumBufferedBytes(), expected.reconnectCount(), expected.leaseExpiresAt(),
                    expected.createdAt(), now, expected.closedAt(), expected.metadata(), expected.version() + 1,
                    expected.sequenceTokenHash(), expected.acknowledgementRevision() + 1, expected.finality(),
                    null, "", committedSourceVersion, committedSourceCursor, committedPresentationTime,
                    expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(), null, modality);
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            replace(expected, updated, current == null ? "" : current.tokenHash(), fingerprint);
            return updated;
        }
        @Override public StreamSession markFrameOutcomeUnknown(StreamSession expected) {
            if (expected.inFlightSequence() == null || expected.inFlightAttemptId().isBlank()) {
                throw new IllegalStateException("Media stream has no unresolved provider attempt");
            }
            if (expected.finality() != StreamFinality.NONE) {
                throw new IllegalStateException("Media stream finality cannot be upgraded or rewritten");
            }
            Instant now = Instant.now();
            StreamSession updated = new StreamSession(expected.tenantId(), expected.sessionId(),
                    expected.principalId(), expected.streamKind(), expected.providerId(), StreamState.FAILED,
                    expected.lastSequence(), expected.bufferedBytes(), expected.maximumBufferedBytes(),
                    expected.reconnectCount(), expected.leaseExpiresAt(), expected.createdAt(), now, now,
                    expected.metadata(), expected.version() + 1, expected.sequenceTokenHash(),
                    expected.acknowledgementRevision() + 1, StreamFinality.UNKNOWN,
                    expected.inFlightSequence(), expected.inFlightAttemptId(),
                    expected.sourceVersion(), expected.sourceCursor(), expected.sourcePresentationTime(),
                    expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                    expected.inFlightFrameModality(), expected.lastFrameModality());
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            replace(expected, updated, current == null ? "" : current.tokenHash());
            return updated;
        }
        @Override public StreamSession transition(StreamSession expected, StreamState target) {
            if (!allowed(expected.state(), target)) {
                throw new IllegalStateException(
                        "Invalid Media stream transition " + expected.state() + " -> " + target);
            }
            StreamSession updated = copy(expected, target, expected.lastSequence(), expected.bufferedBytes(),
                    expected.reconnectCount(), expected.leaseExpiresAt(), expected.version() + 1,
                    expected.inFlightSequence(), expected.inFlightAttemptId());
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            replace(expected, updated, current == null ? "" : current.tokenHash());
            return updated;
        }
        @Override public boolean tokenMatches(String tenantId, String sessionId, String tokenHash) {
            StoredStream value = sessions.get(key(tenantId, sessionId));
            if (tokenHash == null || tokenHash.isBlank()) return false;
            return value != null && MessageDigest.isEqual(
                    value.tokenHash().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    tokenHash.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        @Override public boolean reserveProviderClose(StreamSession expected) {
            StoredStream current = sessions.get(key(expected.tenantId(), expected.sessionId()));
            if (current == null || !current.session().equals(expected)) {
                throw new IllegalStateException("Media stream session version or ownership changed");
            }
            boolean terminalUnknownCleanup = expected.state() == StreamState.FAILED
                    && expected.finality() == StreamFinality.UNKNOWN;
            if (!allowed(expected.state(), StreamState.CLOSED) && !terminalUnknownCleanup) return false;
            return providerCloseReservations.putIfAbsent(key(expected.tenantId(), expected.sessionId()), expected.version()) == null;
        }
        @Override public boolean supportsAcknowledgedStreamClose() { return true; }
        @Override public StreamSession closeAcknowledged(StreamSession expected,
                MediaRuntimeContracts.StreamCloseAcknowledgement acknowledgement) {
            String id = key(expected.tenantId(), expected.sessionId());
            if (!acknowledgement.matches(expected) || !allowed(expected.state(), StreamState.CLOSED)
                    || !java.util.Objects.equals(providerCloseReservations.get(id), expected.version())) {
                throw new IllegalStateException("Media stream close acknowledgment does not match its reservation");
            }
            var closed = copy(expected, StreamState.CLOSED, expected.lastSequence(), expected.bufferedBytes(),
                    expected.reconnectCount(), expected.leaseExpiresAt(), expected.version() + 1, null, "");
            var acknowledged = new StreamSession(closed.tenantId(), closed.sessionId(), closed.principalId(),
                    closed.streamKind(), closed.providerId(), closed.state(), closed.lastSequence(), closed.bufferedBytes(),
                    closed.maximumBufferedBytes(), closed.reconnectCount(), closed.leaseExpiresAt(), closed.createdAt(),
                    closed.updatedAt(), closed.closedAt(), closed.metadata(), closed.version(), closed.sequenceTokenHash(),
                    closed.acknowledgementRevision(), StreamFinality.FINAL_ACKNOWLEDGED, null, "", closed.sourceVersion(),
                    closed.sourceCursor(), closed.sourcePresentationTime(), closed.clockDomainRef(), closed.sourceRef(),
                    closed.sequenceStart(), null, closed.lastFrameModality());
            var current = sessions.get(id);
            replace(expected, acknowledged, current == null ? "" : current.tokenHash());
            return acknowledged;
        }
        @Override public boolean durable() { return false; }
        @Override public boolean productionEligible() { return false; }
        @Override public boolean ready() { return true; }
        @Override public void close() {
            sessions.clear();
            workspaceIds.clear();
            providerCloseReservations.clear();
        }

        private void requireToken(StreamSession session, String tokenHash) {
            if (!tokenMatches(session.tenantId(), session.sessionId(), tokenHash)) {
                throw new SecurityException("Invalid media stream connection token");
            }
        }
        private void replace(StreamSession expected, StreamSession updated, String tokenHash) {
            replace(expected, updated, tokenHash, null);
        }

        private void replace(StreamSession expected, StreamSession updated, String tokenHash, String fingerprint) {
            if (!java.util.Objects.equals(expected.sourceRef(), updated.sourceRef())
                    || expected.sequenceStart() != updated.sequenceStart()) {
                throw new IllegalArgumentException("Media stream source binding is immutable");
            }
            String id = key(expected.tenantId(), expected.sessionId());
            var old = sessions.get(id);
            if (old == null || !old.session().equals(expected) || !old.tokenHash().equals(tokenHash)) {
                throw new IllegalStateException("Media stream session version changed concurrently");
            }
            // Keep the in-memory DEV store bounded. The digest advances only with the same session CAS.
            String prefix = fingerprint == null ? old.prefix()
                    : MediaDevProjectRenderRuntime.sha256Hex(old.prefix() + fingerprint);
            var terminal = old.terminal();
            if (expected.inFlightSequence() != null && expected.finality() == StreamFinality.NONE) {
                var outcome = updated.finality() == StreamFinality.UNKNOWN
                        ? MediaRuntimeContracts.StreamTerminalFrameOutcome.UNKNOWN
                        : updated.state() == StreamState.DRAINING && updated.lastSequence() == expected.inFlightSequence()
                                ? MediaRuntimeContracts.StreamTerminalFrameOutcome.EOS_ACKNOWLEDGED : null;
                if (outcome != null) terminal = new MediaRuntimeContracts.StreamTerminalFrameReceipt(
                        expected.inFlightSequence(), expected.inFlightAttemptId(), outcome,
                        updated.version(), updated.acknowledgementRevision());
            }
            if (!sessions.replace(id, old, new StoredStream(updated, tokenHash, prefix, terminal))) {
                throw new IllegalStateException("Media stream session version changed concurrently");
            }
        }
        private static StreamSession copy(StreamSession value, StreamState state, long sequence, long buffered,
                                           int reconnects, Instant lease, long version,
                                           Long inFlightSequence, String inFlightAttemptId) {
            Instant now = Instant.now();
            return new StreamSession(value.tenantId(), value.sessionId(), value.principalId(), value.streamKind(),
                    value.providerId(), state, sequence, buffered, value.maximumBufferedBytes(), reconnects,
                    lease, value.createdAt(), now,
                    state == StreamState.CLOSED || state == StreamState.FAILED ? now : value.closedAt(),
                    value.metadata(), version, value.sequenceTokenHash(), value.acknowledgementRevision() + 1,
                    (state == StreamState.CLOSED || state == StreamState.FAILED)
                            && (value.finality() == StreamFinality.NONE || value.inFlightSequence() != null)
                            ? StreamFinality.UNKNOWN : value.finality(), inFlightSequence, inFlightAttemptId,
                    value.sourceVersion(), value.sourceCursor(), value.sourcePresentationTime(),
                    value.clockDomainRef(), value.sourceRef(), value.sequenceStart(),
                    value.inFlightFrameModality(), value.lastFrameModality());
        }
        private static String requireAttemptId(String value) {
            if (value == null || value.isBlank() || value.length() > 128
                    || value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Media stream attempt ID must be bounded and nonblank");
            }
            return value;
        }
        private static boolean allowed(StreamState from, StreamState to) {
            return switch (from) {
                case OPEN -> to == StreamState.CONNECTED || to == StreamState.CLOSED || to == StreamState.FAILED;
                case CONNECTED -> to == StreamState.DEGRADED || to == StreamState.DRAINING
                        || to == StreamState.CLOSED || to == StreamState.FAILED;
                case DEGRADED -> to == StreamState.CONNECTED || to == StreamState.DRAINING
                        || to == StreamState.CLOSED || to == StreamState.FAILED;
                case DRAINING -> to == StreamState.CLOSED || to == StreamState.FAILED;
                case CLOSED, FAILED -> false;
            };
        }
        private record StoredStream(StreamSession session, String tokenHash, String prefix,
                MediaRuntimeContracts.StreamTerminalFrameReceipt terminal) { }
    }

    public static final class DiagnosticProcessor implements MediaProcessingProvider {
        @Override public String providerId() { return "local-diagnostic"; }
        @Override public String providerVersion() { return "local-diagnostic-v1"; }
        @Override public String modelVersion(JobType modality) { return "deterministic-diagnostic-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.values()); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return Integer.MAX_VALUE; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            context.cancellation().throwIfCancelled();
            return CompletableFuture.completedFuture(diagnosticResult(context));
        }
        /**
         * The diagnostic transform is deterministic and local, so a typed attempt can be
         * answered with a proven receipt rather than UNKNOWN. Operation and receipt
         * identity are derived from the exact attempt query so replays reconcile to the
         * same recorded effect.
         */
        @Override public CompletableFuture<ProviderSubmission> processAttempt(
                ProcessingContext context, ProviderAttemptContext attempt) {
            context.cancellation().throwIfCancelled();
            Map<String, Object> result = diagnosticResult(context);
            String operationId = "local-diagnostic:" + attempt.jobId() + ':' + attempt.attemptNumber();
            String provenance = sha256((context.artifact().sha256() + ':' + result)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String receiptId = sha256((operationId + ':' + provenance)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(new ProviderSubmission(
                    AttemptFinality.SUCCEEDED, operationId, receiptId, result, provenance,
                    Instant.now()));
        }
        private static Map<String, Object> diagnosticResult(ProcessingContext context) {
            return Map.of(
                    "diagnostic", true,
                    "jobType", context.request().jobType().name(),
                    "artifactId", context.artifact().artifactId(),
                    "sizeBytes", context.artifact().sizeBytes(),
                    "sha256", context.artifact().sha256(),
                    "contentType", context.artifact().contentType(),
                    "rawMediaRead", false);
        }
    }

    public static final class DiagnosticStreamingProvider implements MediaStreamingProvider {
        @Override public String providerId() { return "local-stream-diagnostic"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.values()); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return Integer.MAX_VALUE; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public CompletableFuture<StreamAck> accept(
                StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            context.cancellation().throwIfCancelled();
            return CompletableFuture.completedFuture(new StreamAck(
                    frame.sequence(), context.session().bufferedBytes() + frame.payload().length, false));
        }
    }

    private static String key(String tenantId, String id) {
        if (tenantId == null || tenantId.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("tenantId and id are required");
        }
        return tenantId.length() + ":" + tenantId + ':' + id.length() + ':' + id;
    }

    private static String sha256(Path path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to calculate media SHA-256", failure);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to calculate media SHA-256", failure);
        }
    }

    private static IllegalStateException unavailable(String operation, IOException failure) {
        return new IllegalStateException("Unable to " + operation, failure);
    }

    private static boolean writableDirectory(Path path) {
        return Files.isDirectory(path) && Files.isWritable(path);
    }
}
