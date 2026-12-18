package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalModelAdmission;
import com.ghatana.audio.video.vision.local.GroundingDinoDetector;
import com.ghatana.audio.video.vision.local.LocalVisionEngine;
import com.ghatana.audio.video.vision.local.LocalVisionSidecarClient;
import com.ghatana.audiovideo.observability.MediaWorkflowMetrics.LocalProvider;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.localmodel.FileDigestCache;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.MediaSttLanguageQualification;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.tts.local.LocalKokoroWorker;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * DEV_ONLY catalog of the local providers (Whisper STT, Kokoro TTS, Florence-2, Qwen2.5-VL, Grounding DINO and the FFmpeg
 * render/encode toolchain) with their real readiness. The state is observed, never configured:
 *
 * <ul>
 *   <li>{@code READY}: the manifest digests verified, the binary or worker or sidecar answered a bounded probe
 *       (whisper-cli {@code -h}, the Kokoro worker {@code /v1/health}, the vision sidecar {@code /v1/health},
 *       {@code ffmpeg -version}) in time;</li>
 *   <li>{@code NOT_ADMITTED}: a manifest, identity, licence or digest check failed; the reason is a stable code;</li>
 *   <li>{@code WITHDRAWN}: it was admitted or verified and a file changed after that (a swapped weight or binary);</li>
 *   <li>{@code UNAVAILABLE}: the process, port, binary or worker is absent or refuses;</li>
 *   <li>{@code DEGRADED}: the provider answers but not within its probe budget, or only part of it can be probed.</li>
 * </ul>
 *
 * <p>Probing is bounded: the observation is cached for a short TTL, one refresh runs at a time (callers during a
 * refresh wait for it and share its result), and probes run on a pool capped at {@code maxConcurrentProbes}.
 * Each refresh has one deadline. Providers still outstanding at that deadline are UNAVAILABLE with {@code PROBE_TIMEOUT}.
 * {@code productionEligible} is always false: this catalog never asserts production eligibility. The view contains no
 * filesystem path, endpoint or token; production-like profiles additionally omit device names and runtime versions.</p>
 */
final class MediaDevProviderCatalog {
    static final String SCHEMA = "media.dev.provider-catalog.v1";
    static final String TTL_ENV = "MEDIA_DEV_PROVIDER_CATALOG_TTL_SECONDS";
    static final String CONCURRENCY_ENV = "MEDIA_DEV_PROVIDER_CATALOG_MAX_CONCURRENT_PROBES";
    static final Duration DEFAULT_TTL = Duration.ofSeconds(5);
    static final int DEFAULT_CONCURRENCY = 3;
    static final Duration PROBE_DEADLINE = Duration.ofSeconds(12);
    static final Duration SLOW_PROBE = Duration.ofMillis(2_000);
    private static final Duration SIDECAR_PROBE_BUDGET = Duration.ofSeconds(4);
    private static final Duration TOOL_PROBE_BUDGET = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern FFMPEG_VERSION = Pattern.compile("^(ffmpeg|ffprobe) version (\\S+)");

    enum State { READY, DEGRADED, UNAVAILABLE, NOT_ADMITTED, WITHDRAWN }

    /** What one probe observed; every field is observed, none is copied from configuration alone. */
    record Observation(State state, String reason, String detail, String modelId, String revision, String licenseSpdx,
                       Boolean noticeRequired, String notice, Map<String, String> digests, Set<String> languages,
                       Set<String> voices, Map<String, Object> device, Map<String, Object> extras) {
        Observation {
            Objects.requireNonNull(state, "state");
            reason = reason == null ? "" : reason;
            detail = detail == null ? "" : detail;
            digests = digests == null ? Map.of() : Map.copyOf(digests);
            languages = languages == null ? Set.of() : Set.copyOf(languages);
            voices = voices == null ? Set.of() : Set.copyOf(voices);
            device = device == null ? unreportedDevice("") : Map.copyOf(device);
            extras = extras == null ? Map.of() : Map.copyOf(extras);
        }

        static Observation of(State state, String reason) {
            return new Observation(state, reason, "", null, null, null, null, null, null, null, null, null, null);
        }

        /** Mutable collector used by a probe while it verifies; {@link #build} freezes it with the final verdict. */
        static final class Builder {
            String modelId;
            String revision;
            String licenseSpdx;
            Boolean noticeRequired;
            String notice;
            final Map<String, String> digests = new LinkedHashMap<>();
            Set<String> languages = Set.of();
            Set<String> voices = Set.of();
            Map<String, Object> device;
            final Map<String, Object> extras = new LinkedHashMap<>();

            Observation build(State state, String reason, String detail) {
                return new Observation(state, reason, detail, modelId, revision, licenseSpdx, noticeRequired, notice,
                        digests, languages, voices, device, extras);
            }
        }
    }

    /** One provider and how to verify it right now. {@link #observe()} must not throw for an ordinary failure. */
    interface Probe {
        LocalProvider provider();

        /** Stable kind label, for example {@code SPEECH_TO_TEXT}. */
        String kind();

        Observation observe();
    }

    /** One provider's cached result. */
    record Entry(LocalProvider provider, String kind, Observation observation, Instant checkedAt, long probeMillis) { }

    private record Snapshot(Instant checkedAt, long takenNanos, List<Entry> entries,
                            Instant qualificationExpiresAt, Map<String, Object> hostReadiness) { }

    private final List<Probe> probes;
    private final Duration ttl;
    private final Clock clock;
    private final boolean detailed;
    private final Consumer<Entry> onObservation;
    private final ThreadPoolExecutor pool;
    private final ThreadPoolExecutor hostPool;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private final Duration probeDeadline;
    private final Supplier<Map<String, Object>> hostReadiness;
    private volatile Snapshot snapshot;
    private final java.util.concurrent.atomic.AtomicLong refreshCount = new java.util.concurrent.atomic.AtomicLong();

    MediaDevProviderCatalog(List<Probe> probes, Duration ttl, int maxConcurrentProbes, boolean productionLike,
                            Clock clock, Duration probeDeadline, Consumer<Entry> onObservation) {
        this(probes, ttl, maxConcurrentProbes, productionLike, clock, probeDeadline, onObservation, null);
    }

