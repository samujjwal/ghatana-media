package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * DEV_ONLY stems, foley, mix and master (J-17 {@code media.dev.outcome-music-effects-master}).
 *
 * <p><b>Lawful inputs.</b> A stem is either (a) ORIGINAL audio Media synthesizes itself from a typed generator spec
 * (tones, chords, drum hits, noise-based foley; no model, no third-party sample; the spec is the provenance and the
 * mix re-derives the stem from it, bit for bit, to prove it is Media's own output), or (b) a user-uploaded WAV that
 * carries an ADMITTED {@code PROCESSING} rights statement resolved on every call, replays included. A missing or revoked
 * statement is a typed 403 and nothing is read or registered. No rights clearance is claimed that was not made.</p>
 * <p>Stems must be 48 kHz PCM16 unless the request explicitly selects {@code PCM_24K_TO_48K} for a mono 24 kHz
 * source. Conversion preserves the source duration, is bounded by the master frame limit, and records both PCM
 * digests and the resampler in the report.</p>
 *
 * <p><b>Master.</b> The placed stems (gain, pan, sample-exact start, linear fades) are summed in double precision and
 * landed on an integrated-loudness target under a true-peak ceiling by {@link MediaDevMasterDsp#master}; the result is a
 * stored 16-bit stereo WAV, a lossless FLAC (re-decoded by FFmpeg and compared sample for sample) and a JSON report whose
 * numbers are measured on the exact output samples, with lineage to every stem. A silent mix, an unreachable target or a
 * gain beyond the cap is a typed abstention (422), never unbounded gain.</p>
 *
 * <p><b>Exactly once.</b> The durable request ledger maps a requestId to its outputs; registration keys are derived from
 * the content request, so a run killed mid-encode is UNKNOWN until a retry (or a takeover after a launcher restart)
 * completes it with exactly one set of artifacts.</p>
 */
final class MediaDevMasterRuntime {
    static final String SCHEMA_STEM = "media.dev.stem.v1";
    static final String SCHEMA_MASTER = "media.dev.master.v1";
    static final String SCHEMA_REPORT = "media.dev.master-report.v1";
    static final String KIND_STEM = "STEM_GENERATED";
    static final String KIND_WAV = "MASTER_WAV";
    static final String KIND_FLAC = "MASTER_FLAC";
    static final String KIND_REPORT = "MASTER_REPORT";
    static final String LANE_STEM = "master.stem";
    static final String LANE_MASTER = "master.mix";
    static final int MAX_STEM_BYTES = 8 * 1024 * 1024;
    static final long MAX_AGGREGATE_BYTES = 32L * 1024 * 1024;
    static final int MAX_DOCUMENT_BYTES = 1024 * 1024;
    private static final String FLAC_VERIFICATION =
            "decoded by FFmpeg and compared sample for sample with the WAV: identical";
    private static final Set<String> MASTER_REPORT_FIELDS = Set.of(
            "schema", "scope", "specSha256", "request", "resolvedDurationFrames", "format", "stems", "sources",
            "target", "measurement", "outputs", "sourceClockEvidence", "rightsDecision", "engine", "claims");
    private static final Set<String> MASTER_SHARED_EVIDENCE_FIELDS = Set.of(
            "scope", "specSha256", "format", "stems", "sources", "target", "measurement", "rightsDecision",
            "engine", "claims");
    private static final Set<String> MASTER_OUTPUT_BASE_FIELDS = Set.of(
            "artifactId", "artifactVersionId", "canonicalRef", "sha256", "bytes", "contentType");
    private static final Duration ENCODE_TIMEOUT = Duration.ofMinutes(2);
    private static final Set<String> WAV_TYPES = Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave");
    // Map keys are sorted so every digest and stored document is independent of Map implementation and JVM instance
    // (Map.of iteration order is randomized per JVM; a restart must not change a request fingerprint or a stored report).
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(tools.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final Logger log = LoggerFactory.getLogger(MediaDevMasterRuntime.class);
    private static final List<String> LINEAGE_KEYS = List.of("stemSchema", "masterSchema", "scope", "kind", "generatorSpec",
            "generatorSpecSha256", "generator", "format", "specSha256", "stems", "sources", "parent", "siblings", "target",
            "measurement", "rightsDecision", "engine", "claims", "sourceClockId",
            "sourceClockMappingEvidenceRef", "sourceClockTicksPerSecond", "sourceDurationTicks",
            "sourceClockEvidenceRef", "sourceClockEvidence");

    /** A typed refusal with an HTTP status; carries no request content or process output. */
    static final class MasterRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;

        MasterRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }

        int status() { return status; }
        String code() { return code; }
        Map<String, Object> details() { return details; }
    }

    /** The FFmpeg encode did not finish (killed, timed out): the outcome is UNKNOWN and nothing was registered. */
    static final class MasterOutcomeUnknownException extends RuntimeException {
        MasterOutcomeUnknownException(String phase) {
            super("the " + phase + " process did not finish; the outcome is unknown", null, false, false);
        }
    }

    static final class MasterRequestReusedException extends IllegalStateException {
        MasterRequestReusedException() { super("requestId was already used with a different master request"); }
    }

    static final class MasterRegistrationFailedException extends IllegalStateException {
        MasterRegistrationFailedException(Throwable cause) {
            super("the master output could not be registered as an immutable artifact", cause);
        }
    }

    /** Exact workspace ownership could not be read for an input or registered output. */
    static final class MasterWorkspaceAuthorityUnavailableException
            extends MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException {
        private static final long serialVersionUID = 1L;

        MasterWorkspaceAuthorityUnavailableException() {
            super("the exact master artifact workspace could not be confirmed");
        }
    }

    record StemResult(MediaArtifact artifact, Map<String, Object> lineage, boolean replayed)
            implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    record MasterResult(MediaArtifact wav, MediaArtifact flac, MediaArtifact report, Map<String, Object> document,
                        boolean replayed) implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    /** A stem visible to the caller, how it was classified and what admitted it. */
    private record Resolved(MediaArtifact artifact, boolean generated, MediaDevMasterSpec.Stem generator,
                            Resolution resolution, String firstPath, boolean resample24kTo48k) { }

    private record Loaded(Resolved resolved, MediaDevAudioWav.Pcm pcm, String pcmSha256, String sourcePcmSha256) { }

    private final MediaRuntime runtime;
    private final Path ffmpeg;
    private final RightsConsentResolver rights;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final MediaDevRequestLedger ledger;
    private final MediaDevRightsRuntime derivedRightsRegistrar;
    private volatile String ffmpegVersion;

    MediaDevMasterRuntime(MediaRuntime runtime, Path ffmpeg, RightsConsentResolver rights,
                          MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger) {
        this(runtime, ffmpeg, rights, registrar, ledger, null);
    }

    MediaDevMasterRuntime(MediaRuntime runtime, Path ffmpeg, RightsConsentResolver rights,
                          MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger,
                          MediaDevRightsRuntime derivedRightsRegistrar) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (ffmpeg != null && !ffmpeg.isAbsolute()) throw new IllegalArgumentException("ffmpeg path must be absolute");
        this.ffmpeg = ffmpeg;
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.derivedRightsRegistrar = derivedRightsRegistrar;
    }

    /** Stem generation needs no external tool; the master needs the absolute FFmpeg path (never resolved through PATH). */
    static MediaDevMasterRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                         RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        return compose(runtime, environment, rights, ledger, null);
    }

    static MediaDevMasterRuntime compose(MediaRuntime runtime, Map<String, String> environment,
            RightsConsentResolver rights, MediaDevRequestLedger ledger,
            MediaDevRightsRuntime derivedRightsRegistrar) {
        String configured = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        Path ffmpeg = configured == null || configured.isBlank() ? null : Path.of(configured);
        return new MediaDevMasterRuntime(runtime, ffmpeg, rights, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                ledger, derivedRightsRegistrar);
    }

    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "DEV_ONLY");
        out.put("stemReady", true);
        out.put("masterReady", ffmpeg != null);
        out.put("stemSchema", MediaDevMasterSpec.STEM_SCHEMA);
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("sampleRateHz", MediaDevMasterSpec.RATE);
        limits.put("channels", List.of(1, 2));
        limits.put("minStemMs", MediaDevMasterSpec.MIN_STEM_MS);
        limits.put("maxStemMs", MediaDevMasterSpec.MAX_STEM_MS);
        limits.put("maxPlacements", MediaDevMasterSpec.MAX_PLACEMENTS);
        limits.put("maxMasterFrames", MediaDevMasterSpec.MAX_MASTER_FRAMES);
        limits.put("minMasterFrames", MediaDevMasterSpec.MIN_MASTER_FRAMES);
        limits.put("maxUploadedStemBytes", MAX_STEM_BYTES);
        limits.put("maxAggregateStemBytes", MAX_AGGREGATE_BYTES);
        limits.put("gainDb", List.of(MediaDevMasterSpec.MIN_GAIN_DB, MediaDevMasterSpec.MAX_GAIN_DB));
        limits.put("maxPreLimiterGainDb", MediaDevMasterDsp.MAX_PRE_GAIN_DB);
        out.put("limits", limits);
        out.put("generators", Map.of("kinds", List.of("TONE", "CHORD", "DRUM", "FOLEY"),
                "drums", List.of("KICK", "SNARE", "HAT"), "foley", List.of("FOOTSTEP", "WHOOSH", "IMPACT"),
                "origin", "ORIGINAL_PROCEDURAL_SYNTHESIS (no model, no third-party sample)"));
        out.put("target", Map.of("integratedLufs", Map.of("min", -30.0, "max", -9.0, "default", -16.0),
                "truePeakDbtp", Map.of("min", -6.0, "max", -0.1, "default", -1.0)));
        out.put("outputs", List.of("audio/wav (PCM16 stereo 48 kHz)", "audio/flac (lossless)", "application/json report"));
        out.put("rightsAuthority", Map.of("resolverId", rights.resolverId(), "ready", rights.ready(),
                "scope", Scope.PROCESSING.name(), "appliesTo", "uploaded stems"));
        return out;
    }

    // ------------------------------------------------------------------ stems

    StemResult generateStem(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, MediaDevMasterSpec.StemRequest request) {
        Objects.requireNonNull(request, "request");
        requireRequestContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "audio_stem", tenantId, () -> {
            String specSha = MediaDevProjectRenderRuntime.sha256Hex(json(request.stem().canonical()));
            String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.master.stem.v1", specSha,
                    context.workspaceId());
            return ledger.run(tenantId, principalId, LANE_STEM, request.requestId(), fingerprint,
                    outputs -> replayStem(context, tenantId, principalId, outputs),
                    () -> produceStem(context, tenantId, principalId, request.stem(), specSha),
                    result -> List.of(new OutputRef("stem", result.artifact().artifactId(), result.artifact().versionId())),
                    MasterRequestReusedException::new);
        });
    }

    private StemResult produceStem(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
                                   String principalId, MediaDevMasterSpec.Stem stem, String specSha) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        short[] pcm = MediaDevMasterDsp.synthesize(stem);
        byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, stem.channels(), pcm),
                ownerComment("original procedural stem", tenantId, principalId));
        double peak = 0;
        double energy = 0;
        for (short sample : pcm) {
            peak = Math.max(peak, Math.abs((int) sample));
            energy += (double) sample * sample;
        }
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("stemSchema", SCHEMA_STEM);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND_STEM);
        lineage.put("generatorSpec", stem.canonical());
        lineage.put("generatorSpecSha256", specSha);
        Map<String, Object> generator = new LinkedHashMap<>();
        generator.put("algorithm", MediaDevMasterDsp.SYNTH_ALGORITHM);
        generator.put("version", MediaDevMasterDsp.SYNTH_VERSION);
        generator.put("arithmetic", "StrictMath, SplitMix64 noise, 16-bit scale 32767, no dither");
        generator.put("origin", "ORIGINAL_PROCEDURAL_SYNTHESIS");
        generator.put("thirdPartyMaterial", false);
        lineage.put("generator", generator);
        lineage.put("format", Map.of("sampleRate", MediaDevMasterSpec.RATE, "channels", stem.channels(),
                "bitsPerSample", 16, "frames", stem.frames()));
        Map<String, Object> measurement = new LinkedHashMap<>();
        measurement.put("samplePeakDbfs", MediaDevMasterDsp.db(peak / 32768.0));
        measurement.put("rmsDbfs", MediaDevMasterDsp.db(Math.sqrt(energy / pcm.length) / 32768.0));
        lineage.put("measurement", measurement);
        Map<String, Object> rightsDecision = new LinkedHashMap<>();
        rightsDecision.put("kind", "ORIGINAL_PROCEDURAL_SYNTHESIS");
        rightsDecision.put("basis", "generated by Media from the recorded generator spec; contains no third-party "
                + "material, sample library or model output");
        rightsDecision.put("legalClearanceClaimed", false);
        rightsDecision.put("productionGrant", false);
        lineage.put("rightsDecision", rightsDecision);
        lineage.put("claims", "DEV_ONLY original procedural audio; no rights clearance, quality, approval or production claim");
        MediaArtifact artifact = registerOne(context, tenantId, principalId, "dev-stem:" + specSha, wav, "audio/wav",
                "stem-" + stem.kind().name().toLowerCase(Locale.ROOT) + ".wav", lineage);
        return new StemResult(artifact, lineage, false);
    }

    private StemResult replayStem(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, List<OutputRef> outputs) {
        OutputRef ref = outputs.getFirst();
        return reopenStem(context, tenantId, principalId, ref.artifactId())
                .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), ref))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_STEM));
    }

    private Optional<StemResult> reopenStem(MediaDevProjectRenderRuntime.RegistrationContext context,
                                            String tenantId, String principalId, String artifactId) {
        Optional<MediaArtifact> found = runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> SCHEMA_STEM.equals(artifact.metadata().get("stemSchema"))
                        && KIND_STEM.equals(artifact.metadata().get("kind")));
        if (found.isEmpty()) return Optional.empty();
        requireArtifactWorkspace(context, found.orElseThrow());
        return Optional.of(new StemResult(found.orElseThrow(), lineageOf(found.orElseThrow()), true));
    }

    Optional<StemResult> reopenStem(String tenantId, String principalId, String artifactId) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> SCHEMA_STEM.equals(artifact.metadata().get("stemSchema"))
                        && KIND_STEM.equals(artifact.metadata().get("kind")))
                .map(artifact -> new StemResult(artifact, lineageOf(artifact), true));
    }

    // ------------------------------------------------------------------ master

    MasterResult master(MediaDevProjectRenderRuntime.RegistrationContext context,
                        String tenantId, String principalId, MediaDevMasterSpec.Master request) {
        Objects.requireNonNull(request, "request");
        requireRequestContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "audio_master", tenantId,
                () -> masterAdmitted(context, tenantId, principalId, request));
    }

    private MasterResult masterAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        String tenantId, String principalId, MediaDevMasterSpec.Master request) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        if (ffmpeg == null) {
            throw new MasterRefusedException(503, "AUDIO_ENGINE_UNAVAILABLE",
                    "no absolute FFmpeg path is configured for the DEV_ONLY master encode", Map.of());
        }
        Map<String, Resolved> resolved = resolve(context, tenantId, principalId, request);
        List<Loaded> loaded = new ArrayList<>();
        Map<String, Loaded> byKey = new LinkedHashMap<>();
        for (Map.Entry<String, Resolved> entry : resolved.entrySet()) {
            Loaded stem = load(tenantId, principalId, entry.getValue());
            byKey.put(entry.getKey(), stem);
            loaded.add(stem);
        }
        // Frame arithmetic is exact and checked before any DSP.
        int frames = 0;
        for (int i = 0; i < request.placements().size(); i++) {
            MediaDevMasterSpec.Placement p = request.placements().get(i);
            int length = byKey.get(key(p)).pcm().frames();
            String path = "$.stems[" + i + "]";
            long end = (long) p.startFrame() + length;
            if (end > MediaDevMasterSpec.MAX_MASTER_FRAMES) {
                throw MediaDevMasterSpec.budget(path + ".startFrame", "master frames", MediaDevMasterSpec.MAX_MASTER_FRAMES, end);
            }
            if ((long) p.fadeInFrames() + p.fadeOutFrames() > length) {
                throw MediaDevMasterSpec.invalid(path + ".fadeOutFrames", "fadeInFrames + fadeOutFrames must not exceed the stem length ("
                        + length + " frames)");
            }
            frames = Math.max(frames, (int) end);
        }
        if (request.durationFrames() != null) {
            if (request.durationFrames() < frames) {
                throw new MasterRefusedException(422, "MASTER_STEM_PAST_END",
                        "a stem extends past durationFrames; nothing is trimmed implicitly",
                        Map.of("path", "$.durationFrames", "requiredFrames", frames));
            }
            frames = request.durationFrames();
        }
        if (frames < MediaDevMasterSpec.MIN_MASTER_FRAMES) {
            throw new MasterRefusedException(422, "MASTER_TOO_SHORT_TO_MEASURE",
                    "a master shorter than one 400 ms gating block has no defined integrated loudness",
                    Map.of("path", request.durationFrames() == null ? "$.stems" : "$.durationFrames",
                            "frames", frames, "minimumFrames", MediaDevMasterSpec.MIN_MASTER_FRAMES));
        }
        final int masterFrames = frames;
        Map<String, Object> canonical = request.canonical();
        canonical.put("resolvedDurationFrames", masterFrames);
        String specSha = MediaDevProjectRenderRuntime.sha256Hex(json(canonical));
        StringBuilder digests = new StringBuilder();
        for (Loaded stem : loaded) digests.append(stem.resolved().artifact().sha256()).append(';');
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.master.v1", specSha, digests.toString(),
                context.workspaceId());
        return ledger.run(tenantId, principalId, LANE_MASTER, request.requestId(), fingerprint,
                outputs -> replayMaster(context, tenantId, principalId, request.requestId(), outputs),
                () -> produceMaster(context, tenantId, principalId, request, byKey, masterFrames, specSha, fingerprint),
                result -> List.of(
                        new OutputRef("report", result.report().artifactId(), result.report().versionId()),
                        new OutputRef("wav", result.wav().artifactId(), result.wav().versionId()),
                        new OutputRef("flac", result.flac().artifactId(), result.flac().versionId())),
                MasterRequestReusedException::new);
    }

    private static String key(MediaDevMasterSpec.Placement p) {
        return p.artifactId() + "@" + p.artifactVersionId();
    }

    /** Exact visible version, type, size and origin or rights admission; no content is read before all pass. */
    private Map<String, Resolved> resolve(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          String tenantId, String principalId,
                                          MediaDevMasterSpec.Master request) {
        Map<String, MediaArtifact> exactSources = new LinkedHashMap<>();
        for (MediaDevMasterSpec.Placement placement : request.placements()) {
            if (exactSources.containsKey(key(placement))) continue;
            MediaArtifact artifact = runtime.artifact(tenantId, principalId, placement.artifactId())
                    .filter(found -> found.versionId().equals(placement.artifactVersionId()))
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            requireArtifactWorkspace(context, artifact);
            exactSources.put(key(placement), artifact);
        }
        Map<String, Resolved> out = new LinkedHashMap<>();
        long aggregate = 0;
        for (int i = 0; i < request.placements().size(); i++) {
            MediaDevMasterSpec.Placement p = request.placements().get(i);
            String path = "$.stems[" + i + "]";
            if (out.containsKey(key(p))) continue;
            MediaArtifact artifact = exactSources.get(key(p));
            if (!WAV_TYPES.contains(artifact.contentType().toLowerCase(Locale.ROOT))) {
                throw new MasterRefusedException(422, "STEM_FORMAT_NOT_SUPPORTED",
                        "a stem must be an audio/wav (PCM16) artifact version", Map.of("path", path + ".artifactId"));
            }
            if (artifact.sizeBytes() > MAX_STEM_BYTES) {
                throw MediaDevMasterSpec.budget(path + ".artifactId", "stem bytes", MAX_STEM_BYTES, artifact.sizeBytes());
            }
            aggregate += artifact.sizeBytes();
            if (aggregate > MAX_AGGREGATE_BYTES) {
                throw MediaDevMasterSpec.budget("$.stems", "aggregate stem bytes", MAX_AGGREGATE_BYTES, aggregate);
            }
            MediaDevMasterSpec.Stem generator = generatorOf(tenantId, principalId, artifact);
            if (generator != null) {
                out.put(key(p), new Resolved(artifact, true, generator, null, path, p.resample24kTo48k()));
            } else {
                out.put(key(p), new Resolved(artifact, false, null, admit(tenantId, artifact, path + ".artifactId"), path, p.resample24kTo48k()));
            }
        }
        return out;
    }

    /**
     * The generator spec when this artifact is provably Media's own procedural output: the recorded spec re-synthesizes
     * to exactly the stored digest. Metadata alone is never trusted (an upload can carry any metadata).
     */
    private static MediaDevMasterSpec.Stem generatorOf(String tenantId, String principalId, MediaArtifact artifact) {
        if (!SCHEMA_STEM.equals(artifact.metadata().get("stemSchema"))
                || !(artifact.metadata().get("generatorSpec") instanceof Map<?, ?> spec)) return null;
        try {
            MediaDevMasterSpec.Stem stem = MediaDevMasterSpec.parseStem(spec, "$");
            byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, stem.channels(),
                    MediaDevMasterDsp.synthesize(stem)), ownerComment("original procedural stem", tenantId, principalId));
            return MediaDevProjectRenderRuntime.sha256Hex(wav).equals(artifact.sha256()) ? stem : null;
        } catch (MasterRefusedException notGenerated) {
            return null;
        }
    }

    private Resolution admit(String tenantId, MediaArtifact artifact, String path) {
        Resolution resolution;
        try {
            resolution = rights.resolve(new ResolutionRequest(tenantId, artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(), Scope.PROCESSING, LANE_MASTER));
        } catch (RuntimeException failure) {
            resolution = Resolution.unavailable(rights.resolverId());
        }
        if (resolution.admitted()) return resolution;
        boolean unavailable = resolution.verdict() == Verdict.UNAVAILABLE;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("scope", "PROCESSING");
        details.put("path", path);
        details.put("artifactId", artifact.artifactId());
        details.put("verdict", resolution.verdict().name());
        details.put("reasons", resolution.reasons().stream().map(Enum::name).sorted().toList());
        throw new MasterRefusedException(unavailable ? 503 : 403,
                unavailable ? "RIGHTS_AUTHORITY_UNAVAILABLE" : "RIGHTS_NOT_ADMITTED",
                "an uploaded stem has no current PROCESSING rights and consent admission; no output was registered", details);
    }

    private Loaded load(String tenantId, String principalId, Resolved resolved) {
        MediaArtifact artifact = resolved.artifact();
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, artifact.sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), content,
                    MAX_STEM_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException unreadable) {
            throw new MasterRefusedException(503, "STEM_CONTENT_UNAVAILABLE",
                    "a stem could not be read; nothing was mixed", Map.of("path", resolved.firstPath()));
        }
        byte[] bytes = content.toByteArray();
        if (!MediaDevProjectRenderRuntime.sha256Hex(bytes).equals(artifact.sha256())) {
            throw new MasterRefusedException(502, "SOURCE_CONTENT_DIGEST_MISMATCH",
                    "the stored bytes do not match the registered digest; nothing was processed",
                    Map.of("path", resolved.firstPath()));
        }
        MediaDevAudioWav.Pcm pcm;
        try {
            pcm = MediaDevAudioWav.parse(bytes, true);
        } catch (MediaDevAudioWav.WavException refused) {
            throw new MasterRefusedException(422, "STEM_FORMAT_NOT_SUPPORTED", refused.getMessage(),
                    Map.of("path", resolved.firstPath() + ".artifactId", "reason", refused.code()));
        }
        String sourcePcmSha256 = sha256Pcm16Le(pcm.raw());
        if (resolved.resample24kTo48k()) {
            if (pcm.sampleRate() != 24_000 || pcm.channels() != 1) {
                throw new MasterRefusedException(422, "STEM_FORMAT_NOT_SUPPORTED",
                        "PCM_24K_TO_48K requires a mono 24000 Hz source",
                        Map.of("path", resolved.firstPath() + ".sampleRateConversion"));
            }
            long frames = (long) pcm.frames() * 2;
            if (frames > MediaDevMasterSpec.MAX_MASTER_FRAMES) {
                throw MediaDevMasterSpec.budget(resolved.firstPath() + ".artifactId", "stem frames",
                        MediaDevMasterSpec.MAX_MASTER_FRAMES, frames);
            }
            PcmWav.Pcm converted = PcmWav.resample(new PcmWav.Pcm(pcm.raw(), pcm.sampleRate()), MediaDevMasterSpec.RATE);
            pcm = new MediaDevAudioWav.Pcm(converted.sampleRate(), 1, converted.samples());
        } else if (pcm.sampleRate() != MediaDevMasterSpec.RATE) {
            throw new MasterRefusedException(422, "STEM_FORMAT_NOT_SUPPORTED",
                    "stems must be 48000 Hz; no resampling is applied",
                    Map.of("path", resolved.firstPath() + ".artifactId", "sampleRate", pcm.sampleRate()));
        }
        if (pcm.frames() > MediaDevMasterSpec.MAX_MASTER_FRAMES) {
            throw MediaDevMasterSpec.budget(resolved.firstPath() + ".artifactId", "stem frames",
                    MediaDevMasterSpec.MAX_MASTER_FRAMES, pcm.frames());
        }
        return new Loaded(resolved, pcm, sha256Pcm16Le(pcm.raw()), sourcePcmSha256);
    }

    private MasterResult produceMaster(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, MediaDevMasterSpec.Master request,
                                       Map<String, Loaded> loaded, int frames, String specSha, String fingerprint) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        List<MediaDevMasterDsp.Placed> placed = new ArrayList<>();
        List<Map<String, Object>> stemLineage = new ArrayList<>();
        List<MediaDevSourceClockEvidence.GeneratorSource> generatedSources = new ArrayList<>();
        for (int i = 0; i < request.placements().size(); i++) {
            MediaDevMasterSpec.Placement p = request.placements().get(i);
            Loaded stem = loaded.get(key(p));
            MediaDevAudioWav.Pcm pcm = stem.pcm();
            placed.add(new MediaDevMasterDsp.Placed(pcm.samples(), pcm.channels(), p.gainDb(), p.pan(), p.startFrame(),
                    p.fadeInFrames(), p.fadeOutFrames()));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("index", i);
            entry.putAll(MediaDevDubSupport.ref(stem.resolved().artifact()));
            entry.put("canonicalRef", MediaArtifactVersionReference.from(stem.resolved().artifact()).canonicalRef());
            entry.put("origin", stem.resolved().generated() ? "ORIGINAL_PROCEDURAL_SYNTHESIS" : "UPLOADED_WITH_PROCESSING_RIGHTS");
            if (stem.resolved().generated()) {
                Map<String, Object> generatorSpec = stem.resolved().generator().canonical();
                String generatorSpecSha256 = MediaDevProjectRenderRuntime.sha256Hex(json(generatorSpec));
                entry.put("generatorSpec", generatorSpec);
                entry.put("generatorSpecSha256", generatorSpecSha256);
                generatedSources.add(new MediaDevSourceClockEvidence.GeneratorSource(
                        stem.resolved().artifact(), stem.resolved().generator()));
            } else {
                Map<String, Object> admission = new LinkedHashMap<>();
                admission.put("scope", "PROCESSING");
                admission.put("verdict", stem.resolved().resolution().verdict().name());
                admission.put("resolverId", stem.resolved().resolution().resolverId());
                admission.put("attestationIds", stem.resolved().resolution().attestationIds());
                entry.put("rights", admission);
            }
            entry.put("channels", pcm.channels());
            entry.put("sampleRateHz", pcm.sampleRate());
            entry.put("sampleFormat", "PCM_S16LE");
            entry.put("pcmSha256", stem.pcmSha256());
            if (stem.resolved().resample24kTo48k()) {
                entry.put("sampleRateConversion", "PCM_24K_TO_48K");
                entry.put("sourceSampleRateHz", 24_000);
                entry.put("sourcePcmSha256", stem.sourcePcmSha256());
                entry.put("resampler", "PcmWav/windowed-sinc");
            }
            entry.put("channelHandling", pcm.channels() == 1 ? "MONO_PANNED_TO_STEREO" : "STEREO_BALANCED");
            entry.put("frames", pcm.frames());
            entry.put("gainDb", p.gainDb());
            entry.put("pan", p.pan());
            entry.put("startFrame", p.startFrame());
            entry.put("fadeInFrames", p.fadeInFrames());
            entry.put("fadeOutFrames", p.fadeOutFrames());
            stemLineage.add(entry);
        }
        double[][] bus = MediaDevMasterDsp.mix(placed, frames);
        MediaDevMasterDsp.Mastered mastered = MediaDevMasterDsp.master(bus[0], bus[1], request.targetLufs(), request.truePeakDbtp());
        String comment = ownerComment("master", tenantId, principalId);
        byte[] wav = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(MediaDevMasterSpec.RATE, 2, mastered.pcm()), comment);
        byte[] flac = encodeFlac(wav, mastered.pcm().length * 2, comment);

        // Distinct sources in first-use order; erasure and rights follow parent/sources to the derived outputs.
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        Map<String, Object> parent = null;
        for (Loaded stem : loaded.values()) {
            if (seen.put(stem.resolved().artifact().artifactId() + "@" + stem.resolved().artifact().versionId(), true) != null) continue;
            Map<String, Object> ref = MediaDevDubSupport.ref(stem.resolved().artifact());
            ref.put("canonicalRef", MediaArtifactVersionReference.from(stem.resolved().artifact()).canonicalRef());
            ref.put("origin", stem.resolved().generated() ? "ORIGINAL_PROCEDURAL_SYNTHESIS" : "UPLOADED_WITH_PROCESSING_RIGHTS");
            sources.add(ref);
            if (parent == null || (!stem.resolved().generated() && "ORIGINAL_PROCEDURAL_SYNTHESIS".equals(parent.get("origin")))) parent = ref;
        }
        List<String> attestations = new ArrayList<>();
        int uploaded = 0;
        int generated = 0;
        for (Loaded stem : loaded.values()) {
            if (stem.resolved().generated()) generated++;
            else {
                uploaded++;
                attestations.addAll(stem.resolved().resolution().attestationIds());
            }
        }
        Map<String, Object> rightsDecision = new LinkedHashMap<>();
        rightsDecision.put("kind", "RIGHTS_CONSENT_ATTESTATION_AND_ORIGINAL_SYNTHESIS");
        rightsDecision.put("scope", Scope.PROCESSING.name());
        rightsDecision.put("uploadedStems", uploaded);
        rightsDecision.put("attestationIds", attestations);
        rightsDecision.put("originalProceduralStems", generated);
        rightsDecision.put("legalClearanceClaimed", false);
        rightsDecision.put("productionGrant", false);

        Map<String, Object> target = Map.of("integratedLufs", request.targetLufs(), "truePeakDbtp", request.truePeakDbtp());
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("mixer", MediaDevMasterDsp.MASTER_ENGINE + "@" + MediaDevMasterDsp.MASTER_ENGINE_VERSION);
        engine.put("loudness", "ITU-R BS.1770 K-weighting, 400 ms blocks, 75% overlap, -70 LUFS and -10 LU gates");
        engine.put("truePeak", "Kaiser-windowed sinc, 8x oversampled on the 16-bit output (4x for the limiter)");
        engine.put("limiter", "look-ahead true-peak limiter, +-" + (2 * 48 + 1) + " frame window");
        engine.put("flacEncoder", ffmpegVersion());
        Map<String, Object> measurement = new LinkedHashMap<>();
        measurement.put("measuredOn", "the exact 16-bit output samples (the WAV, and the FLAC decoded back to them)");
        measurement.put("integratedLufs", mastered.integratedLufs());
        measurement.put("truePeakDbtp", mastered.truePeakDbtp());
        measurement.put("samplePeakDbfs", mastered.samplePeakDbfs());
        measurement.put("clippedSamples", mastered.clippedSamples());
        measurement.put("preLimiterGainDb", mastered.preGainDb());
        measurement.put("limiter", Map.of("maxGainReductionDb", mastered.maxReductionDb(), "limitedFrames", mastered.limitedFrames(),
                "internalCeilingDbtp", mastered.ceilingUsedDbtp()));
        measurement.put("solverIterations", mastered.iterations());
        measurement.put("mix", Map.of("integratedLufs", mastered.mixIntegratedLufs(), "samplePeakDbfs", mastered.mixSamplePeakDbfs(),
                "truePeakDbtp4x", mastered.mixTruePeakDbtp()));
        measurement.put("targetMet", Math.abs(mastered.integratedLufs() - request.targetLufs()) <= 0.25
                && mastered.truePeakDbtp() <= request.truePeakDbtp());
        Map<String, Object> format = Map.of("sampleRate", MediaDevMasterSpec.RATE, "channels", 2, "bitsPerSample", 16,
                "frames", frames, "durationSeconds", (double) frames / MediaDevMasterSpec.RATE);
        String claims = "DEV_ONLY mix and master: loudness and true peak are measured on the exact output samples; the "
                + "FLAC decodes bit-exactly to the WAV. No rights clearance beyond the recorded statements, no "
                + "perceptual-quality, approval or production claim";
        String wavSha = MediaDevProjectRenderRuntime.sha256Hex(wav);
        String flacSha = MediaDevProjectRenderRuntime.sha256Hex(flac);
        Map<String, Object> sourceClockEvidence = MediaDevSourceClockEvidence.create(
                wavSha, wav.length, frames, generatedSources);
        String sourceClockId = MediaDevSourceClockEvidence.clockId(sourceClockEvidence);
        String sourceClockEvidenceRef = MediaDevSourceClockEvidence.evidenceRef(sourceClockEvidence);

        // Rights may be revoked while the bounded mix and FLAC encode are running. Recheck the exact
        // uploaded source versions and admission snapshots before any sibling output is registered.
        revalidateUploadedStemRights(tenantId, loaded.values());

        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("masterSchema", SCHEMA_MASTER);
        shared.put("scope", "DEV_ONLY");
        shared.put("specSha256", specSha);
        shared.put("format", format);
        // Keep the exact mixer inputs and their request placement order on every output artifact.
        // The source artifact digest binds the WAV container; pcmSha256 binds the decoded sample bytes sent to DSP.
        shared.put("stems", List.copyOf(stemLineage));
        shared.put("sources", sources);
        shared.put("parent", parent);
        shared.put("target", target);
        shared.put("measurement", measurement);
        shared.put("rightsDecision", rightsDecision);
        shared.put("engine", engine);
        shared.put("claims", claims);
        String keyBase = "dev-master:" + MediaDevProjectRenderRuntime.sha256Hex(tenantId + "\u0000" + principalId + "\u0000" + fingerprint);

        Map<String, Object> wavLineage = new LinkedHashMap<>(shared);
        wavLineage.put("kind", KIND_WAV);
        wavLineage.put("sourceClockId", sourceClockId);
        wavLineage.put("sourceClockMappingEvidenceRef", sourceClockEvidenceRef);
        wavLineage.put("sourceClockTicksPerSecond", MediaDevSourceClockEvidence.PCM_RATE_HZ);
        wavLineage.put("sourceDurationTicks", frames);
        wavLineage.put("sourceClockEvidenceRef", sourceClockEvidenceRef);
        MediaArtifact wavArtifact = registerOne(context, tenantId, principalId, keyBase + ":wav", wav, "audio/wav", "master.wav", wavLineage);
        Map<String, Object> flacLineage = new LinkedHashMap<>(shared);
        flacLineage.put("kind", KIND_FLAC);
        MediaArtifact flacArtifact = registerOne(context, tenantId, principalId, keyBase + ":flac", flac, "audio/flac", "master.flac", flacLineage);

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", SCHEMA_REPORT);
        document.put("scope", "DEV_ONLY");
        document.put("specSha256", specSha);
        document.put("request", request.canonical());
        document.put("resolvedDurationFrames", frames);
        document.put("format", format);
        document.put("stems", stemLineage);
        document.put("sources", sources);
        document.put("target", target);
        document.put("measurement", measurement);
        document.put("outputs", Map.of(
                "wav", Map.of("artifactId", wavArtifact.artifactId(), "artifactVersionId", wavArtifact.versionId(),
                        "canonicalRef", MediaArtifactVersionReference.from(wavArtifact).canonicalRef(),
                        "sha256", wavSha, "bytes", wav.length, "contentType", "audio/wav"),
                "flac", Map.of("artifactId", flacArtifact.artifactId(), "artifactVersionId", flacArtifact.versionId(),
                        "sha256", flacSha, "bytes", flac.length, "contentType", "audio/flac",
                        "verification", FLAC_VERIFICATION)));
        Map<String, Object> clockReceipt = new LinkedHashMap<>(sourceClockEvidence);
        clockReceipt.put("source", MediaDevSourceClockEvidence.artifactRef(wavArtifact));
        document.put("sourceClockEvidence", Map.copyOf(clockReceipt));
        document.put("rightsDecision", rightsDecision);
        document.put("engine", engine);
        document.put("claims", claims);
        Map<String, Object> reportLineage = new LinkedHashMap<>(shared);
        reportLineage.put("kind", KIND_REPORT);
        reportLineage.put("sourceClockEvidence", Map.copyOf(clockReceipt));
        reportLineage.put("sourceClockEvidenceRef", sourceClockEvidenceRef);
        reportLineage.put("siblings", Map.of("wav", MediaDevDubSupport.ref(wavArtifact), "flac", MediaDevDubSupport.ref(flacArtifact)));
        MediaArtifact report = registerOne(context, tenantId, principalId, keyBase + ":report", json(document),
                "application/json", "master-report.json", reportLineage);
        List<MediaDevDerivedLicenseSupport.Input> derivedInputs = loaded.values().stream()
                .map(stem -> new MediaDevDerivedLicenseSupport.Input(stem.resolved().artifact(),
                        stem.resolved().generated() ? null : stem.resolved().resolution()))
                .toList();
        String profile = String.format(Locale.ROOT, "MASTER_48KHZ_STEREO_I%.2fLUFS_TP%.2fDBTP",
                request.targetLufs(), request.truePeakDbtp());
        String engineVersion = MediaDevDerivedLicenseSupport.engineVersion(
                MediaDevMasterDsp.MASTER_ENGINE_VERSION + ";" + ffmpegVersion());
        MediaOperationDeadline rightsFinalizationDeadline =
                MediaDevDerivedLicenseSupport.deadline(Duration.ofSeconds(30));
        registerDerivedOutputRights(context, wavArtifact, "WAV", derivedInputs, request, frames, specSha, profile,
                engineVersion, target, measurement, engine, rightsFinalizationDeadline);
        registerDerivedOutputRights(context, flacArtifact, "FLAC", derivedInputs, request, frames, specSha, profile,
                engineVersion, target, measurement, engine, rightsFinalizationDeadline);
        registerDerivedOutputRights(context, report, "REPORT", derivedInputs, request, frames, specSha, profile,
                engineVersion, target, measurement, engine, rightsFinalizationDeadline);
        return new MasterResult(wavArtifact, flacArtifact, report, document, false);
    }

    private void registerDerivedOutputRights(MediaDevProjectRenderRuntime.RegistrationContext context,
            MediaArtifact output, String outputFormat, List<MediaDevDerivedLicenseSupport.Input> inputs,
            MediaDevMasterSpec.Master request, int resolvedFrames, String specSha, String profile, String engineVersion,
            Map<String, Object> target, Map<String, Object> measurement, Map<String, Object> engine,
            MediaOperationDeadline deadline) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("requestId", request.requestId());
        parameters.put("specSha256", specSha);
        parameters.put("request", request.canonical());
        parameters.put("resolvedDurationFrames", resolvedFrames);
        parameters.put("target", target);
        parameters.put("measurement", measurement);
        parameters.put("engine", engine);
        parameters.put("outputFormat", outputFormat);
        try {
            MediaDevDerivedLicenseSupport.register(context, runtime, rights,
                    derivedRightsRegistrar == null ? null : derivedRightsRegistrar.authority(),
                    derivedRightsRegistrar, output, inputs,
                    LANE_MASTER, profile, "media-master-dsp+ffmpeg", engineVersion, parameters, deadline);
        } catch (MediaDevDerivedLicenseSupport.RegistrationFailure refused) {
            log.warn("DEV master derived-rights finalization unresolved code={} exceptionClass={}",
                    refused.code(), refused.getClass().getName());
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "master outputs were published but exact derived-rights finalization is unresolved");
        } catch (RuntimeException refused) {
            log.warn("DEV master derived-rights finalization unresolved code={} exceptionClass={}",
                    "UNCLASSIFIED", refused.getClass().getName());
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "master outputs were published but exact derived-rights finalization is unresolved");
        }
    }

    private void revalidateUploadedStemRights(String tenantId, Iterable<Loaded> loaded) {
        for (Loaded stem : loaded) {
            if (stem.resolved().generated()) continue;
            Resolution current = admit(tenantId, stem.resolved().artifact(), stem.resolved().firstPath()
                    + ".artifactId");
            if (!current.equals(stem.resolved().resolution())) {
                throw new MasterRefusedException(409, "RIGHTS_CHANGED",
                        "an uploaded stem's PROCESSING admission changed before output registration; nothing was registered",
                        Map.of("path", stem.resolved().firstPath() + ".artifactId",
                                "artifactId", stem.resolved().artifact().artifactId()));
            }
        }
    }

    private MasterResult replayMaster(MediaDevProjectRenderRuntime.RegistrationContext context,
                                      String tenantId, String principalId, String requestId,
                                      List<OutputRef> outputs) {
        if (outputs.size() != 3 || outputs.stream().map(OutputRef::role).distinct().count() != 3) {
            throw MediaDevRequestLedger.outputUnavailable(LANE_MASTER);
        }
        OutputRef ref = outputs.stream().filter(candidate -> candidate.role().equals("report")).findFirst()
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_MASTER));
        MasterResult result = reopenMaster(context, tenantId, principalId, ref.artifactId())
                .filter(found -> outputs.stream().allMatch(output -> switch (output.role()) {
                    case "report" -> MediaDevRequestLedger.matchesOutput(found.report(), output);
                    case "wav" -> MediaDevRequestLedger.matchesOutput(found.wav(), output);
                    case "flac" -> MediaDevRequestLedger.matchesOutput(found.flac(), output);
                    default -> false;
                }))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_MASTER));
        ensureReplayDerivedRights(context, tenantId, principalId, requestId, result);
        return result;
    }

    private void ensureReplayDerivedRights(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenantId, String principalId, String requestId, MasterResult result) {
        MediaOperationDeadline deadline = MediaDevDerivedLicenseSupport.deadline(Duration.ofSeconds(30));
        String stage = "report-read";
        try {
            Map<String, Object> document = result.document();
            stage = "report-parse";
            Map<String, Object> requestParameters = new LinkedHashMap<>(
                    object(document.get("request"), "request"));
            // The request id is the ledger key and intentionally is not part of the canonical payload saved in
            // reports. Recover it from the current ledger replay so older persisted reports remain compatible.
            requestParameters.put("requestId", requestId);
            MediaDevMasterSpec.Master request = MediaDevMasterSpec.parseMaster(requestParameters);
            String specSha = string(document.get("specSha256"), "specSha256");
            int frames = integer(document.get("resolvedDurationFrames"), "resolvedDurationFrames");
            Map<String, Object> target = object(document.get("target"), "target");
            Map<String, Object> measurement = object(document.get("measurement"), "measurement");
            Map<String, Object> engine = object(document.get("engine"), "engine");
            if (!(document.get("sources") instanceof List<?> rawSources)) {
                throw new IllegalArgumentException("master report sources are unavailable");
            }
            List<MediaDevDerivedLicenseSupport.Input> inputs = new ArrayList<>();
            for (Object rawSource : rawSources) {
                stage = "source-parse";
                Map<String, Object> source = object(rawSource, "source");
                if ("ORIGINAL_PROCEDURAL_SYNTHESIS".equals(source.get("origin"))) continue;
                String artifactId = string(source.get("artifactId"), "source.artifactId");
                String versionId = string(source.get("artifactVersionId"), "source.artifactVersionId");
                String digest = string(source.get("sha256"), "source.sha256");
                stage = "source-artifact-readback";
                MediaArtifact artifact = runtime.artifact(tenantId, principalId,
                        new com.ghatana.media.runtime.MediaArtifactVersionReference(artifactId, versionId), deadline)
                        .filter(found -> found.sha256().equals(digest))
                        .orElseThrow(() -> new IllegalStateException("master source exact version is unavailable"));
                stage = "source-rights-revalidation";
                Resolution admission = rights.resolve(new ResolutionRequest(tenantId, artifactId, versionId,
                        digest, Scope.PROCESSING, LANE_MASTER), deadline);
                if (!admission.admitted()) throw new IllegalStateException(
                        "master source PROCESSING admission is no longer current");
                inputs.add(new MediaDevDerivedLicenseSupport.Input(artifact, admission));
            }
            String profile = String.format(Locale.ROOT, "MASTER_48KHZ_STEREO_I%.2fLUFS_TP%.2fDBTP",
                    request.targetLufs(), request.truePeakDbtp());
            String engineVersion = MediaDevDerivedLicenseSupport.engineVersion(
                    MediaDevMasterDsp.MASTER_ENGINE_VERSION + ";" + string(engine.get("flacEncoder"), "engine.flacEncoder"));
            stage = "derived-rights-finalization";
            registerDerivedOutputRights(context, result.wav(), "WAV", inputs, request, frames, specSha, profile,
                    engineVersion, target, measurement, engine, deadline);
            registerDerivedOutputRights(context, result.flac(), "FLAC", inputs, request, frames, specSha, profile,
                    engineVersion, target, measurement, engine, deadline);
            registerDerivedOutputRights(context, result.report(), "REPORT", inputs, request, frames, specSha, profile,
                    engineVersion, target, measurement, engine, deadline);
        } catch (RuntimeException unresolved) {
            if (unresolved instanceof MediaDevRequestLedger.OutcomeUnknownException unknown) throw unknown;
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "master outputs exist but exact derived-rights recovery is unresolved at " + stage
                            + " (" + unresolved.getClass().getSimpleName() + ")");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(field + " must be an object");
        return (Map<String, Object>) map;
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
        return text;
    }

    private static int integer(Object value, String field) {
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return number.intValue();
    }

    private Optional<MasterResult> reopenMaster(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                String tenantId, String principalId, String reportArtifactId) {
        Optional<MediaArtifact> report = runtime.artifact(tenantId, principalId, reportArtifactId)
                .filter(artifact -> SCHEMA_MASTER.equals(artifact.metadata().get("masterSchema"))
                        && KIND_REPORT.equals(artifact.metadata().get("kind")));
        if (report.isEmpty()) return Optional.empty();
        MediaArtifact saved = report.orElseThrow();
        requireArtifactWorkspace(context, saved);
        if (!(saved.metadata().get("siblings") instanceof Map<?, ?> siblings)
                || !(saved.metadata().get("specSha256") instanceof String specSha)
                || !specSha.matches("[0-9a-f]{64}")) return Optional.empty();
        Optional<MediaArtifact> wav = sibling(context, tenantId, principalId, siblings.get("wav"), KIND_WAV, specSha);
        Optional<MediaArtifact> flac = sibling(context, tenantId, principalId, siblings.get("flac"), KIND_FLAC, specSha);
        if (wav.isEmpty() || flac.isEmpty()) return Optional.empty();

        Map<String, Object> document = readDocument(tenantId, principalId, saved);
        if (!matchesMasterReport(document, saved, wav.orElseThrow(), flac.orElseThrow(), specSha)) {
            return Optional.empty();
        }
        return Optional.of(new MasterResult(wav.orElseThrow(), flac.orElseThrow(), saved, document, true));
    }

    Optional<MasterResult> reopenMaster(String tenantId, String principalId, String reportArtifactId) {
        Optional<MediaArtifact> report = runtime.artifact(tenantId, principalId, reportArtifactId)
                .filter(artifact -> SCHEMA_MASTER.equals(artifact.metadata().get("masterSchema"))
                        && KIND_REPORT.equals(artifact.metadata().get("kind")));
        if (report.isEmpty()) return Optional.empty();
        MediaArtifact saved = report.orElseThrow();
        if (!(saved.metadata().get("siblings") instanceof Map<?, ?> siblings)
                || !(saved.metadata().get("specSha256") instanceof String specSha)
                || !specSha.matches("[0-9a-f]{64}")) return Optional.empty();
        Optional<MediaArtifact> wav = sibling(tenantId, principalId, siblings.get("wav"), KIND_WAV, specSha);
        Optional<MediaArtifact> flac = sibling(tenantId, principalId, siblings.get("flac"), KIND_FLAC, specSha);
        if (wav.isEmpty() || flac.isEmpty()) return Optional.empty();

        Map<String, Object> document = readDocument(tenantId, principalId, saved);
        if (!matchesMasterReport(document, saved, wav.orElseThrow(), flac.orElseThrow(), specSha)) {
            return Optional.empty();
        }
        return Optional.of(new MasterResult(wav.orElseThrow(), flac.orElseThrow(), saved, document, true));
    }

    private static boolean matchesMasterReport(Map<String, Object> document, MediaArtifact report,
                                               MediaArtifact wav, MediaArtifact flac, String specSha) {
        if (!MASTER_REPORT_FIELDS.equals(document.keySet()) || !SCHEMA_REPORT.equals(document.get("schema"))
                || !specSha.equals(document.get("specSha256"))) return false;

        for (String field : MASTER_SHARED_EVIDENCE_FIELDS) {
            Object value = document.get(field);
            if (!jsonEquivalent(value, report.metadata().get(field))
                    || !jsonEquivalent(value, wav.metadata().get(field))
                    || !jsonEquivalent(value, flac.metadata().get(field))) return false;
        }
        if (!jsonEquivalent(document.get("sourceClockEvidence"), report.metadata().get("sourceClockEvidence"))) {
            return false;
        }

        if (!(document.get("request") instanceof Map<?, ?> requestDocument)
                || !(document.get("resolvedDurationFrames") instanceof Number resolvedFrames)
                || !isExactWholeNumber(resolvedFrames)
                || !(document.get("format") instanceof Map<?, ?> format)
                || !(format.get("frames") instanceof Number formatFrames)
                || !isExactWholeNumber(formatFrames)
                || resolvedFrames.longValue() != formatFrames.longValue()) return false;
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestDocument.forEach((key, value) -> {
                if (!(key instanceof String name)) throw new IllegalArgumentException("request keys must be strings");
                requestBody.put(name, value);
            });
            requestBody.put("requestId", "master-readback-validation");
            MediaDevMasterSpec.Master parsed = MediaDevMasterSpec.parseMaster(requestBody);
            if (!jsonEquivalent(parsed.canonical(), requestDocument)) return false;
            Map<String, Object> canonical = parsed.canonical();
            canonical.put("resolvedDurationFrames", resolvedFrames.intValue());
            if (!specSha.equals(MediaDevProjectRenderRuntime.sha256Hex(json(canonical)))) return false;
        } catch (RuntimeException invalidRequest) {
            return false;
        }

        if (!(document.get("outputs") instanceof Map<?, ?> outputs)
                || !Set.of("wav", "flac").equals(outputs.keySet())
                || !matchesDocumentOutput(outputs.get("wav"), wav, false)
                || !matchesDocumentOutput(outputs.get("flac"), flac, true)
                || !matchesPublishedMeasurement(document, report, wav, flac)) return false;
        return true;
    }

    private static boolean matchesPublishedMeasurement(
            Map<String, Object> document, MediaArtifact report, MediaArtifact wav, MediaArtifact flac) {
        return JSON.valueToTree(document.get("measurement")).isObject()
                && jsonEquivalent(document.get("measurement"), report.metadata().get("measurement"))
                && jsonEquivalent(document.get("measurement"), wav.metadata().get("measurement"))
                && jsonEquivalent(document.get("measurement"), flac.metadata().get("measurement"));
    }

    private Optional<MediaArtifact> sibling(String tenantId, String principalId, Object ref, String kind, String specSha) {
        if (!(ref instanceof Map<?, ?> map) || !(map.get("artifactId") instanceof String id)) return Optional.empty();
        return runtime.artifact(tenantId, principalId, id)
                .filter(artifact -> matchesArtifactReference(map, artifact) && kind.equals(artifact.metadata().get("kind"))
                        && SCHEMA_MASTER.equals(artifact.metadata().get("masterSchema"))
                        && specSha.equals(artifact.metadata().get("specSha256")));
    }

    private Optional<MediaArtifact> sibling(MediaDevProjectRenderRuntime.RegistrationContext context,
                                            String tenantId, String principalId, Object ref, String kind,
                                            String specSha) {
        Optional<MediaArtifact> found = sibling(tenantId, principalId, ref, kind, specSha);
        found.ifPresent(artifact -> requireArtifactWorkspace(context, artifact));
        return found;
    }

    private static boolean matchesDocumentOutput(Object value, MediaArtifact artifact, boolean flac) {
        if (!(value instanceof Map<?, ?> ref)) return false;
        Set<String> expectedFields = flac ? Set.of("artifactId", "artifactVersionId", "sha256", "bytes",
                "contentType", "verification") : MASTER_OUTPUT_BASE_FIELDS;
        if (!expectedFields.equals(ref.keySet()) || !matchesArtifactReference(ref, artifact)
                || !artifact.contentType().equals(ref.get("contentType"))
                || !(ref.get("bytes") instanceof Number bytes)
                || !isExactWholeNumber(bytes) || bytes.longValue() != artifact.sizeBytes()) return false;
        return flac ? FLAC_VERIFICATION.equals(ref.get("verification"))
                : MediaArtifactVersionReference.from(artifact).canonicalRef().equals(ref.get("canonicalRef"));
    }

    private static boolean isExactWholeNumber(Number value) {
        try {
            new java.math.BigDecimal(value.toString()).longValueExact();
            return true;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return false;
        }
    }

    private static boolean jsonEquivalent(Object left, Object right) {
        JsonNode leftNode = JSON.valueToTree(left);
        JsonNode rightNode = JSON.valueToTree(right);
        java.util.Comparator<JsonNode> equivalentValues = (first, second) -> {
            if (first.isNumber() && second.isNumber()) return first.decimalValue().compareTo(second.decimalValue());
            return first.equals(second) ? 0 : 1;
        };
        return leftNode.equals(equivalentValues, rightNode);
    }

    private static boolean matchesArtifactReference(Map<?, ?> ref, MediaArtifact artifact) {
        return artifact.artifactId().equals(ref.get("artifactId"))
                && artifact.versionId().equals(ref.get("artifactVersionId"))
                && artifact.sha256().equals(ref.get("sha256"));
    }

    private Map<String, Object> readDocument(String tenantId, String principalId, MediaArtifact report) {
        if (report.sizeBytes() > MAX_DOCUMENT_BYTES) {
            throw new MasterRefusedException(422, "MASTER_REPORT_TOO_LARGE", "the report exceeds the byte ceiling", Map.of());
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, report.sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, report.artifactId(), report.version(), content,
                    MAX_DOCUMENT_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            byte[] bytes = content.toByteArray();
            if (bytes.length != report.sizeBytes()
                    || !report.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                throw new IOException("Stored master report bytes do not match its exact artifact");
            }
            return JSON.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) throw missing;
            throw new MasterRefusedException(422, "MASTER_REPORT_INVALID", "the stored report is not a readable JSON document", Map.of());
        }
    }

    // ------------------------------------------------------------------ encode

    static boolean hasExactFlacStreamInfo(byte[] encoded, int expectedFrames) {
        // Native FLAC starts with a marker followed by a mandatory, 34-byte STREAMINFO block.
        if (expectedFrames < 1 || encoded.length < 42
                || encoded[0] != 'f' || encoded[1] != 'L' || encoded[2] != 'a' || encoded[3] != 'C'
                || (encoded[4] & 0x7f) != 0 || encoded[5] != 0 || encoded[6] != 0 || encoded[7] != 34) {
            return false;
        }
        // STREAMINFO packs 20 rate bits, 3 channel bits, 5 sample-depth bits and 36 total-sample bits.
        long stream = ByteBuffer.wrap(encoded).getLong(18);
        long sampleRate = stream >>> 44;
        long channels = ((stream >>> 41) & 7) + 1;
        long bitsPerSample = ((stream >>> 36) & 31) + 1;
        long totalSamplesPerChannel = stream & ((1L << 36) - 1);
        return sampleRate == MediaDevMasterSpec.RATE && channels == 2 && bitsPerSample == 16
                && totalSamplesPerChannel == expectedFrames;
    }

    /** Encodes the WAV to FLAC with the real FFmpeg and requires it to decode back to exactly the same samples. */
    private byte[] encodeFlac(byte[] wav, int pcmBytes, String comment) {
        Path dir = privateTempDirectory();
        try {
            Path in = dir.resolve("in.wav");
            Path out = dir.resolve("out.flac");
            Path decoded = dir.resolve("decoded.pcm");
            Files.write(in, wav);
            long ceiling = wav.length + 1024L * 1024;
            BoundedProcessRunner.Result encode = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner",
                    "-v", "error", "-nostats", "-i", in.toString(), "-map_metadata", "-1", "-metadata", "comment=" + comment, "-c:a", "flac",
                    "-compression_level", "8", "-fflags", "+bitexact", "-flags:a", "+bitexact", "-y", out.toString()),
                    dir, Map.of(), ENCODE_TIMEOUT, 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER, out, ceiling);
            classify(encode, "encode");
            if (!Files.isRegularFile(out) || Files.size(out) == 0) {
                throw new MasterRefusedException(502, "MASTER_ENCODE_FAILED", "the FLAC encode produced no output; nothing was registered", Map.of());
            }
            BoundedProcessRunner.Result decode = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner",
                    "-v", "error", "-nostats", "-i", out.toString(), "-f", "s16le", "-acodec", "pcm_s16le", "-y", decoded.toString()),
                    dir, Map.of(), ENCODE_TIMEOUT, 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER, decoded, ceiling);
            classify(decode, "verify");
            byte[] expected = Arrays.copyOfRange(wav, 44, 44 + pcmBytes);
            if (!Files.isRegularFile(decoded) || !Arrays.equals(Files.readAllBytes(decoded), expected)) {
                throw new MasterRefusedException(502, "MASTER_ENCODE_VERIFICATION_FAILED",
                        "the FLAC does not decode to the master samples; nothing was registered", Map.of());
            }
            byte[] encoded = Files.readAllBytes(out);
            if (!hasExactFlacStreamInfo(encoded, pcmBytes / (2 * Short.BYTES))) {
                throw new MasterRefusedException(502, "MASTER_ENCODE_VERIFICATION_FAILED",
                        "the FLAC playback format or frame count does not match the master; nothing was registered", Map.of());
            }
            return encoded;
        } catch (IOException failure) {
            throw new MasterRefusedException(503, "AUDIO_ENGINE_UNAVAILABLE",
                    "the audio tools could not be run; nothing was registered", Map.of());
        } finally {
            deleteTree(dir);
        }
    }

    /** Throws unless FFmpeg exited 0. A signal exit or a timeout is UNKNOWN; any other exit is a typed failure. */
    private static void classify(BoundedProcessRunner.Result result, String phase) {
        if (result.succeeded()) return;
        boolean signalled = result.end() == BoundedProcessRunner.End.EXITED && (result.exitCode() >= 128 || result.exitCode() < 0);
        if (result.end() == BoundedProcessRunner.End.TIMED_OUT || result.end() == BoundedProcessRunner.End.CANCELLED || signalled) {
            throw new MasterOutcomeUnknownException(phase);
        }
        throw new MasterRefusedException(502, "MASTER_ENCODE_FAILED", "the " + phase + " step failed; nothing was registered", Map.of());
    }

    private String ffmpegVersion() {
        String known = ffmpegVersion;
        if (known != null) return known;
        try {
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-version"), null,
                    Map.of(), Duration.ofSeconds(20), 8192, 8192, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            String first = new String(result.stdout(), StandardCharsets.UTF_8).lines().findFirst().orElse("ffmpeg");
            known = first.length() > 120 ? first.substring(0, 120) : first;
        } catch (IOException failure) {
            known = "ffmpeg (version unavailable)";
        }
        ffmpegVersion = known;
        return known;
    }

    // ------------------------------------------------------------------ registration

    private MediaArtifact registerOne(MediaDevProjectRenderRuntime.RegistrationContext context,
                                      String tenantId, String principalId, String keyPart, byte[] bytes, String contentType,
                                      String fileName, Map<String, Object> lineage) {
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "audio-master-output");
        UploadRequest upload = new UploadRequest(tenantId, principalId, fileName, contentType, bytes.length, sha256,
                "INTERNAL", Duration.ofDays(30), metadata);
        // Content-derived key: the same request always maps to the same registration (exactly once, across retries and
        // launcher restarts); workspace is included so a changed target cannot reuse or relocate an earlier output.
        String idempotencyKey = keyPart + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + context.workspaceId());
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            registered = registrar.register(context, upload, idempotencyKey, bytes);
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException authorityFailure) {
            throw authorityFailure;
        } catch (SecurityException denied) {
            throw denied;
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new MasterRequestReusedException();
            }
            throw new MasterRegistrationFailedException(conflict);
        } catch (RuntimeException failure) {
            throw new MasterRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new MasterRegistrationFailedException(new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return artifact;
    }

    private void requireArtifactWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          MediaArtifact artifact) {
        final String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(artifact.tenantId(), artifact.principalId(),
                    artifact.artifactId(), artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new MasterWorkspaceAuthorityUnavailableException();
        }
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new MasterWorkspaceAuthorityUnavailableException();
        }
        if (!context.workspaceId().equals(workspaceId)) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
    }

    private static void requireRequestContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId, String requestId) {
        Objects.requireNonNull(context, "registration context");
        if (!tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new SecurityException("master request does not match its server-resolved registration context");
        }
    }

    /** Owner-specific comment: the store keeps one artifact per (tenant, digest, size), so two owners must not share bytes. */
    static String ownerComment(String purpose, String tenantId, String principalId) {
        return "ghatana-media DEV_ONLY " + purpose + " owner=" + MediaDevProjectRenderRuntime
                .sha256Hex(tenantId + "\u0000" + principalId).substring(0, 16);
    }

    private static byte[] json(Object value) {
        try {
            return JSON.writeValueAsBytes(value);
        } catch (RuntimeException failure) {
            throw new MasterRegistrationFailedException(failure);
        }
    }

    /** Hash the exact interleaved signed PCM16 sample codes passed to the master DSP. */
    private static String sha256Pcm16Le(short[] samples) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] chunk = new byte[8192];
            int used = 0;
            for (short sample : samples) {
                chunk[used++] = (byte) sample;
                chunk[used++] = (byte) (sample >>> 8);
                if (used == chunk.length) {
                    digest.update(chunk, 0, used);
                    used = 0;
                }
            }
            if (used > 0) digest.update(chunk, 0, used);
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 is unavailable", impossible);
        }
    }

    static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return lineage;
    }

    private static Path privateTempDirectory() {
        try {
            return Files.createTempDirectory("media-dev-master-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (IOException failure) {
            throw new IllegalStateException("private working directory could not be created", failure);
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // best effort: the directory is private (0700) under the OS temp root
        }
    }
}