    MediaDevProviderCatalog(List<Probe> probes, Duration ttl, int maxConcurrentProbes, boolean productionLike,
                            Clock clock, Duration probeDeadline, Consumer<Entry> onObservation,
                            Supplier<Map<String, Object>> hostReadiness) {
        this.probes = List.copyOf(Objects.requireNonNull(probes, "probes"));
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative()) throw new IllegalArgumentException("ttl must not be negative");
        if (maxConcurrentProbes < 1 || maxConcurrentProbes > 8) {
            throw new IllegalArgumentException("maxConcurrentProbes must be within [1, 8]");
        }
        this.clock = Objects.requireNonNull(clock, "clock");
        this.detailed = !productionLike;
        this.probeDeadline = Objects.requireNonNull(probeDeadline, "probeDeadline");
        this.hostReadiness = hostReadiness;
        this.onObservation = onObservation == null ? entry -> { } : onObservation;
        this.pool = new ThreadPoolExecutor(maxConcurrentProbes, maxConcurrentProbes, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "media-dev-provider-probe");
                    thread.setDaemon(true);
                    return thread;
                });
        // Runtime readiness and provider probes must not starve each other when one blocks.
        this.hostPool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "media-dev-host-readiness");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Number of completed refreshes; a test and operations aid for the bounded-probing contract. */
    long refreshCount() { return refreshCount.get(); }

    /**
     * The catalog view. A cached observation younger than the TTL is returned as is; otherwise exactly one caller
     * refreshes and the others wait for that refresh and reuse it. A caller that cannot obtain a current observation
     * gets the typed busy response.
     */
    Map<String, Object> view() {
        Snapshot current = snapshot;
        if (current == null || expired(current)) {
            current = refresh();
        }
        return render(current);
    }

    private boolean expired(Snapshot value) {
        return System.nanoTime() - value.takenNanos() >= ttl.toNanos()
                || (value.qualificationExpiresAt() != null
                    && !clock.instant().isBefore(value.qualificationExpiresAt()));
    }

    private Snapshot refresh() {
        boolean locked;
        try {
            locked = refreshLock.tryLock(probeDeadline.toMillis() * 2 + 1_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            locked = false;
        }
        if (!locked) throw new CatalogBusyException();
        List<Future<Entry>> futures = new ArrayList<>();
        Future<Map<String, Object>> hostFuture = null;
        try {
            Snapshot again = snapshot;
            if (again != null && !expired(again)) return again; // another caller refreshed while this one waited
            Instant checkedAt = clock.instant();
            long started = System.nanoTime();
            long deadline = started + probeDeadline.toNanos();
            for (Probe probe : probes) futures.add(pool.submit(() -> probeOne(probe, checkedAt, deadline)));
            if (hostReadiness != null) {
                try {
                    hostFuture = hostPool.submit(() -> {
                        if (System.nanoTime() - deadline >= 0) return Map.of("state", "UNAVAILABLE");
                        var result = projectHostReadiness(hostReadiness.get());
                        return System.nanoTime() - deadline >= 0 ? Map.of("state", "UNAVAILABLE") : result;
                    });
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    // A stuck earlier host probe must not prevent provider observations.
                }
            }
            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < probes.size(); i++) {
                Probe probe = probes.get(i);
                Entry entry;
                try {
                    entry = futures.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (TimeoutException late) {
                    futures.get(i).cancel(true);
                    entry = new Entry(probe.provider(), probe.kind(),
                            Observation.of(State.UNAVAILABLE, "PROBE_TIMEOUT"), checkedAt, probeDeadline.toMillis());
                } catch (ExecutionException | RuntimeException failed) {
                    entry = new Entry(probe.provider(), probe.kind(),
                            Observation.of(State.UNAVAILABLE, "PROBE_FAILED"), checkedAt, 0);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CatalogBusyException();
                }
                entries.add(entry);
            }
            // Cache age starts when checkedAt was captured, before any slow sibling probes.
            if (!ttl.isZero() && System.nanoTime() - started >= ttl.toNanos()) {
                entries.replaceAll(entry -> entry.observation().state() == State.READY
                        ? new Entry(entry.provider(), entry.kind(), Observation.of(State.UNAVAILABLE, "OBSERVATION_EXPIRED"),
                                checkedAt, entry.probeMillis()) : entry);
            }
            Map<String, Object> host = Map.of("state", "UNAVAILABLE");
            if (hostFuture != null) {
                try {
                    host = hostFuture.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    if (!ttl.isZero() && System.nanoTime() - started >= ttl.toNanos()) {
                        host = Map.of("state", "UNAVAILABLE");
                    }
                } catch (TimeoutException | ExecutionException | RuntimeException unavailable) {
                    host = Map.of("state", "UNAVAILABLE");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CatalogBusyException();
                }
            }
            Instant qualificationExpiresAt = entries.stream()
                    .map(entry -> entry.observation().extras().get("qualityQualificationValidUntil"))
                    .filter(String.class::isInstance).map(String.class::cast)
                    .map(Instant::parse).min(Instant::compareTo).orElse(null);
            Snapshot fresh = new Snapshot(checkedAt, started, List.copyOf(entries), qualificationExpiresAt, host);
            snapshot = fresh;
            refreshCount.incrementAndGet();
            for (Entry entry : entries) {
                try { onObservation.accept(entry); } catch (RuntimeException observationFailure) { /* observational */ }
            }
            return fresh;
        } finally {
            futures.forEach(future -> future.cancel(true));
            if (hostFuture != null) hostFuture.cancel(true);
            pool.purge();
            hostPool.purge();
            refreshLock.unlock();
        }
    }

    /** Project only the canonical runtime's booleans, withholding malformed or unavailable decisions. */
    static Map<String, Object> projectHostReadiness(Map<String, Object> snapshot) {
        if (snapshot == null || !(snapshot.get("ready") instanceof Boolean startup)
                || !(snapshot.get("coreExecutionReady") instanceof Boolean core)
                || !(snapshot.get("fullProductReady") instanceof Boolean full)
                || (startup && !core) || (full && !core)) return Map.of("state", "UNAVAILABLE");
        return Map.of("state", "OBSERVED", "startupReady", startup,
                "coreExecutionReady", core, "fullProductReady", full,
                "processingProviders", projectProcessingProviders(snapshot.get("components")));
    }

    /** Project the runtime's own selection observations without exposing its diagnostic reasons. */
    private static Map<String, Object> projectProcessingProviders(Object components) {
        if (!(components instanceof Map<?, ?> map) || !(map.get("processingProviders") instanceof List<?> rows)
                || rows.size() > 32) return Map.of("state", "UNAVAILABLE");
        List<Map<String, Object>> providers = new ArrayList<>();
        Set<String> ids = new java.util.HashSet<>();
        Set<String> kinds = java.util.Arrays.stream(com.ghatana.media.runtime.MediaRuntimeContracts.JobType.values())
                .map(Enum::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
        for (Object value : rows) {
            if (!(value instanceof Map<?, ?> row) || !(row.get("providerId") instanceof String id)
                    || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !ids.add(id)
                    || !(row.get("ready") instanceof Boolean ready) || !(row.get("usable") instanceof Boolean usable)
                    || !(row.get("productionEligible") instanceof Boolean eligible)
                    || !(row.get("boundary") instanceof String boundary)
                    || !Set.of("LOCAL", "EXTERNAL", "unknown").contains(boundary)
                    || !(row.get("capabilities") instanceof List<?> capabilities) || capabilities.size() > kinds.size()
                    || capabilities.stream().anyMatch(capability -> !(capability instanceof String kind) || !kinds.contains(kind))
                    || new java.util.HashSet<>(capabilities).size() != capabilities.size()
                    || (usable && (!ready || capabilities.isEmpty() || "unknown".equals(boundary)))) {
                return Map.of("state", "UNAVAILABLE");
            }
            providers.add(Map.of("providerId", id, "ready", ready, "usable", usable,
                    "productionEligible", eligible, "boundary", boundary, "capabilities", List.copyOf(capabilities)));
        }
        return Map.of("state", "OBSERVED", "providers", List.copyOf(providers));
    }

    private Entry probeOne(Probe probe, Instant checkedAt, long deadline) {
        long started = System.nanoTime();
        if (started - deadline >= 0) {
            return new Entry(probe.provider(), probe.kind(), Observation.of(State.UNAVAILABLE, "PROBE_TIMEOUT"),
                    checkedAt, 0);
        }
        Observation observation;
        try {
            observation = Objects.requireNonNull(probe.observe(), "observation");
        } catch (RuntimeException failure) {
            observation = Observation.of(State.UNAVAILABLE, "PROBE_FAILED");
        }
        if (System.nanoTime() - deadline >= 0) observation = Observation.of(State.UNAVAILABLE, "PROBE_TIMEOUT");
        return new Entry(probe.provider(), probe.kind(), observation, checkedAt,
                (System.nanoTime() - started) / 1_000_000);
    }

    /** Typed refusal when a caller cannot obtain a current observation within its wait budget. */
    static final class CatalogBusyException extends RuntimeException {
        CatalogBusyException() { super("the provider catalog is being refreshed; retry shortly", null, false, false); }
    }

    private Map<String, Object> render(Snapshot value) {
        Instant now = clock.instant();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("schema", SCHEMA);
        view.put("scope", "DEV_ONLY");
        view.put("checkedAt", value.checkedAt().toString());
        // A cached language qualification must never outlive its earliest evidence expiry.
        long effectiveTtl = value.qualificationExpiresAt() == null ? ttl.toSeconds()
                : Math.max(0, Math.min(ttl.toSeconds(),
                        Duration.between(value.checkedAt(), value.qualificationExpiresAt()).toSeconds()));
        view.put("cacheTtlSeconds", effectiveTtl);
        view.put("productionEligible", false);
        view.put("hostReadiness", value.hostReadiness());
        view.put("fallbackPolicy", MediaDevOutage.FALLBACK_POLICY);
        view.put("note", "Observed readiness of local development providers; not a quality, rights, approval or "
                + "production-eligibility claim. Readiness comes from manifest digest checks and live probes.");
        List<Map<String, Object>> providers = new ArrayList<>();
        for (Entry entry : value.entries()) providers.add(renderEntry(entry, now));
        view.put("providers", providers);
        return view;
    }

    private Map<String, Object> renderEntry(Entry entry, Instant now) {
        Observation o = entry.observation();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providerId", entry.provider().label());
        out.put("kind", entry.kind());
        out.put("state", o.state().name());
        out.put("reason", o.reason());
        if (!o.detail().isBlank()) out.put("detail", o.detail());
        if (o.modelId() != null) out.put("modelId", o.modelId());
        if (o.revision() != null) out.put("revision", o.revision());
        Map<String, Object> license = new LinkedHashMap<>();
        license.put("spdx", o.licenseSpdx());
        license.put("noticeRequired", o.noticeRequired());
        license.put("notice", o.notice());
        out.put("license", license);
        out.put("digests", new java.util.TreeMap<>(o.digests()));
        out.put("verifiedLanguages", new TreeSet<>(o.languages()));
        out.put("voices", new TreeSet<>(o.voices()));
        Map<String, Object> device = new LinkedHashMap<>(o.device());
        if (!detailed) {
            device.remove("name");
            device.remove("runtimeVersion");
            device.remove("note");
        }
        out.put("device", device);
        if (detailed) {
            Map<String, Object> extras = new LinkedHashMap<>(o.extras());
            if (extras.get("qualityQualificationValidUntil") instanceof String until
                    && !now.isBefore(Instant.parse(until))) {
                extras.put("qualityQualification", "NOT_QUALIFIED");
                extras.put("qualifiedLanguageTags", List.of());
                extras.put("autoLanguageQualified", false);
                extras.remove("qualityQualificationValidUntil");
            }
            if (!extras.isEmpty()) out.put("runtime", extras);
        }
        out.put("productionEligible", false);
        out.put("fallback", "NONE");
        out.put("lastCheckedAt", entry.checkedAt().toString());
        out.put("probeMillis", entry.probeMillis());
        return out;
    }

    static Map<String, Object> unreportedDevice(String note) {
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("kind", "UNREPORTED");
        device.put("reported", false);
        device.put("name", "");
        device.put("note", note);
        return device;
    }

    static Map<String, Object> device(String kind, String name, String runtimeVersion) {
        if (!Set.of("CPU", "GPU").contains(kind)) {
            return unreportedDevice("the provider did not report a recognized device");
        }
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("kind", kind);
        device.put("reported", true);
        device.put("name", safeDeviceLabel(name));
        device.put("runtimeVersion", safeDeviceLabel(runtimeVersion));
        return device;
    }

    // Health responses must not expose filesystem paths, endpoints, or arbitrary diagnostic text.
    private static String safeDeviceLabel(String value) {
        return value != null && value.matches("[\\p{L}\\p{N} ._+()-]{1,128}") ? value : "";
    }

    private static Map<String, Object> observedDevice(Object value) {
        if (!(value instanceof Map<?, ?> info) || !(info.get("kind") instanceof String kind)
                || !Set.of("CPU", "GPU").contains(kind)) {
            return unreportedDevice("the sidecar did not report a recognized device");
        }
        return device(kind, info.get("name") instanceof String name ? name : "",
                info.get("torch") instanceof String version ? version : "");
    }

    void close() {
        pool.shutdownNow();
        hostPool.shutdownNow();
    }

    // ------------------------------------------------------------------------------------------- composition

    /** Server-owned composition from the DEV lanes' real provider objects and environment. */
    static MediaDevProviderCatalog compose(MediaRuntime runtime, Map<String, String> environment,
                                           LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts,
                                           LocalVisionEngine vision) {
        Duration ttl = seconds(environment, TTL_ENV, DEFAULT_TTL, 0, 300);
        int concurrency = (int) seconds(environment, CONCURRENCY_ENV, Duration.ofSeconds(DEFAULT_CONCURRENCY), 1, 8)
                .toSeconds();
        List<Probe> probes = List.of(
                new WhisperProbe(stt, environment, runtime.sttLanguageQualifications(), runtime.qualificationClock()),
                new KokoroProbe(tts, !runtime.config().productionLike() && "dev".equalsIgnoreCase(runtime.config().profile())),
                new VisionProbe(LocalProvider.FLORENCE, "VISION", vision, false),
                new VisionProbe(LocalProvider.QWEN, "MULTIMODAL_QA", vision, true),
                new DinoProbe(!runtime.config().productionLike() && "dev".equalsIgnoreCase(runtime.config().profile())
                        ? MediaDevGroundingDinoComposition.detectorFrom(environment).orElse(null) : null),
                new FfmpegProbe(environment));
        var metrics = runtime.workflowMetrics();
        return new MediaDevProviderCatalog(probes, ttl, concurrency, runtime.config().productionLike(),
                Clock.systemUTC(), PROBE_DEADLINE, entry -> metrics.recordLocalProviderState(entry.provider(),
                        com.ghatana.audiovideo.observability.MediaWorkflowMetrics.LocalProviderState
                                .valueOf(entry.observation().state().name()), entry.checkedAt()), runtime::readinessSnapshot);
    }

    private static Duration seconds(Map<String, String> environment, String name, Duration fallback, long min, long max) {
        String raw = environment.get(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            if (value < min || value > max) throw new NumberFormatException();
            return Duration.ofSeconds(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer within [" + min + ", " + max + "]");
        }
    }

    // ------------------------------------------------------------------------------------- shared install map

    /** Maps a model installation that is not usable (or was withdrawn) to its catalog observation, else null. */
    private static Observation installProblem(LocalModelInstall install) {
        if (install == null) return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
        return switch (install.state()) {
            case NOT_INSTALLED -> Observation.of(State.NOT_ADMITTED, "MODEL_NOT_INSTALLED");
            case MANIFEST_INVALID -> Observation.of(State.NOT_ADMITTED, "MODEL_MANIFEST_INVALID");
            case WRONG_MODEL -> Observation.of(State.NOT_ADMITTED, "MODEL_IDENTITY_MISMATCH");
            case REJECTED -> Observation.of(State.NOT_ADMITTED,
                    "MODEL_" + (install.verificationStatus() == null ? "REJECTED" : install.verificationStatus().name()));
            case VERIFIED -> install.stillCurrent() ? null : withdrawnInstall(install);
        };
    }

    /** A file changed after verification; re-hash to say why (cheap when the digest cache already knows). */
    private static Observation withdrawnInstall(LocalModelInstall install) {
        String cause = "UNKNOWN";
        try {
            LocalModelInstall again = LocalModelInstall.inspect(install.modelDir(), install.manifest().modelKey(),
                    install.manifest().modality());
            cause = again.usable() ? "FILES_TOUCHED_DIGESTS_MATCH"
                    : again.verificationStatus() != null ? again.verificationStatus().name() : again.state().name();
        } catch (RuntimeException ignored) { /* the withdrawal itself is already established */ }
        return new Observation(State.WITHDRAWN, "MODEL_FILES_CHANGED", cause, null, null, null, null, null, null, null,
                null, null, null);
    }

    private static Observation.Builder identityOf(LocalModelInstall install) {
        LocalModelManifest manifest = install.manifest();
        Observation.Builder builder = new Observation.Builder();
        builder.modelId = manifest.modelId();
        builder.revision = manifest.source().revision();
        builder.licenseSpdx = manifest.license().spdx();
        builder.noticeRequired = manifest.attribution().noticeRequired();
        builder.notice = manifest.attribution().notice();
        builder.digests.put("manifestSha256", install.manifestSha256());
        LocalModelManifest.FileEntry weights = manifest.first(LocalModelManifest.FileRole.WEIGHTS);
        if (weights != null) builder.digests.put("weightsSha256", weights.sha256());
        builder.languages = manifest.verifiedLanguages();
        return builder;
    }

    // ------------------------------------------------------------------------------------------------ probes

    /** Whisper.cpp: manifest digests, the pinned executable digest and a real {@code whisper-cli -h} run. */
    static final class WhisperProbe implements Probe {
        private final LocalWhisperCppSttProvider stt;
        private final Map<String, String> environment;
        private final MediaSttLanguageQualification.Registry qualifications;
        private final Clock clock;
        private volatile boolean everReady;

        WhisperProbe(LocalWhisperCppSttProvider stt, Map<String, String> environment) {
            this(stt, environment, MediaSttLanguageQualification.Registry.empty(), Clock.systemUTC());
        }

        WhisperProbe(LocalWhisperCppSttProvider stt, Map<String, String> environment,
                     MediaSttLanguageQualification.Registry qualifications, Clock clock) {
            this.stt = stt;
            this.environment = environment;
            this.qualifications = Objects.requireNonNull(qualifications);
            this.clock = Objects.requireNonNull(clock);
        }

        @Override public LocalProvider provider() { return LocalProvider.WHISPER; }
        @Override public String kind() { return "SPEECH_TO_TEXT"; }

        @Override
        public Observation observe() {
            if (stt == null) return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
            Observation problem = installProblem(stt.install());
            if (problem != null) return problem;
            Observation.Builder identity = identityOf(stt.install());
            String bin = environment.get(LocalWhisperCppSttProvider.ENV_WHISPER_BIN);
            if (bin == null || bin.isBlank() || !Path.of(bin).isAbsolute()) {
                return identity.build(State.UNAVAILABLE, "RUNTIME_NOT_CONFIGURED", "");
            }
            Path executable = Path.of(bin);
            if (!Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(executable)) {
                return identity.build(State.UNAVAILABLE, "BINARY_MISSING", "");
            }
            LocalModelManifest.RuntimeBinding pin = stt.install().manifest().runtime();
            try {
                String actual = FileDigestCache.shared().sha256(executable);
                identity.digests.put("executableSha256", actual);
                if (pin == null || pin.executableSha256().isEmpty() || !pin.executableSha256().equals(actual)) {
                    return identity.build(everReady ? State.WITHDRAWN : State.NOT_ADMITTED,
                            everReady ? "BINARY_CHANGED" : "BINARY_DIGEST_MISMATCH", "");
                }
            } catch (IOException unreadable) {
                return identity.build(State.UNAVAILABLE, "BINARY_UNREADABLE", "");
            }
            if (pin.version() != null) identity.extras.put("runtimeVersion", pin.version());
            identity.extras.put("artifactAdmission", stt.install().manifest().admission().scope());
            var profile = stt.speechToTextProfile().orElse(null);
            Qualification qualification = qualifiedLanguages(profile, stt.providerId(), stt.providerVersion(),
                    qualifications, clock.instant());
            identity.extras.put("qualityQualification", qualification.languages().isEmpty() ? "NOT_QUALIFIED" : "QUALIFIED");
            identity.extras.put("qualifiedLanguageTags", List.copyOf(qualification.languages()));
            identity.extras.put("autoLanguageQualified", qualification.autoQualified());
            if (qualification.validUntil() != null) {
                identity.extras.put("qualityQualificationValidUntil", qualification.validUntil().toString());
            }
            identity.device = unreportedDevice("whisper-cli reports its compute device only while it runs inference");
            var runner = stt.runner();
            if (runner == null) return identity.build(State.UNAVAILABLE, "RUNTIME_NOT_READY", "");
            long started = System.nanoTime();
            try {
                BoundedProcessRunner.Result run = runner.probe(TOOL_PROBE_BUDGET);
                long elapsed = (System.nanoTime() - started) / 1_000_000;
                if (run.end() == BoundedProcessRunner.End.TIMED_OUT) {
                    return identity.build(State.DEGRADED, "BINARY_PROBE_TIMEOUT", "");
                }
                if (!run.succeeded()) return identity.build(State.UNAVAILABLE, "BINARY_NOT_EXECUTABLE", "");
                if (!stt.ready()) return identity.build(State.UNAVAILABLE, "RUNTIME_NOT_READY", "");
                if ("true".equalsIgnoreCase(environment.get("MEDIA_DEV_SPEECH_STREAM_ENABLED"))) {
                    String binding = stt.streamConfigurationDigest();
                    if (binding != null && binding.matches("[0-9a-f]{64}")) {
                        identity.extras.put("devStreamModelConfigurationSha256", binding);
                    }
                }
                everReady = true;
                return identity.build(elapsed > SLOW_PROBE.toMillis() ? State.DEGRADED : State.READY,
                        elapsed > SLOW_PROBE.toMillis() ? "PROBE_SLOW" : "VERIFIED_AND_PROBED", "");
            } catch (IOException cannotStart) {
                return identity.build(State.UNAVAILABLE, "BINARY_NOT_EXECUTABLE", "");
            }
        }
    }

    /** Exact current admission facts, separate from installed model languages and artifact readiness. */
    record Qualification(Set<String> languages, boolean autoQualified, Instant validUntil) { }

    static Qualification qualifiedLanguages(MediaSpeechToTextAdmission.Profile profile, String providerId,
            String providerVersion, MediaSttLanguageQualification.Registry registry, Instant now) {
        if (profile == null || !profile.providerId().equals(providerId)
                || !profile.providerVersion().equals(providerVersion)
                || profile.qualification() != MediaSpeechToTextAdmission.ProfileQualification.QUALIFIED) {
            return new Qualification(Set.of(), false, null);
        }
        Set<String> languages = new TreeSet<>();
        Instant earliestExpiry = null;
        for (String language : profile.supportedLanguageTags()) {
            Instant latestExpiry = registry.validUntil(profile, language, now).orElse(null);
            if (latestExpiry != null) {
                languages.add(language);
                if (earliestExpiry == null || latestExpiry.isBefore(earliestExpiry)) earliestExpiry = latestExpiry;
            }
        }
        boolean auto = profile.autoDetectionQualified() && !languages.isEmpty()
                && languages.size() == profile.supportedLanguageTags().size();
        return new Qualification(Collections.unmodifiableSet(languages), auto, earliestExpiry);
    }

    /** Kokoro: manifest digests, the pinned worker script and the persistent worker's own authenticated health. */
    static final class KokoroProbe implements Probe {
        private final LocalKokoroTtsProvider tts;
        private final boolean devStockPolicyEnabled;

        KokoroProbe(LocalKokoroTtsProvider tts) { this(tts, false); }

        KokoroProbe(LocalKokoroTtsProvider tts, boolean devStockPolicyEnabled) {
            this.tts = tts;
            this.devStockPolicyEnabled = devStockPolicyEnabled;
        }

        @Override public LocalProvider provider() { return LocalProvider.KOKORO; }
        @Override public String kind() { return "TEXT_TO_SPEECH"; }

        @Override
        public Observation observe() {
            if (tts == null) return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
            Observation problem = installProblem(tts.install());
            if (problem != null) return problem;
            Observation.Builder identity = identityOf(tts.install());
            identity.extras.put("artifactAdmission", tts.install().manifest().admission().scope());
            // A verified artifact and a responding worker do not establish voice quality.
            identity.extras.put("qualityQualification", "NOT_QUALIFIED");
            identity.extras.put("voiceCloning", String.valueOf(tts.install().manifest().voiceCloning()));
            if (tts.install().manifest().runtime() != null) {
                identity.extras.put("runtimeVersion", tts.install().manifest().runtime().version());
            }
            LocalKokoroSynthesizer synthesizer = tts.synthesizer();
            if (synthesizer == null) {
                identity.languages = Set.of();
                return identity.build(State.UNAVAILABLE, "RUNTIME_NOT_READY", "");
            }
            identity.voices = tts.voices();
            identity.languages = MediaDevSpeechRuntime.offeredVoiceLanguages(identity.languages, identity.voices);
            identity.extras.put("stockSynthesisPolicy", devStockPolicyEnabled
                    ? "DEV_SCOPED_AUTHORIZATION_REQUIRED" : "UNAVAILABLE");
            identity.extras.put("stockSynthesisPolicyCompatibleVoices", compatibleVoices(
                    devStockPolicyEnabled, tts.install().manifest(), identity.voices));
            LocalKokoroWorker worker = synthesizer.worker();
            if (worker == null) {
                identity.device = unreportedDevice("no persistent worker: each call starts a process that is not probed");
                return identity.build(State.DEGRADED, "NO_PERSISTENT_WORKER_TO_PROBE", "");
            }
            return probeWorker(identity, worker, manifestVoiceInventory(tts.install().manifest()));
        }

        /** Static compatibility is not an actor/workspace decision or quality qualification. */
        static List<String> compatibleVoices(boolean enabled, LocalModelManifest manifest, Set<String> offered) {
            if (!enabled || manifest == null) return List.of();
            return offered.stream().filter(voice -> {
                String language = MediaDevSpeechRuntime.voiceLanguage(voice);
                return !language.isEmpty() && MediaDevStockVoicePolicy.matches(
                        manifest, voice, language, "media.dev.speech.synthesize.v1");
            }).sorted().toList();
        }

        // The worker verifies the entire manifest, even when this host serves only a configured
        // subset of its voices. Verify that full inventory without advertising unselected packs.
        static Set<String> manifestVoiceInventory(LocalModelManifest manifest) {
            Set<String> voices = new TreeSet<>();
            for (LocalModelManifest.FileEntry file : manifest.files()) {
                String path = file.path();
                if (file.role() == LocalModelManifest.FileRole.VOICE && path.startsWith("voices/")
                        && path.endsWith(".pt") && path.length() > "voices/.pt".length()) {
                    voices.add(path.substring("voices/".length(), path.length() - ".pt".length()));
                }
            }
            return Set.copyOf(voices);
        }

        static Observation probeWorker(Observation.Builder identity, LocalKokoroWorker worker,
                                       Set<String> workerInventory) {
            if (!worker.running()) {
                clearVoiceOfferings(identity);
                return identity.build(State.UNAVAILABLE, "WORKER_NOT_RUNNING", "");
            }
            int generation = worker.startCount();
            long started = System.nanoTime();
            String health = worker.healthJson();
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            // A slow reply belongs to the worker that answered it. Never transfer its readiness
            // or voice inventory to another process started by concurrent synthesis recovery.
            if (!worker.running()) {
                clearVoiceOfferings(identity);
                return identity.build(State.UNAVAILABLE, "WORKER_NOT_RUNNING", "");
            }
            if (worker.startCount() != generation) {
                clearVoiceOfferings(identity);
                return identity.build(State.UNAVAILABLE, "WORKER_CHANGED_DURING_PROBE", "");
            }
            if (health == null) {
                clearVoiceOfferings(identity);
                return identity.build(State.DEGRADED, "WORKER_HEALTH_UNREACHABLE", "");
            }
            return observeHealth(identity, health, elapsed, workerInventory);
        }

        static Observation observeHealth(Observation.Builder identity, String health, long elapsed,
                                         Set<String> workerInventory) {
            Map<String, Object> body;
            try {
                body = JSON.readValue(health, new TypeReference<Map<String, Object>>() { });
            } catch (RuntimeException malformed) {
                clearVoiceOfferings(identity);
                return identity.build(State.DEGRADED, "WORKER_HEALTH_MALFORMED", "");
            }
            if (body == null) {
                clearVoiceOfferings(identity);
                return identity.build(State.DEGRADED, "WORKER_HEALTH_MALFORMED", "");
            }
            String status = String.valueOf(body.get("status"));
            if (!"UP".equals(status)) {
                clearVoiceOfferings(identity);
                return identity.build(State.WITHDRAWN, "WORKER_REFUSED",
                        "FILES_CHANGED".equals(body.get("reason")) ? "FILES_CHANGED" : "");
            }
            if (!Boolean.TRUE.equals(body.get("verified")) || identity.voices.isEmpty()
                    || !workerInventory.containsAll(identity.voices)
                    || !matchesVoiceInventory(workerInventory, body.get("voices"))) {
                clearVoiceOfferings(identity);
                return identity.build(State.NOT_ADMITTED, "WORKER_INVENTORY_NOT_VERIFIED", "");
            }
            String reported = body.get("device") instanceof String value ? value : "";
            String name = body.get("cudaDevice") instanceof String value && !value.isBlank() ? value : reported;
            identity.device = device(reported.matches("cuda(?::[0-9]+)?") ? "GPU"
                    : "cpu".equals(reported) ? "CPU" : "UNKNOWN", name,
                    body.get("torch") instanceof String value ? value : "");
            if (body.get("deviceNote") instanceof String note && !note.isBlank()) {
                identity.extras.put("deviceNote", "The worker reported a device fallback or limitation");
            }
            return identity.build(elapsed > SLOW_PROBE.toMillis() ? State.DEGRADED : State.READY,
                    elapsed > SLOW_PROBE.toMillis() ? "PROBE_SLOW" : "VERIFIED_AND_PROBED", "");
        }

        private static void clearVoiceOfferings(Observation.Builder identity) {
            identity.voices = Set.of();
            identity.languages = Set.of();
            if (identity.extras.containsKey("stockSynthesisPolicyCompatibleVoices")) {
                identity.extras.put("stockSynthesisPolicyCompatibleVoices", List.of());
            }
        }

        private static boolean matchesVoiceInventory(Set<String> expected, Object inventory) {
            if (expected.isEmpty() || !(inventory instanceof List<?> voices) || voices.size() != expected.size()) {
                return false;
            }
            Set<String> observed = new TreeSet<>();
            for (Object entry : voices) {
                if (!(entry instanceof String voice) || !observed.add(voice)) return false;
            }
            return observed.equals(expected);
        }
    }

    /** Florence-2 or Qwen2.5-VL: the directory manifest admission plus a bounded sidecar health probe. */
    static final class VisionProbe implements Probe {
        private final LocalProvider provider;
        private final String kind;
        private final LocalVisionEngine engine;
        private final boolean qwen;
        private volatile boolean everQualified;

        VisionProbe(LocalProvider provider, String kind, LocalVisionEngine engine, boolean qwen) {
            this.provider = provider;
            this.kind = kind;
            this.engine = engine;
            this.qwen = qwen;
        }

        @Override public LocalProvider provider() { return provider; }
        @Override public String kind() { return kind; }

        @Override
        public Observation observe() {
            if (engine == null) return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
            LocalModelAdmission.Admission admission = qwen ? engine.qwenAdmission() : engine.florenceAdmission();
            Observation.Builder identity = new Observation.Builder();
            if (admission.manifest() != null) {
                LocalModelManifest manifest = admission.manifest();
                identity.modelId = manifest.modelId();
                identity.revision = manifest.source().revision();
                identity.licenseSpdx = manifest.license().spdx();
                identity.noticeRequired = manifest.attribution().noticeRequired();
                identity.notice = manifest.attribution().notice();
                identity.digests.put("fileSetSha256", manifest.fileSetSha256());
                if (admission.manifestSha256() != null) identity.digests.put("manifestSha256", admission.manifestSha256());
                LocalModelManifest.FileEntry weights = manifest.first(LocalModelManifest.FileRole.WEIGHTS);
                if (weights != null) identity.digests.put("weightsSha256", weights.sha256());
                identity.languages = manifest.verifiedLanguages();
                if (manifest.admission() != null) identity.extras.put("artifactAdmission", manifest.admission().scope());
                // The sidecar health response establishes loading, not measured detection quality.
                identity.extras.put("qualityQualification", "NOT_QUALIFIED");
            }
            if (!admission.qualified()) {
                boolean changed = everQualified && (LocalModelAdmission.NOT_ADMITTED_DIGEST.equals(admission.reasonCode())
                        || LocalModelAdmission.NOT_ADMITTED_FILE_MISSING.equals(admission.reasonCode())
                        || LocalModelAdmission.NOT_ADMITTED_MANIFEST_MISSING.equals(admission.reasonCode()));
                return identity.build(changed ? State.WITHDRAWN : State.NOT_ADMITTED,
                        changed ? "MODEL_FILES_CHANGED" : admission.reasonCode(),
                        changed ? admission.reasonCode() : "");
            }
            everQualified = true;
            LocalVisionSidecarClient.Health health = engine.sidecarHealth(SIDECAR_PROBE_BUDGET);
            return switch (health.state()) {
                case UNREACHABLE -> identity.build(State.UNAVAILABLE, "SIDECAR_UNREACHABLE", "");
                case REJECTED -> identity.build(State.UNAVAILABLE, "SIDECAR_REJECTED", "");
                case TIMED_OUT -> identity.build(State.DEGRADED, "SIDECAR_HEALTH_TIMEOUT", "");
                case UP -> {
                    Map<String, Object> body = health.body();
                    if (!(body.get(qwen ? "qwenLoaded" : "floren2Loaded") instanceof Boolean loaded)) {
                        yield identity.build(State.UNAVAILABLE, "SIDECAR_HEALTH_MALFORMED", "");
                    }
                    identity.device = observedDevice(body.get("deviceInfo"));
                    identity.extras.put("modelLoaded", loaded);
                    if (!loaded) {
                        yield identity.build(State.DEGRADED, "MODEL_NOT_LOADED", "");
                    }
                    Object reported = body.get(qwen ? "qwenModel" : "florenceModel");
                    if (!(reported instanceof Map<?, ?> model) || admission.manifestSha256() == null) {
                        yield identity.build(State.UNAVAILABLE, "SIDECAR_MODEL_IDENTITY_MISSING", "");
                    }
                    if (!identity.modelId.equals(model.get("modelId"))
                            || !identity.revision.equals(model.get("revision"))
                            || !admission.manifestSha256().equals(model.get("manifestSha256"))) {
                        yield identity.build(State.NOT_ADMITTED, "SIDECAR_MODEL_IDENTITY_MISMATCH", "");
                    }
                    yield identity.build(health.elapsedMillis() > SLOW_PROBE.toMillis() ? State.DEGRADED : State.READY,
                            health.elapsedMillis() > SLOW_PROBE.toMillis() ? "PROBE_SLOW" : "VERIFIED_AND_PROBED", "");
                }
            };
        }
    }

    /** Frozen single-class DEV detector. A matching authenticated health report establishes readiness only. */
    static final class DinoProbe implements Probe {
        private final GroundingDinoDetector detector;
        private volatile boolean everReady;

        DinoProbe(GroundingDinoDetector detector) { this.detector = detector; }

        @Override public LocalProvider provider() { return LocalProvider.GROUNDING_DINO; }
        @Override public String kind() { return "OBJECT_DETECTION"; }

        @Override public Observation observe() {
            if (detector == null) return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
            var health = detector.health(SIDECAR_PROBE_BUDGET);
            return switch (health.state()) {
                case UNREACHABLE -> Observation.of(State.UNAVAILABLE, "SIDECAR_UNREACHABLE");
                case REJECTED -> Observation.of(State.UNAVAILABLE, "SIDECAR_REJECTED");
                case TIMED_OUT -> Observation.of(State.DEGRADED, "SIDECAR_HEALTH_TIMEOUT");
                case UP -> {
                    Map<String, String> expected = GroundingDinoDetector.IDENTITY;
                    if (!expected.equals(health.body().get("groundingDino"))) {
                        yield Observation.of(everReady ? State.WITHDRAWN : State.NOT_ADMITTED,
                                "SIDECAR_MODEL_IDENTITY_MISMATCH");
                    }
                    everReady = true;
                    var identity = new Observation.Builder();
                    identity.modelId = expected.get("modelId");
                    identity.revision = expected.get("revision");
                    for (String key : List.of("fileSetSha256", "candidateConfigSha256", "candidateRuntimeSha256", "baseRuntimeSha256")) {
                        identity.digests.put(key, expected.get(key));
                    }
                    identity.extras.put("artifactAdmission", "DEV_ONLY");
                    identity.extras.put("qualityQualification", "NOT_QUALIFIED");
                    identity.extras.put("targetClass", detector.targetClass());
                    identity.device = unreportedDevice("the detector health response does not report a device");
                    if (detector.brokerBound()) {
                        identity.digests.put("ociImageId", detector.brokerImageId());
                        yield identity.build(State.DEGRADED, "BROKER_PREFLIGHT_ONLY",
                                "The broker verified configuration and image; worker execution was not observed by this probe");
                    }
                    boolean slow = health.elapsedMillis() > SLOW_PROBE.toMillis();
                    yield identity.build(slow ? State.DEGRADED : State.READY, slow ? "PROBE_SLOW" : "VERIFIED_AND_PROBED", "");
                }
            };
        }
    }

    /** FFmpeg and ffprobe as configured for the render and frame lanes: real {@code -version} and encoder checks. */
    static final class FfmpegProbe implements Probe {
        private final String ffmpeg;
        private final String ffprobe;

        FfmpegProbe(Map<String, String> environment) {
            this.ffmpeg = environment.getOrDefault(MediaDevProjectRenderRuntime.FFMPEG_ENV, "");
            this.ffprobe = environment.getOrDefault(MediaDevProjectRenderRuntime.FFPROBE_ENV, "");
        }

        @Override public LocalProvider provider() { return LocalProvider.FFMPEG; }
        @Override public String kind() { return "RENDER_ENCODE_TOOLCHAIN"; }

        @Override
        public Observation observe() {
            if (ffmpeg.isBlank() || ffprobe.isBlank() || !Path.of(ffmpeg).isAbsolute() || !Path.of(ffprobe).isAbsolute()) {
                return Observation.of(State.UNAVAILABLE, "NOT_CONFIGURED");
            }
            Path ffmpegPath = Path.of(ffmpeg);
            Path ffprobePath = Path.of(ffprobe);
            if (!executable(ffmpegPath)) return Observation.of(State.UNAVAILABLE, "FFMPEG_BINARY_MISSING");
            if (!executable(ffprobePath)) return Observation.of(State.UNAVAILABLE, "FFPROBE_BINARY_MISSING");
            Observation.Builder identity = new Observation.Builder();
            long started = System.nanoTime();
            String ffmpegText;
            String ffprobeText;
            String encoders;
            try {
                ffmpegText = capture(ffmpegPath, "-version");
                ffprobeText = capture(ffprobePath, "-version");
                encoders = capture(ffmpegPath, "-hide_banner", "-encoders");
            } catch (IOException | RuntimeException failed) {
                return Observation.of(State.UNAVAILABLE, "TOOL_PROBE_FAILED");
            }
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            var ffmpegVersion = FFMPEG_VERSION.matcher(ffmpegText.lines().findFirst().orElse(""));
            var ffprobeVersion = FFMPEG_VERSION.matcher(ffprobeText.lines().findFirst().orElse(""));
            if (!ffmpegVersion.find() || !"ffmpeg".equals(ffmpegVersion.group(1))
                    || !ffprobeVersion.find() || !"ffprobe".equals(ffprobeVersion.group(1))) {
                return Observation.of(State.UNAVAILABLE, "TOOL_OUTPUT_UNRECOGNIZED");
            }
            identity.modelId = "ffmpeg-toolchain";
            identity.revision = ffmpegVersion.group(2);
            String configuration = ffmpegText.lines().filter(line -> line.startsWith("configuration:")).findFirst().orElse("");
            identity.licenseSpdx = spdxFromConfiguration(configuration);
            if ("NOASSERTION".equals(identity.licenseSpdx)) {
                return identity.build(State.NOT_ADMITTED, "TOOL_LICENSE_UNREPORTED", "");
            }
            identity.noticeRequired = true;
            identity.notice = "FFmpeg is used as a separate external process and its SPDX identifier is derived from the "
                    + "binary's own configuration line. A GPL-configured build must not be redistributed with this "
                    + "product without GPL compliance.";
            try {
                identity.digests.put("ffmpegSha256", FileDigestCache.shared().sha256(ffmpegPath));
                identity.digests.put("ffprobeSha256", FileDigestCache.shared().sha256(ffprobePath));
            } catch (IOException unreadable) {
                return identity.build(State.UNAVAILABLE, "BINARY_UNREADABLE", "");
            }
            identity.extras.put("ffmpegVersion", ffmpegVersion.group(2));
            identity.extras.put("ffprobeVersion", ffprobeVersion.group(2));
            for (String encoder : List.of("libx264", "aac", "mov_text")) {
                if (!Pattern.compile("(?m)^\\s*[VAS][.A-Z]{5}\\s+" + encoder + "\\s").matcher(encoders).find()) {
                    return identity.build(State.UNAVAILABLE, "ENCODER_UNAVAILABLE", encoder);
                }
            }
            identity.device = device("CPU", "software encoders libx264 and aac", ffmpegVersion.group(2));
            return identity.build(elapsed > SLOW_PROBE.toMillis() ? State.DEGRADED : State.READY,
                    elapsed > SLOW_PROBE.toMillis() ? "PROBE_SLOW" : "VERIFIED_AND_PROBED", "");
        }

        private static boolean executable(Path path) {
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(path);
        }

        private static String capture(Path tool, String... args) throws IOException {
            List<String> command = new ArrayList<>();
            command.add(tool.toString());
            Collections.addAll(command, args);
            BoundedProcessRunner.Result run = BoundedProcessRunner.run(command, tool.getParent(), Map.of(),
                    TOOL_PROBE_BUDGET, 1024 * 1024, 4096, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            if (!run.succeeded()) throw new IOException("tool probe failed");
            return new String(run.stdout(), StandardCharsets.UTF_8);
        }

        static String spdxFromConfiguration(String configuration) {
            if (configuration == null || !configuration.startsWith("configuration:")
                    || configuration.substring("configuration:".length()).isBlank()) return "NOASSERTION";
            if (configuration.contains("--enable-nonfree")) return "LicenseRef-FFmpeg-nonfree";
            boolean v3 = configuration.contains("--enable-version3");
            if (configuration.contains("--enable-gpl")) return v3 ? "GPL-3.0-or-later" : "GPL-2.0-or-later";
            return v3 ? "LGPL-3.0-or-later" : "LGPL-2.1-or-later";
        }
    }
}
