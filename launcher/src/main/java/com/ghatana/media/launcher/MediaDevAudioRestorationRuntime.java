package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * DEV_ONLY audio restoration and measured comparison (outside the canonical manifest/OpenAPI), journey J-07.
 *
 * <p><b>Restore.</b> One exact owner-visible PCM16 WAV version plus a bounded, typed operation set (declip, 50/60 Hz
 * dehum, FFT denoise, optional loudness normalization that is OFF unless requested) becomes a NEW immutable
 * {@code audio/wav} artifact version. The filter graph is built only from validated numbers (an argument array, a
 * cleared environment, no shell, no caller text on the command line) and run through {@link BoundedProcessRunner}
 * with a wall-clock deadline and an output-size ceiling. The source is read once and never written. Lineage records
 * the source version digest, the exact filter graph, the typed parameters and the engine version.</p>
 *
 * <p><b>Honest outcome.</b> A run whose FFmpeg process did not finish (killed, timed out, over the output ceiling)
 * is {@code AUDIO_RESTORATION_OUTCOME_UNKNOWN}: nothing is registered and the claim is released so a retry of the same
 * requestId runs again and registers exactly once (the registration is idempotent by key, and the durable request
 * ledger maps the requestId to its single output).</p>
 *
 * <p><b>Compare.</b> Measures source against restored (and against a clean reference when given): SNR, segmental SNR,
 * clipped-sample count, noise-floor level and spectral flatness, and optionally a Whisper transcript diff against the
 * clean transcript. The numbers are registered as an immutable JSON artifact. A verdict is derived from the numbers
 * only; without a reference no quality improvement is claimed.</p>
 *
 * <p>Rights: {@code Scope.PROCESSING} is re-resolved for the exact source (and reference) version on every call,
 * replays included. Honesty boundary: a restoration is an engine output with no perceptual-quality, rights, approval
 * or delivery claim.</p>
 */
public final class MediaDevAudioRestorationRuntime {
    public static final String SCHEMA_RESTORATION = "media.dev.audio-restoration.v1";
    public static final String SCHEMA_COMPARISON = "media.dev.audio-comparison.v1";
    public static final String KIND_RESTORED = "LOCAL_AUDIO_RESTORED";
    public static final String KIND_COMPARISON = "LOCAL_AUDIO_COMPARISON";
    public static final String ENV_TIMEOUT = "MEDIA_DEV_AUDIO_RESTORE_TIMEOUT_SECONDS";
    public static final String ENV_RMS_GATE = "MEDIA_DEV_AUDIO_RMS_BLOCK_GATE_BIN";
    public static final String OP_RMS_NOISE_SUPPRESSION = "media.operation.capability.media-enhance-audio-noise-suppression";
    public static final String PROFILE_RMS_BLOCK_GATE_V1 = "RMS_BLOCK_GATE_V1";
    static final String LANE_RESTORE = "audio.restore";
    static final String LANE_NOISE_SUPPRESSION = "audio.noise-suppression";
    static final String LANE_COMPARE = "audio.compare";
    static final int MAX_SOURCE_BYTES = 8 * 1024 * 1024;
    static final int MAX_COMPARISON_DOCUMENT_BYTES = 256 * 1024;
    static final int MAX_REFERENCE_TEXT_CHARS = 2000;
    static final double VERDICT_EPSILON_DB = 0.5;
    private static final Set<String> WAV_TYPES = Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave");
    private static final tools.jackson.databind.ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final List<String> LINEAGE_KEYS = List.of("restorationSchema", "comparisonSchema", "scope", "kind",
            "requestId", "source", "restored", "reference", "operations", "filterGraph", "engine", "format",
            "rightsDecision", "transcript", "note", "operationRef", "input1", "input2", "profile",
            "input2AuthorityState", "noiseOnlyFrameRange", "measurements", "provenance");

    // ---- typed operation set ----

    public record Denoise(double reductionDb, double noiseFloorDb, boolean trackNoise) {
        public Denoise {
            requireRange(reductionDb, 1, 40, "denoise.reductionDb");
            requireRange(noiseFloorDb, -80, -20, "denoise.noiseFloorDb");
        }
    }

    public record Declip(int threshold) {
        public Declip {
            if (threshold < 1 || threshold > 100) throw invalid("declip.threshold must be an integer within [1, 100]");
        }
    }

    public record Dehum(int frequencyHz) {
        public Dehum {
            if (frequencyHz != 50 && frequencyHz != 60) throw invalid("dehum.frequencyHz must be 50 or 60");
        }
    }

    public record Normalize(double targetLufs) {
        public Normalize {
            requireRange(targetLufs, -30, -10, "normalize.targetLufs");
        }
    }

    /** At least one operation; each is optional and absent means that stage does not run (normalize is off by default). */
    public record Operations(Declip declip, Dehum dehum, Denoise denoise, Normalize normalize) {
        public Operations {
            if (declip == null && dehum == null && denoise == null && normalize == null) {
                throw invalid("at least one restoration operation is required");
            }
        }

        String canonical() {
            StringBuilder out = new StringBuilder();
            if (declip != null) out.append("declip(threshold=").append(declip.threshold()).append(");");
            if (dehum != null) out.append("dehum(frequencyHz=").append(dehum.frequencyHz()).append(");");
            if (denoise != null) {
                out.append("denoise(reductionDb=").append(num(denoise.reductionDb())).append(",noiseFloorDb=")
                        .append(num(denoise.noiseFloorDb())).append(",trackNoise=").append(denoise.trackNoise()).append(");");
            }
            if (normalize != null) out.append("normalize(targetLufs=").append(num(normalize.targetLufs())).append(");");
            return out.toString();
        }

        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            if (declip != null) view.put("declip", Map.of("threshold", declip.threshold()));
            if (dehum != null) view.put("dehum", Map.of("frequencyHz", dehum.frequencyHz()));
            if (denoise != null) {
                view.put("denoise", Map.of("reductionDb", denoise.reductionDb(), "noiseFloorDb", denoise.noiseFloorDb(),
                        "trackNoise", denoise.trackNoise()));
            }
            view.put("normalize", normalize == null ? Map.of("enabled", false)
                    : Map.of("enabled", true, "targetLufs", normalize.targetLufs()));
            return view;
        }

        /**
         * Order: declip first (before any level change), then hum notches, then FFT denoise, then optional loudness.
         * Only validated numbers are formatted into the graph. The FFT denoiser delays its output by sampleRate/40
         * samples (measured on FFmpeg 7.0.2); the delay is absorbed by padding the input and trimming the start, so the
         * restored audio stays sample-aligned with the source, and a final pad/trim fixes the exact frame count.
         */
        String filterGraph(int sampleRate, long frames) {
            List<String> stages = new java.util.ArrayList<>();
            if (declip != null) {
                stages.add("adeclip=threshold=" + declip.threshold() + ":window=55:overlap=75:method=a");
            }
            if (dehum != null) {
                int f = dehum.frequencyHz();
                for (int harmonic = 1; harmonic <= 3; harmonic++) {
                    stages.add("bandreject=f=" + f * harmonic + ":t=q:w=30");
                }
            }
            if (denoise != null) {
                int delay = sampleRate / 40;
                stages.add("apad=pad_len=" + delay);
                stages.add("afftdn=nr=" + num(denoise.reductionDb()) + ":nf=" + num(denoise.noiseFloorDb()) + ":tn="
                        + (denoise.trackNoise() ? 1 : 0));
                stages.add("atrim=start_sample=" + delay);
                stages.add("asetpts=PTS-STARTPTS");
            }
            if (normalize != null) {
                stages.add("loudnorm=I=" + num(normalize.targetLufs()) + ":TP=-1.5:LRA=11");
                stages.add("aresample=" + sampleRate);
            }
            stages.add("aformat=sample_fmts=s16");
            stages.add("apad=whole_len=" + frames);
            stages.add("atrim=end_sample=" + frames);
            return String.join(",", stages);
        }
    }

    private static String num(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static void requireRange(double value, double min, double max, String name) {
        if (!Double.isFinite(value) || value < min || value > max) {
            throw invalid(name + " must be a number within [" + (long) min + ", " + (long) max + "]");
        }
    }

    private static AudioRefusedException invalid(String message) {
        return new AudioRefusedException(422, "AUDIO_PARAMETERS_INVALID", message, Map.of());
    }

    // ---- requests and results ----

    public record RestoreRequest(String requestId, String artifactId, String artifactVersionId, Operations operations) {
        public RestoreRequest {
            requestId = boundedId(requestId, "requestId");
            artifactId = boundedId(artifactId, "artifactId");
            artifactVersionId = Objects.requireNonNull(artifactVersionId, "artifactVersionId");
            Objects.requireNonNull(operations, "operations");
        }
    }

    public record NoiseInput(String artifactId, String versionId, String sourceRef, String declaredMediaType,
                             Long declaredByteLength) {
        public NoiseInput {
            artifactId = boundedId(artifactId, "input1.payload.artifactId");
            if (versionId == null || !versionId.matches("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")) {
                throw invalid("input1.payload.versionId must be a 1-128 character opaque version id");
            }
            if (sourceRef != null && (sourceRef.isBlank() || sourceRef.length() > 384)) {
                throw invalid("input1.payload.sourceRef must be 1-384 characters");
            }
            if (declaredMediaType != null && (declaredMediaType.length() > 127
                    || !declaredMediaType.matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+"))) {
                throw invalid("input1.payload.declaredMediaType must be an IANA media type");
            }
            if (declaredByteLength != null && (declaredByteLength < 0 || declaredByteLength > 2_147_483_648L)) {
                throw invalid("input1.payload.declaredByteLength is outside [0, 2147483648]");
            }
        }

        Map<String, Object> view() {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("artifactId", artifactId);
            payload.put("versionId", versionId);
            if (sourceRef != null) payload.put("sourceRef", sourceRef);
            if (declaredMediaType != null) payload.put("declaredMediaType", declaredMediaType);
            if (declaredByteLength != null) payload.put("declaredByteLength", declaredByteLength);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("artifactType", "audio-artifact");
            result.put("payload", payload);
            return result;
        }
    }

    public record NoisePolicy(String purposeRef, List<String> rightsEvidenceRefs, String consentRef,
                              String retentionPolicyRef, String policyDecisionRef) {
        public NoisePolicy {
            rightsEvidenceRefs = List.copyOf(rightsEvidenceRefs == null ? List.of() : rightsEvidenceRefs);
            if (rightsEvidenceRefs.size() > 32) throw invalid("input2.payload.rightsEvidenceRefs allows at most 32 references");
            checkRef(purposeRef, 256, "purposeRef");
            for (String ref : rightsEvidenceRefs) checkRef(ref, 256, "rightsEvidenceRefs[]");
            checkRef(consentRef, 384, "consentRef");
            checkRef(retentionPolicyRef, 384, "retentionPolicyRef");
            checkRef(policyDecisionRef, 384, "policyDecisionRef");
        }

        Map<String, Object> view() {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (purposeRef != null) payload.put("purposeRef", purposeRef);
            if (!rightsEvidenceRefs.isEmpty()) payload.put("rightsEvidenceRefs", rightsEvidenceRefs);
            if (consentRef != null) payload.put("consentRef", consentRef);
            if (retentionPolicyRef != null) payload.put("retentionPolicyRef", retentionPolicyRef);
            if (policyDecisionRef != null) payload.put("policyDecisionRef", policyDecisionRef);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("artifactType", "preservation-and-enhancement-policy");
            result.put("payload", payload);
            return result;
        }
        String canonical() { return JSON.writeValueAsString(view()); }
    }

    public record NoiseRange(long startFrame, long endFrame) {
        public NoiseRange {
            if (startFrame < 0 || endFrame <= startFrame || endFrame > 6_000_000L
                    || endFrame - startFrame > 2_000_000L) {
                throw invalid("noiseOnlyFrameRange must be a non-empty half-open span of at most 2,000,000 frames");
            }
        }
        Map<String, Object> view() { return Map.of("startFrame", startFrame, "endFrame", endFrame); }
    }

    public record NoiseParameters(NoiseRange noiseOnlyFrameRange, String profileRef) {
        public NoiseParameters {
            Objects.requireNonNull(noiseOnlyFrameRange, "noiseOnlyFrameRange");
            if (!PROFILE_RMS_BLOCK_GATE_V1.equals(profileRef)) throw invalid("profileRef must be RMS_BLOCK_GATE_V1");
        }
        Map<String, Object> view() {
            return Map.of("noiseOnlyFrameRange", noiseOnlyFrameRange.view(), "profileRef", profileRef);
        }
    }

    public record NoiseSuppressionRequest(String requestId, NoiseInput input1, NoisePolicy input2,
                                         NoiseParameters parameters) {
        public NoiseSuppressionRequest {
            requestId = boundedId(requestId, "requestId");
            Objects.requireNonNull(input1, "input1");
            Objects.requireNonNull(input2, "input2");
            Objects.requireNonNull(parameters, "parameters");
        }
    }

    public record VersionRef(String artifactId, String artifactVersionId) {
        public VersionRef {
            artifactId = boundedId(artifactId, "artifactId");
            artifactVersionId = Objects.requireNonNull(artifactVersionId, "artifactVersionId");
        }
    }

    /** Optional Whisper diff: the clean transcript is the caller's known text or Whisper over the clean reference. */
    public record TranscriptRequest(String language, String referenceText) {
        public TranscriptRequest {
            language = language == null ? "en" : language;
            if (!language.matches("[a-z]{2,3}")) throw invalid("transcript.language must be a 2-3 letter language code");
            if (referenceText != null && (referenceText.isBlank() || referenceText.length() > MAX_REFERENCE_TEXT_CHARS)) {
                throw invalid("transcript.referenceText must be 1-" + MAX_REFERENCE_TEXT_CHARS + " characters");
            }
        }
    }

    public record CompareRequest(String requestId, VersionRef source, VersionRef restored, VersionRef reference,
                                 TranscriptRequest transcript) {
        public CompareRequest {
            requestId = boundedId(requestId, "requestId");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(restored, "restored");
            if (transcript != null && reference == null && transcript.referenceText() == null) {
                throw new AudioRefusedException(422, "TRANSCRIPT_REFERENCE_REQUIRED",
                        "a transcript comparison needs a clean reference version or a known reference text", Map.of());
            }
        }
    }

    /** A registered restoration or comparison; {@code document} is the comparison report (null for a restoration). */
    public record AudioOutput(String kind, MediaArtifact artifact, Map<String, Object> lineage,
                              Map<String, Object> document, boolean replayed) { }

    public static final class AudioRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;
        AudioRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }
        public int status() { return status; }
        public String code() { return code; }
        public Map<String, Object> details() { return details; }
    }

    /** The engine did not finish; nothing was registered and a retry of the same requestId runs again. */
    public static final class AudioOutcomeUnknownException extends RuntimeException {
        private final String reason;
        AudioOutcomeUnknownException(String reason) {
            super("the local audio engine did not complete", null, false, false);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    public static final class AudioRegistrationFailedException extends IllegalStateException {
        AudioRegistrationFailedException(Throwable cause) {
            super("the audio output could not be registered as an immutable artifact", cause);
        }
    }

    public static final class AudioRequestReusedException extends IllegalStateException {
        AudioRequestReusedException() { super("requestId already used with a different audio request"); }
    }

    // ---- composition ----

    private final MediaRuntime runtime;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final RightsConsentResolver rights;
    private final MediaDevRequestLedger ledger;
    private final LocalWhisperCppSttProvider stt;
    private final MediaDevRightsRuntime derivedRightsRegistrar;
    private final Path ffmpeg;
    private final Path rmsBlockGateBinary;
    private final Duration timeout;
    private volatile Map<String, Object> engineIdentity;
    private volatile Map<String, Object> rmsBlockGateIdentity;

    MediaDevAudioRestorationRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                                    RightsConsentResolver rights, MediaDevRequestLedger ledger,
                                    LocalWhisperCppSttProvider stt, Path ffmpeg, Path rmsBlockGateBinary, Duration timeout) {
        this(runtime, registrar, rights, ledger, stt, ffmpeg, rmsBlockGateBinary, timeout, null);
    }

    MediaDevAudioRestorationRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                                    RightsConsentResolver rights, MediaDevRequestLedger ledger,
                                    LocalWhisperCppSttProvider stt, Path ffmpeg, Path rmsBlockGateBinary,
                                    Duration timeout, MediaDevRightsRuntime derivedRightsRegistrar) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.stt = stt;
        if (ffmpeg != null && !ffmpeg.isAbsolute()) throw new IllegalArgumentException("ffmpeg path must be absolute");
        this.ffmpeg = ffmpeg;
        if (rmsBlockGateBinary != null && !rmsBlockGateBinary.isAbsolute()) {
            throw new IllegalArgumentException("RMS block-gate binary path must be absolute");
        }
        this.rmsBlockGateBinary = rmsBlockGateBinary;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.derivedRightsRegistrar = derivedRightsRegistrar;
    }

    static MediaDevAudioRestorationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                                   RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        return compose(runtime, environment, rights, ledger, null);
    }

    static MediaDevAudioRestorationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
            RightsConsentResolver rights, MediaDevRequestLedger ledger, MediaDevRightsRuntime derivedRightsRegistrar) {
        String configured = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        Path ffmpeg = configured == null || configured.isBlank() ? null : Path.of(configured);
        String gateConfigured = environment.get(ENV_RMS_GATE);
        Path rmsBlockGateBinary = gateConfigured == null || gateConfigured.isBlank() ? null : Path.of(gateConfigured);
        long seconds = 60;
        String raw = environment.get(ENV_TIMEOUT);
        if (raw != null && !raw.isBlank()) {
            try {
                seconds = Long.parseLong(raw.trim());
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException(ENV_TIMEOUT + " must be an integer within [2, 300]");
            }
            if (seconds < 2 || seconds > 300) throw new IllegalArgumentException(ENV_TIMEOUT + " must be an integer within [2, 300]");
        }
        return new MediaDevAudioRestorationRuntime(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                rights, ledger, LocalWhisperCppSttProvider.fromEnvironment(environment), ffmpeg, rmsBlockGateBinary,
                Duration.ofSeconds(seconds), derivedRightsRegistrar);
    }

    // ---- status ----

    public Map<String, Object> status() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scope", "DEV_ONLY");
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("configured", ffmpeg != null);
        Map<String, Object> identity = ffmpeg == null ? null : engineIdentity();
        engine.put("ready", identity != null);
        if (identity != null) engine.putAll(identity);
        view.put("engine", engine);
        view.put("transcriptDiff", Map.of("ready", stt != null && stt.ready()));
        view.put("limits", Map.of("maxSourceBytes", MAX_SOURCE_BYTES, "deadlineSeconds", timeout.toSeconds(),
                "sampleRatesHz", List.of(MediaDevAudioWav.MIN_RATE, MediaDevAudioWav.MAX_RATE),
                "channels", MediaDevAudioWav.MAX_CHANNELS, "format", "PCM16 WAV"));
        view.put("operations", Map.of(
                "denoise", Map.of("reductionDb", List.of(1, 40), "noiseFloorDb", List.of(-80, -20), "trackNoise", "boolean"),
                "declip", Map.of("threshold", List.of(1, 100)),
                "dehum", Map.of("frequencyHz", List.of(50, 60)),
                "normalize", Map.of("targetLufs", List.of(-30, -10), "default", "OFF")));
        Map<String, Object> rmsGate = new LinkedHashMap<>();
        rmsGate.put("configured", rmsBlockGateBinary != null);
        Map<String, Object> rmsIdentity = rmsBlockGateIdentity();
        rmsGate.put("ready", rmsIdentity != null);
        rmsGate.put("profileRef", PROFILE_RMS_BLOCK_GATE_V1);
        rmsGate.put("thresholdMultiple", 2.0);
        rmsGate.put("floorGain", 0.08);
        rmsGate.put("blockFrames", 256);
        if (rmsIdentity != null) rmsGate.putAll(rmsIdentity);
        view.put("noiseSuppression", Map.copyOf(rmsGate));
        return view;
    }

    private Map<String, Object> rmsBlockGateIdentity() {
        Map<String, Object> cached = rmsBlockGateIdentity;
        if (cached != null) return cached;
        synchronized (this) {
            if (rmsBlockGateIdentity != null) return rmsBlockGateIdentity;
            if (rmsBlockGateBinary == null || !Files.isRegularFile(rmsBlockGateBinary) || !Files.isExecutable(rmsBlockGateBinary)) {
                return null;
            }
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = Files.newInputStream(rmsBlockGateBinary)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
                }
                rmsBlockGateIdentity = Map.of("name", "speech-audio-rust/audio-repair-preview",
                        "binarySha256", HexFormat.of().formatHex(digest.digest()));
                return rmsBlockGateIdentity;
            } catch (IOException | java.security.GeneralSecurityException unavailable) {
                return null;
            }
        }
    }

    /** Engine name, version line and binary digest; null when the engine cannot report its version. */
    private Map<String, Object> engineIdentity() {
        Map<String, Object> cached = engineIdentity;
        if (cached != null) return cached;
        synchronized (this) {
            if (engineIdentity != null) return engineIdentity;
            try {
                BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-version"),
                        null, Map.of(), Duration.ofSeconds(10), 16 * 1024, 4096, BoundedProcessRunner.CancellationToken.NEVER,
                        null, 0);
                if (!result.succeeded()) return null;
                String text = new String(result.stdout(), StandardCharsets.UTF_8);
                String first = text.lines().findFirst().orElse("").strip();
                if (!first.startsWith("ffmpeg version")) return null;
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = Files.newInputStream(ffmpeg)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
                }
                Map<String, Object> identity = new LinkedHashMap<>();
                identity.put("name", "ffmpeg");
                identity.put("version", first.length() > 200 ? first.substring(0, 200) : first);
                identity.put("binarySha256", HexFormat.of().formatHex(digest.digest()));
                engineIdentity = Map.copyOf(identity);
                return engineIdentity;
            } catch (IOException | java.security.GeneralSecurityException | RuntimeException unavailable) {
                return null;
            }
        }
    }

    // ---- restore ----

    /** Executes the PXD-250 fixed RMS gate through the existing artifact, rights and durable-ledger path. */
    public AudioOutput suppressNoise(MediaDevProjectRenderRuntime.RegistrationContext context,
                                     String tenantId, String principalId, NoiseSuppressionRequest request) {
        Objects.requireNonNull(request, "request");
        requireRequestContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "audio_noise_suppression", tenantId,
                () -> suppressNoiseAdmitted(context, tenantId, principalId, request));
    }

    private AudioOutput suppressNoiseAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId,
                                              NoiseSuppressionRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        Map<String, Object> engine = rmsBlockGateIdentity();
        if (engine == null) {
            throw new AudioRefusedException(503, "AUDIO_ENGINE_UNAVAILABLE",
                    "no executable prebuilt speech-audio-rust audio-repair-preview binary is configured for DEV_ONLY noise suppression",
                    Map.of("profileRef", PROFILE_RMS_BLOCK_GATE_V1));
        }
        NoiseInput input = request.input1();
        MediaArtifact source = exactOwnerVersion(tenantId, principalId, input.artifactId(), input.versionId());
        if (input.declaredMediaType() != null && !input.declaredMediaType().equalsIgnoreCase(source.contentType())) {
            throw invalid("input1.payload.declaredMediaType does not match the exact source artifact version");
        }
        if (input.declaredByteLength() != null && input.declaredByteLength() != source.sizeBytes()) {
            throw invalid("input1.payload.declaredByteLength does not match the exact source artifact version");
        }
        Resolution rightsAdmission = requireRightsAdmission(tenantId, source);
        requireWavMetadata(source);
        byte[] sourceBytes = readContent(tenantId, principalId, source);
        MediaDevAudioWav.Pcm pcm = decode(source, sourceBytes);
        NoiseRange range = request.parameters().noiseOnlyFrameRange();
        if (range.endFrame() > pcm.frames()) {
            throw new AudioRefusedException(422, "AUDIO_RANGE_OUT_OF_BOUNDS",
                    "noiseOnlyFrameRange must be within decoded PCM frames of the exact input1 version", Map.of("sourceFrames", pcm.frames()));
        }
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.audio.noise-suppression.v1",
                OP_RMS_NOISE_SUPPRESSION, source.artifactId(), source.versionId(), source.sha256(),
                input.sourceRef(), input.declaredMediaType(), input.declaredByteLength(), request.input2().canonical(),
                range.startFrame(), range.endFrame(), request.parameters().profileRef(), context.workspaceId());
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("restorationSchema", SCHEMA_RESTORATION);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND_RESTORED);
        lineage.put("requestId", request.requestId());
        lineage.put("source", ownerVersionSourceRef(source));
        lineage.put("input1", request.input1().view());
        lineage.put("input2", request.input2().view());
        lineage.put("input2AuthorityState", "NOT_EVALUATED; references are retained as request context only");
        lineage.put("operationRef", OP_RMS_NOISE_SUPPRESSION);
        lineage.put("operations", Map.of("noiseSuppression", request.parameters().view()));
        lineage.put("filterGraph", "speech-audio-rust deterministic block RMS gate");
        lineage.put("engine", engine);
        lineage.put("profile", Map.of("profileRef", PROFILE_RMS_BLOCK_GATE_V1, "thresholdMultiple", 2.0,
                "floorGain", 0.08, "blockFrames", 256));
        lineage.put("noiseOnlyFrameRange", range.view());
        lineage.put("format", Map.of("sampleRate", pcm.sampleRate(), "channels", pcm.channels(), "bitsPerSample", 16,
                "frames", pcm.frames()));
        lineage.put("rightsDecision", rightsEvidence(rightsAdmission));
        lineage.put("note", "DEV_ONLY deterministic local candidate from the exact source version. Only the host PROCESSING rights resolver admits the source; "
                + "optional input2 references are context and NOT_EVALUATED by this adapter. Caller-designated frame span was not inferred. "
                + "Measurements are signal diagnostics only and do not establish perceived improvement or quality.");
        return ledger.run(tenantId, principalId, LANE_NOISE_SUPPRESSION, request.requestId(), fingerprint,
                outputs -> replay(context, tenantId, principalId, outputs, LANE_NOISE_SUPPRESSION),
                () -> produceNoiseSuppression(context, tenantId, principalId, request, source, sourceBytes, pcm,
                        engine, lineage, rightsAdmission),
                output -> List.of(new OutputRef("candidate", output.artifact().artifactId(), output.artifact().versionId())),
                () -> new AudioRequestReusedException());
    }

    private AudioOutput produceNoiseSuppression(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                String tenantId, String principalId, NoiseSuppressionRequest request,
                                                MediaArtifact source, byte[] sourceBytes, MediaDevAudioWav.Pcm sourcePcm,
                                                Map<String, Object> engine, Map<String, Object> baseLineage,
                                                Resolution rightsAdmission) {
        NoiseCandidate candidate = runRmsBlockGate(sourceBytes, source, sourcePcm, request.parameters());
        String comment = "ghatana-media DEV_ONLY RMS_BLOCK_GATE_V1 requestId=" + request.requestId()
                + " source=sha256:" + source.sha256();
        byte[] registeredBytes = MediaDevAudioWav.write(candidate.pcm(), comment);
        String outputSha = MediaDevProjectRenderRuntime.sha256Hex(registeredBytes);
        Map<String, Object> lineage = new LinkedHashMap<>(baseLineage);
        lineage.put("measurements", candidate.measurements());
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("operationRef", OP_RMS_NOISE_SUPPRESSION);
        provenance.put("observedAt", Instant.now().toString());
        provenance.put("sourceRefs", List.of(source.artifactId() + ":" + source.versionId()));
        provenance.put("inputDigest", "sha256:" + source.sha256());
        provenance.put("outputDigest", "sha256:" + outputSha);
        provenance.put("profileRef", PROFILE_RMS_BLOCK_GATE_V1);
        lineage.put("provenance", provenance);
        revalidateRightsBeforeRegistration(tenantId, source, rightsAdmission);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "audio-restoration");
        String fileName = "noise-suppressed-" + safeName(source.artifactId()) + ".wav";
        UploadRequest upload = new UploadRequest(tenantId, principalId, fileName, "audio/wav", registeredBytes.length,
                outputSha, source.classification(), Duration.ofDays(30), metadata);
        MediaArtifact artifact = register(context, tenantId, principalId, upload, "noise-suppression",
                request.requestId(), registeredBytes, outputSha);
        return new AudioOutput("RESTORATION", artifact, lineage, null, false);
    }

    private record NoiseCandidate(MediaDevAudioWav.Pcm pcm, Map<String, Object> measurements, String rustCandidateSha256) { }

    private NoiseCandidate runRmsBlockGate(byte[] sourceBytes, MediaArtifact source, MediaDevAudioWav.Pcm sourcePcm,
                                           NoiseParameters parameters) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("media-dev-rms-gate-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path input = dir.resolve("input.wav");
            Path preview = dir.resolve("preview");
            Path sourceCopy = preview.resolve("source-original.wav");
            Path candidate = preview.resolve("candidate-denoised.wav");
            Path manifest = preview.resolve("audio-repair-preview.json");
            Files.write(input, sourceBytes);
            Files.createDirectory(preview);
            long candidateCeiling = Math.min(Integer.MAX_VALUE, source.sizeBytes() * 2L + 64 * 1024L);
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                    List.of(rmsBlockGateBinary.toString(), input.toString(), preview.toString(),
                            Long.toString(parameters.noiseOnlyFrameRange().startFrame()),
                            Long.toString(parameters.noiseOnlyFrameRange().endFrame())),
                    dir, Map.of(), timeout, 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER,
                    candidate, candidateCeiling);
            boolean signalled = result.exitCode() > 128 && result.exitCode() <= 192 || result.exitCode() < 0;
            if (result.end() != BoundedProcessRunner.End.EXITED || signalled) {
                throw new AudioOutcomeUnknownException(result.end() == BoundedProcessRunner.End.EXITED
                        ? "ENGINE_SIGNALLED" : result.end().name());
            }
            if (!result.succeeded()) {
                throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_FAILED",
                        "the fixed RMS gate rejected the source; nothing was registered", Map.of());
            }
            if (!regularFile(sourceCopy, source.sizeBytes()) || !regularFile(candidate, candidateCeiling)
                    || !regularFile(manifest, MAX_COMPARISON_DOCUMENT_BYTES)) {
                throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID",
                        "the Rust gate did not produce bounded source, candidate and manifest files", Map.of());
            }
            byte[] copiedSource = Files.readAllBytes(sourceCopy);
            if (!MediaDevProjectRenderRuntime.sha256Hex(copiedSource).equals(source.sha256())) {
                throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID",
                        "the Rust gate source copy does not match the exact input version", Map.of());
            }
            byte[] candidateBytes = Files.readAllBytes(candidate);
            String candidateSha = MediaDevProjectRenderRuntime.sha256Hex(candidateBytes);
            MediaDevAudioWav.Pcm candidatePcm;
            try {
                candidatePcm = MediaDevAudioWav.parseRustFloat32Candidate(candidateBytes);
            } catch (MediaDevAudioWav.WavException invalid) {
                throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID",
                        "the Rust gate output is not a bounded float WAV candidate", Map.of("reason", invalid.code()));
            }
            if (candidatePcm.sampleRate() != sourcePcm.sampleRate() || candidatePcm.channels() != sourcePcm.channels()
                    || candidatePcm.frames() != sourcePcm.frames()) {
                throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID",
                        "the Rust gate candidate does not preserve source shape", Map.of());
            }
            Map<String, Object> metrics = validateRmsManifest(Files.readAllBytes(manifest), input, sourceCopy, source,
                    sourcePcm, candidate, candidateSha, parameters);
            Map<String, Object> measurements = new LinkedHashMap<>();
            measurements.put("basis", "speech-audio-rust float32 candidate before canonical PCM16 artifact serialization");
            measurements.put("rustCandidateSha256", candidateSha);
            measurements.put("metrics", metrics);
            return new NoiseCandidate(candidatePcm, measurements, candidateSha);
        } catch (IOException failure) {
            throw new AudioOutcomeUnknownException("ENGINE_IO");
        } finally {
            if (dir != null) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                } catch (IOException ignored) { }
            }
        }
    }

    private static boolean regularFile(Path path, long maxBytes) throws IOException {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) > 0 && Files.size(path) <= maxBytes;
    }

    private Map<String, Object> validateRmsManifest(byte[] bytes, Path inputPath, Path sourceCopyPath,
                                                     MediaArtifact source, MediaDevAudioWav.Pcm sourcePcm,
                                                     Path candidatePath, String candidateSha,
                                                     NoiseParameters parameters) {
        if (bytes.length > MAX_COMPARISON_DOCUMENT_BYTES) {
            throw new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID", "the Rust manifest exceeds its byte ceiling", Map.of());
        }
        try {
            Map<String, Object> manifest = JSON.readValue(bytes, new tools.jackson.core.type.TypeReference<>() { });
            Map<String, Object> sourceView = mapValue(manifest.get("source"), "source");
            if (!inputPath.toString().equals(stringValue(manifest.get("input"), "input"))
                    || !sourceCopyPath.toString().equals(stringValue(sourceView.get("path"), "source.path"))
                    || !source.sha256().equals(stringValue(sourceView.get("sha256"), "source.sha256"))
                    || !Boolean.TRUE.equals(sourceView.get("exactInputCopy"))) {
                throw badManifest("the Rust manifest does not bind an exact source copy");
            }
            validateRustAudioFormat(mapValue(sourceView.get("audioFormat"), "source.audioFormat"), sourcePcm, "source");
            if (manifest.get("reference") != null || manifest.get("qualityClaim") != null) {
                throw badManifest("the PXD-250 request has no reference or quality claim");
            }
            Object rawCandidates = manifest.get("candidates");
            if (!(rawCandidates instanceof List<?> candidates) || candidates.size() != 2) {
                throw badManifest("the Rust preview must report exactly its denoise and declip candidates");
            }
            Map<String, Object> denoise = null;
            int denoiseCount = 0;
            int declipCount = 0;
            for (Object value : candidates) {
                Map<String, Object> candidate = mapValue(value, "candidate");
                if ("denoise".equals(candidate.get("operation"))) { denoise = candidate; denoiseCount++; }
                if ("declip".equals(candidate.get("operation"))) declipCount++;
            }
            if (denoiseCount != 1 || declipCount != 1 || denoise == null
                    || !candidatePath.toString().equals(stringValue(denoise.get("path"), "candidate.path"))
                    || !candidateSha.equals(stringValue(denoise.get("sha256"), "candidate.sha256"))) {
                throw badManifest("the Rust manifest candidate path or digest does not match the exact output file");
            }
            validateRustAudioFormat(mapValue(denoise.get("audioFormat"), "candidate.audioFormat"), sourcePcm, "candidate");
            Map<String, Object> candidateParameters = mapValue(denoise.get("parameters"), "candidate.parameters");
            if (!PROFILE_RMS_BLOCK_GATE_V1.equals(candidateParameters.get("profileRef"))
                    || !"block-rms-noise-gate-with-interpolated-gain".equals(candidateParameters.get("algorithm"))
                    || numberValue(candidateParameters.get("thresholdMultiple"), "thresholdMultiple") != 2.0d
                    || Math.abs(numberValue(candidateParameters.get("floorGain"), "floorGain") - 0.08d) > 1e-6d
                    || wholeValue(candidateParameters.get("blockFrames"), "blockFrames") != 256) {
                throw badManifest("the Rust candidate does not use the fixed RMS_BLOCK_GATE_V1 profile");
            }
            Map<String, Object> noiseProfile = mapValue(candidateParameters.get("noiseProfile"), "noiseProfile");
            NoiseRange expected = parameters.noiseOnlyFrameRange();
            if (wholeValue(noiseProfile.get("startInclusive"), "noiseProfile.startInclusive") != expected.startFrame()
                    || wholeValue(noiseProfile.get("endExclusive"), "noiseProfile.endExclusive") != expected.endFrame()
                    || wholeValue(noiseProfile.get("frames"), "noiseProfile.frames") != expected.endFrame() - expected.startFrame()) {
                throw badManifest("the Rust noise profile is not bound to the caller's exact half-open frame span");
            }
            Object rawRms = noiseProfile.get("rmsByChannel");
            if (!(rawRms instanceof List<?> rms) || rms.size() != sourcePcm.channels()
                    || rms.stream().anyMatch(value -> !(value instanceof Number number)
                    || !Double.isFinite(number.doubleValue()) || number.doubleValue() < 0)) {
                throw badManifest("the Rust noise profile measurements are invalid");
            }
            Map<String, Object> metrics = mapValue(denoise.get("metrics"), "candidate.metrics");
            if (metrics.get("sourceSnrDbVsReference") != null || metrics.get("snrDbVsReference") != null) {
                throw badManifest("reference SNR must remain absent because input2 contains no independent reference");
            }
            Map<String, Object> measured = new LinkedHashMap<>(metrics);
            measured.put("noiseProfile", Map.of("startInclusive", expected.startFrame(),
                    "endExclusive", expected.endFrame(), "frames", expected.endFrame() - expected.startFrame(),
                    "rmsByChannel", rms));
            return measured;
        } catch (RuntimeException failure) {
            if (failure instanceof AudioRefusedException refused) throw refused;
            throw badManifest("the Rust manifest is malformed");
        }
    }

    private static void validateRustAudioFormat(Map<String, Object> format, MediaDevAudioWav.Pcm sourcePcm, String field) {
        if (wholeValue(format.get("sampleRateHz"), field + ".sampleRateHz") != sourcePcm.sampleRate()
                || wholeValue(format.get("channels"), field + ".channels") != sourcePcm.channels()
                || wholeValue(format.get("frames"), field + ".frames") != sourcePcm.frames()
                || !"f32".equals(format.get("sampleFormat"))) {
            throw badManifest("the Rust " + field + " audio format does not match the source PCM shape");
        }
    }

    private static AudioRefusedException badManifest(String message) {
        return new AudioRefusedException(502, "AUDIO_NOISE_SUPPRESSION_OUTPUT_INVALID", message, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(field + " must be an object");
        return (Map<String, Object>) map;
    }

    private static String stringValue(Object value, String field) {
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static long wholeValue(Object value, String field) {
        if (!(value instanceof Number number) || number.doubleValue() != number.longValue()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return number.longValue();
    }

    private static double numberValue(Object value, String field) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IllegalArgumentException(field + " must be finite numeric data");
        }
        return number.doubleValue();
    }

    public AudioOutput restore(MediaDevProjectRenderRuntime.RegistrationContext context,
                               String tenantId, String principalId, RestoreRequest request) {
        Objects.requireNonNull(request, "request");
        requireRequestContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "audio_restore", tenantId,
                () -> restoreAdmitted(context, tenantId, principalId, request));
    }

    private AudioOutput restoreAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        String tenantId, String principalId, RestoreRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        if (ffmpeg == null) {
            throw new AudioRefusedException(503, "AUDIO_ENGINE_UNAVAILABLE",
                    "no absolute FFmpeg path is configured for DEV_ONLY audio restoration", Map.of());
        }
        MediaArtifact source = exactVersion(tenantId, principalId, request.artifactId(), request.artifactVersionId());
        Resolution rightsAdmission = requireRightsAdmission(tenantId, source);
        requireWavMetadata(source);
        byte[] sourceBytes = readContent(tenantId, principalId, source);
        MediaDevAudioWav.Pcm pcm = decode(source, sourceBytes);
        Map<String, Object> engine = engineIdentity();
        if (engine == null) {
            throw new AudioRefusedException(503, "AUDIO_ENGINE_UNAVAILABLE",
                    "the configured FFmpeg did not report a usable version", Map.of());
        }
        String filterGraph = request.operations().filterGraph(pcm.sampleRate(), pcm.frames());
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.audio.restore.v1", source.artifactId(),
                source.versionId(), source.sha256(), request.operations().canonical(), context.workspaceId());
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("restorationSchema", SCHEMA_RESTORATION);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND_RESTORED);
        lineage.put("requestId", request.requestId());
        lineage.put("source", sourceRef(source));
        lineage.put("operations", request.operations().view());
        lineage.put("filterGraph", filterGraph);
        lineage.put("engine", engine);
        lineage.put("format", Map.of("sampleRate", pcm.sampleRate(), "channels", pcm.channels(), "bitsPerSample", 16,
                "frames", pcm.frames()));
        lineage.put("rightsDecision", rightsEvidence(rightsAdmission));
        lineage.put("note", "Engine output for the exact source version. The source version is unchanged and remains "
                + "available. No perceptual-quality, rights, approval or delivery claim; measure with a comparison.");
        return ledger.run(tenantId, principalId, LANE_RESTORE, request.requestId(), fingerprint,
                outputs -> replay(context, tenantId, principalId, outputs, LANE_RESTORE),
                () -> produceRestoration(context, tenantId, principalId, request, source, sourceBytes, pcm,
                        filterGraph, lineage, rightsAdmission),
                output -> List.of(new OutputRef("restored", output.artifact().artifactId(), output.artifact().versionId())),
                () -> new AudioRequestReusedException());
    }

    private AudioOutput produceRestoration(MediaDevProjectRenderRuntime.RegistrationContext context,
                                           String tenantId, String principalId, RestoreRequest request, MediaArtifact source,
                                           byte[] sourceBytes, MediaDevAudioWav.Pcm pcm, String filterGraph,
                                           Map<String, Object> lineage, Resolution rightsAdmission) {
        // The registered artifact is content-addressed per tenant (unique sha256+size), so the WAV carries its own
        // provenance comment (validated request id and source digest): a second request never collides with the first.
        String provenance = "ghatana-media DEV_ONLY audio restoration requestId=" + request.requestId() + " source=sha256:" + source.sha256();
        byte[] restored = runFfmpeg(sourceBytes, filterGraph, source.sizeBytes(), provenance);
        MediaDevAudioWav.Pcm out;
        try {
            out = MediaDevAudioWav.parse(restored);
        } catch (MediaDevAudioWav.WavException invalid) {
            throw new AudioRefusedException(502, "AUDIO_RESTORATION_OUTPUT_INVALID",
                    "the engine output is not a valid PCM16 WAV; nothing was registered", Map.of());
        }
        if (out.sampleRate() != pcm.sampleRate() || out.channels() != pcm.channels() || out.frames() != pcm.frames()) {
            throw new AudioRefusedException(502, "AUDIO_RESTORATION_OUTPUT_INVALID",
                    "the engine output does not keep the source format and length; nothing was registered", Map.of());
        }
        if (MediaDevAudioMetrics.peak(pcm) > 0 && MediaDevAudioMetrics.peak(out) == 0) {
            throw new AudioRefusedException(502, "AUDIO_RESTORATION_OUTPUT_INVALID",
                    "the engine produced silence from non-silent input; nothing was registered", Map.of());
        }
        revalidateRightsBeforeRegistration(tenantId, source, rightsAdmission);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "audio-restoration");
        String sha = MediaDevProjectRenderRuntime.sha256Hex(restored);
        UploadRequest upload = new UploadRequest(tenantId, principalId, "restored-" + safeName(source.artifactId()) + ".wav",
                "audio/wav", restored.length, sha, source.classification(), Duration.ofDays(30), metadata);
        MediaArtifact artifact = register(context, tenantId, principalId, upload, "restore", request.requestId(),
                restored, sha);
        MediaDevDerivedLicenseSupport.Result derivedRights;
        try {
            derivedRights = registerRestorationDerivedRights(context, artifact, lineage, source, rightsAdmission,
                    MediaDevDerivedLicenseSupport.deadline(Duration.ofSeconds(30)));
        } catch (RuntimeException refused) {
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "restoration output was published but exact derived-rights finalization is unresolved");
        }
        Map<String, Object> responseLineage = new LinkedHashMap<>(lineage);
        responseLineage.put("derivedOutputRights", derivedRights.view());
        return new AudioOutput("RESTORATION", artifact, responseLineage, null, false);
    }

    /** Stages the source privately, runs the bounded FFmpeg graph and returns the exact output bytes. */
    private byte[] runFfmpeg(byte[] input, String filterGraph, long sourceSize, String provenance) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("media-dev-audio-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path in = dir.resolve("in.wav");
            Path out = dir.resolve("out.wav");
            Files.write(in, input);
            // Same-format, same-length output: allow the header plus a small margin, never a runaway write.
            long ceiling = sourceSize + 64 * 1024L;
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                    List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-nostats", "-i", in.toString(), "-af", filterGraph,
                            "-map_metadata", "-1", "-metadata", "comment=" + provenance, "-fflags", "+bitexact", "-flags:a", "+bitexact",
                            "-c:a", "pcm_s16le", "-f", "wav", "-y", out.toString()),
                    dir, Map.of(), timeout, 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER, out, ceiling);
            // A signalled child is reported as 128 + signal; FFmpeg's own failures are 1 or 234/255, never in that band.
            boolean signalled = result.exitCode() > 128 && result.exitCode() <= 192 || result.exitCode() < 0;
            if (result.end() != BoundedProcessRunner.End.EXITED || signalled) {
                // Killed, timed out or over the ceiling: whether the engine finished is not known; nothing is registered.
                throw new AudioOutcomeUnknownException(result.end() == BoundedProcessRunner.End.EXITED
                        ? "ENGINE_SIGNALLED" : result.end().name());
            }
            if (!result.succeeded() || !Files.isRegularFile(out) || Files.size(out) == 0) {
                throw new AudioRefusedException(502, "AUDIO_RESTORATION_FAILED",
                        "the audio engine rejected this input; nothing was registered", Map.of());
            }
            return Files.readAllBytes(out);
        } catch (IOException failure) {
            throw new AudioOutcomeUnknownException("ENGINE_IO");
        } finally {
            if (dir != null) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                } catch (IOException ignored) { }
            }
        }
    }

    // ---- compare ----

    public AudioOutput compare(String tenantId, String principalId, CompareRequest request) {
        throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
    }

    public AudioOutput compare(MediaDevProjectRenderRuntime.RegistrationContext context,
                               String tenantId, String principalId, CompareRequest request) {
        Objects.requireNonNull(request, "request");
        requireRequestContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "audio_compare", tenantId,
                () -> compareAdmitted(context, tenantId, principalId, request));
    }

    private AudioOutput compareAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        String tenantId, String principalId, CompareRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        LocalWhisperCppRunner runner = null;
        if (request.transcript() != null) {
            runner = stt == null ? null : stt.runner();
            if (runner == null) {
                throw new AudioRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                        "no verified local speech-to-text model is installed for the transcript diff", Map.of());
            }
            if (!stt.install().manifest().verifiedLanguages().contains(request.transcript().language())) {
                throw new AudioRefusedException(422, "LANGUAGE_UNSUPPORTED",
                        "this local profile has no verified qualification for language " + request.transcript().language(),
                        Map.of());
            }
        }
        MediaArtifact source = exactVersion(tenantId, principalId, request.source().artifactId(), request.source().artifactVersionId());
        MediaArtifact restored = exactVersion(tenantId, principalId, request.restored().artifactId(), request.restored().artifactVersionId());
        MediaArtifact reference = request.reference() == null ? null
                : exactVersion(tenantId, principalId, request.reference().artifactId(), request.reference().artifactVersionId());
        if (reference != null && (sameVersion(reference, source) || sameVersion(reference, restored))) {
            throw new AudioRefusedException(422, "INDEPENDENT_REFERENCE_REQUIRED",
                    "the clean reference must be a distinct immutable artifact version from both compared branches", Map.of());
        }
        requireArtifactWorkspace(context, source, LANE_COMPARE);
        requireArtifactWorkspace(context, restored, LANE_COMPARE);
        if (reference != null) requireArtifactWorkspace(context, reference, LANE_COMPARE);
        // Both the opaque source version and its digest must match the registered restoration lineage.
        if (!SCHEMA_RESTORATION.equals(restored.metadata().get("restorationSchema"))
                || !(restored.metadata().get("source") instanceof Map<?, ?> lineageSource)
                || !source.sha256().equals(lineageSource.get("sha256"))
                || !source.artifactId().equals(lineageSource.get("artifactId"))
                || !source.versionId().equals(lineageSource.get("artifactVersionId"))) {
            throw new AudioRefusedException(422, "COMPARISON_LINEAGE_MISMATCH",
                    "the restored version is not a recorded restoration of the named source version", Map.of());
        }
        Resolution sourceRights = requireRightsAdmission(tenantId, source);
        Resolution referenceRights = reference == null ? null : requireRightsAdmission(tenantId, reference);
        requireWavMetadata(source);
        requireWavMetadata(restored);
        if (reference != null) requireWavMetadata(reference);
        MediaDevAudioWav.Pcm sourcePcm = decode(tenantId, principalId, source);
        MediaDevAudioWav.Pcm restoredPcm = decode(tenantId, principalId, restored);
        MediaDevAudioWav.Pcm referencePcm = reference == null ? null : decode(tenantId, principalId, reference);
        requireSameShape(sourcePcm, restoredPcm, "source and restored");
        if (referencePcm != null) requireSameShape(sourcePcm, referencePcm, "source and reference");

        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.audio.compare.v1", source.artifactId(),
                source.versionId(), source.sha256(), restored.artifactId(), restored.versionId(),
                restored.sha256(), reference == null ? null : reference.artifactId(),
                reference == null ? null : reference.sha256(),
                request.transcript() == null ? null : request.transcript().language(),
                request.transcript() == null ? null : request.transcript().referenceText());
        final LocalWhisperCppRunner whisper = runner;
        return ledger.run(tenantId, principalId, LANE_COMPARE, request.requestId(), fingerprint,
                outputs -> replay(context, tenantId, principalId, outputs, LANE_COMPARE),
                () -> produceComparison(context, tenantId, principalId, request, source, restored, reference, sourcePcm,
                        restoredPcm, referencePcm, sourceRights, referenceRights, whisper),
                output -> List.of(new OutputRef("comparison", output.artifact().artifactId(), output.artifact().versionId())),
                () -> new AudioRequestReusedException());
    }

    private AudioOutput produceComparison(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          String tenantId, String principalId, CompareRequest request, MediaArtifact source,
                                          MediaArtifact restored, MediaArtifact reference, MediaDevAudioWav.Pcm sourcePcm,
                                          MediaDevAudioWav.Pcm restoredPcm, MediaDevAudioWav.Pcm referencePcm,
                                          Resolution sourceRights, Resolution referenceRights, LocalWhisperCppRunner whisper) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", SCHEMA_COMPARISON);
        document.put("requestId", request.requestId());
        document.put("source", sourceRef(source));
        document.put("restored", sourceRef(restored));
        if (reference != null) document.put("reference", sourceRef(reference));
        document.put("format", Map.of("sampleRate", sourcePcm.sampleRate(), "channels", sourcePcm.channels(),
                "frames", sourcePcm.frames()));
        Map<String, Object> sourceSide = side(sourcePcm, referencePcm);
        Map<String, Object> restoredSide = side(restoredPcm, referencePcm);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("source", sourceSide);
        metrics.put("restored", restoredSide);
        if (referencePcm != null) metrics.put("reference", side(referencePcm, null));
        Map<String, Object> delta = new LinkedHashMap<>();
        Double snrDelta = delta(restoredSide.get("snrDb"), sourceSide.get("snrDb"));
        Double segDelta = delta(restoredSide.get("segmentalSnrDb"), sourceSide.get("segmentalSnrDb"));
        long clippedDelta = (Long) restoredSide.get("clippedSamples") - (Long) sourceSide.get("clippedSamples");
        Double floorDelta = delta(nested(restoredSide, "noiseFloor", "rmsDbfs"), nested(sourceSide, "noiseFloor", "rmsDbfs"));
        Double flatnessDelta = delta(nested(restoredSide, "noiseFloor", "spectralFlatness"),
                nested(sourceSide, "noiseFloor", "spectralFlatness"));
        delta.put("snrDb", snrDelta);
        delta.put("segmentalSnrDb", segDelta);
        delta.put("clippedSamples", clippedDelta);
        delta.put("noiseFloorDbfs", floorDelta);
        delta.put("noiseFloorSpectralFlatness", flatnessDelta);
        metrics.put("delta", delta);
        document.put("metrics", metrics);
        Map<String, Object> verdict = verdict(snrDelta, segDelta, clippedDelta, floorDelta, referencePcm != null);
        document.put("verdict", verdict);
        Map<String, Object> transcript = new LinkedHashMap<>();
        if (request.transcript() == null) {
            transcript.put("status", "NOT_REQUESTED");
        } else {
            transcript.putAll(transcribeDiff(request.transcript(), whisper, source, restored, reference, sourcePcm,
                    restoredPcm, referencePcm, tenantId, principalId));
        }
        document.put("transcript", transcript);
        document.put("definitions", definitions());
        document.put("scope", "DEV_ONLY");
        document.put("note", "Numbers measured from decoded PCM16 samples. A verdict is derived from those numbers only; "
                + "without a clean reference no quality improvement is claimed. No perceptual-quality, rights, approval "
                + "or delivery claim.");

        byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(document);
        } catch (RuntimeException failure) {
            throw new AudioRegistrationFailedException(failure);
        }
        if (bytes.length > MAX_COMPARISON_DOCUMENT_BYTES) {
            throw new AudioRefusedException(422, "COMPARISON_LIMIT_EXCEEDED", "the comparison report exceeds its byte ceiling", Map.of());
        }
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("comparisonSchema", SCHEMA_COMPARISON);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND_COMPARISON);
        lineage.put("requestId", request.requestId());
        lineage.put("source", sourceRef(source));
        lineage.put("restored", sourceRef(restored));
        if (reference != null) lineage.put("reference", sourceRef(reference));
        lineage.put("rightsDecision", rightsEvidence(sourceRights)
                + (referenceRights == null ? "" : ";" + rightsEvidence(referenceRights)));
        lineage.put("transcript", Map.of("status", String.valueOf(transcript.get("status"))));
        // Erasure finds derived outputs through sources[]: every version this report was computed from.
        List<Map<String, Object>> derivedFrom = new java.util.ArrayList<>(List.of(sourceRef(source), sourceRef(restored)));
        if (reference != null) derivedFrom.add(sourceRef(reference));
        lineage.put("sources", derivedFrom);
        lineage.put("note", "Measured comparison report; derived data only, the compared versions are unchanged.");
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "audio-comparison");
        String sha = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        revalidateRightsBeforeRegistration(tenantId, source, sourceRights);
        if (reference != null) revalidateRightsBeforeRegistration(tenantId, reference, referenceRights);
        UploadRequest upload = new UploadRequest(tenantId, principalId, "comparison-" + safeName(restored.artifactId()) + ".json",
                "application/json", bytes.length, sha, source.classification(), Duration.ofDays(30), metadata);
        MediaArtifact artifact = register(context, tenantId, principalId, upload,
                "compare", request.requestId(), bytes, sha);
        return new AudioOutput("COMPARISON", artifact, lineage, document, false);
    }

    private Map<String, Object> side(MediaDevAudioWav.Pcm pcm, MediaDevAudioWav.Pcm reference) {
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("clippedSamples", MediaDevAudioMetrics.clippedSamples(pcm));
        side.put("peakAbs", MediaDevAudioMetrics.peak(pcm));
        side.put("rmsDbfs", finite(MediaDevAudioMetrics.rmsDbfs(pcm)));
        MediaDevAudioMetrics.NoiseFloor floor = MediaDevAudioMetrics.noiseFloor(pcm);
        Map<String, Object> floorView = null;
        if (floor != null) {
            floorView = new LinkedHashMap<>();
            floorView.put("rmsDbfs", finite(floor.rmsDbfs()));
            floorView.put("spectralFlatness", finite(floor.spectralFlatness()));
            floorView.put("frames", floor.frames());
        }
        side.put("noiseFloor", floorView);
        side.put("snrDb", reference == null ? null : finite(MediaDevAudioMetrics.snrDb(pcm, reference)));
        side.put("segmentalSnrDb", reference == null ? null : finite(MediaDevAudioMetrics.segmentalSnrDb(pcm, reference)));
        return side;
    }

    private static Double finite(Double value) {
        return value == null || value.isNaN() || value.isInfinite() ? null : value;
    }

    private static Double delta(Object after, Object before) {
        if (!(after instanceof Number a) || !(before instanceof Number b)) return null;
        return a.doubleValue() - b.doubleValue();
    }

    private static Object nested(Map<String, Object> side, String key, String leaf) {
        return side.get(key) instanceof Map<?, ?> map ? map.get(leaf) : null;
    }

    /** Verdicts come only from the numbers; without a reference the quality verdict is NOT_MEASURED. */
    static Map<String, Object> verdict(Double snrDelta, Double segDelta, long clippedDelta, Double floorDelta,
                                       boolean hasReference) {
        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("snr", level(snrDelta, VERDICT_EPSILON_DB, true));
        verdict.put("segmentalSnr", level(segDelta, VERDICT_EPSILON_DB, true));
        verdict.put("clipping", clippedDelta < 0 ? "REDUCED" : clippedDelta > 0 ? "INCREASED" : "UNCHANGED");
        verdict.put("noiseFloorLevel", floorDelta == null ? "NOT_MEASURED"
                : floorDelta <= -1.0 ? "LOWER" : floorDelta >= 1.0 ? "HIGHER" : "UNCHANGED");
        String overall;
        if (!hasReference || snrDelta == null || segDelta == null) {
            overall = "NOT_MEASURED_AGAINST_REFERENCE";
        } else if (snrDelta >= VERDICT_EPSILON_DB && segDelta >= VERDICT_EPSILON_DB) {
            overall = "IMPROVED";
        } else if (snrDelta <= -VERDICT_EPSILON_DB && segDelta <= -VERDICT_EPSILON_DB) {
            overall = "DEGRADED";
        } else if (snrDelta > -VERDICT_EPSILON_DB && segDelta > -VERDICT_EPSILON_DB
                && snrDelta < VERDICT_EPSILON_DB && segDelta < VERDICT_EPSILON_DB) {
            overall = "NO_MEASURABLE_CHANGE";
        } else {
            overall = "MIXED";
        }
        verdict.put("overall", overall);
        return verdict;
    }

    private static String level(Double delta, double epsilon, boolean higherIsBetter) {
        if (delta == null) return "NOT_MEASURED";
        if (delta >= epsilon) return higherIsBetter ? "IMPROVED" : "DEGRADED";
        if (delta <= -epsilon) return higherIsBetter ? "DEGRADED" : "IMPROVED";
        return "UNCHANGED";
    }

    private Map<String, Object> transcribeDiff(TranscriptRequest request, LocalWhisperCppRunner whisper, MediaArtifact source,
                                               MediaArtifact restored, MediaArtifact reference, MediaDevAudioWav.Pcm sourcePcm,
                                               MediaDevAudioWav.Pcm restoredPcm, MediaDevAudioWav.Pcm referencePcm,
                                               String tenantId, String principalId) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String sourceText = whisperText(whisper, readContent(tenantId, principalId, source), request.language());
            String restoredText = whisperText(whisper, readContent(tenantId, principalId, restored), request.language());
            String clean;
            String cleanFrom;
            if (request.referenceText() != null) {
                clean = request.referenceText();
                cleanFrom = "REFERENCE_TEXT";
            } else {
                clean = whisperText(whisper, readContent(tenantId, principalId, reference), request.language());
                cleanFrom = "WHISPER_ON_REFERENCE";
            }
            Double sourceWer = MediaDevAudioMetrics.wordErrorRate(clean, sourceText);
            Double restoredWer = MediaDevAudioMetrics.wordErrorRate(clean, restoredText);
            out.put("status", sourceWer == null || restoredWer == null ? "NOT_MEASURED" : "MEASURED");
            out.put("engine", "whisper.cpp/" + stt.providerVersion() + "+" + LocalWhisperCppSttProvider.MODEL_KEY);
            out.put("language", request.language());
            out.put("cleanTranscriptFrom", cleanFrom);
            out.put("cleanText", clean);
            out.put("sourceText", sourceText);
            out.put("restoredText", restoredText);
            out.put("sourceWordErrorRate", sourceWer);
            out.put("restoredWordErrorRate", restoredWer);
            if (sourceWer != null && restoredWer != null) {
                out.put("deltaWordErrorRate", restoredWer - sourceWer);
                out.put("intelligibility", restoredWer < sourceWer ? "IMPROVED"
                        : restoredWer > sourceWer ? "REGRESSED" : "UNCHANGED");
                out.put("wordsInCleanText", MediaDevAudioMetrics.words(clean).size());
            }
            return out;
        } catch (LocalSpeechException failure) {
            throw new AudioRefusedException(503, "AUDIO_TRANSCRIPT_UNAVAILABLE",
                    "the local recognizer did not complete; nothing was registered, retry the same requestId", Map.of());
        }
    }

    private static String whisperText(LocalWhisperCppRunner runner, byte[] wav, String language)
            throws LocalSpeechException {
        byte[] mono16k = PcmWav.toMono16k(wav);
        return runner.transcribe(mono16k, language, Duration.ofMinutes(5), BoundedProcessRunner.CancellationToken.NEVER)
                .text().strip();
    }

    private static Map<String, Object> definitions() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("snrDb", "10*log10(sum(ref^2)/sum((x-ref)^2)) over all samples; computed only against a supplied clean reference");
        d.put("segmentalSnrDb", "mean of per-20ms-frame SNR against the reference, each clamped to [-10, 35] dB");
        d.put("clippedSamples", "samples in a run of >=3 identical values with magnitude >= max(1024, 25% of channel peak) (flat-top plateaus)");
        d.put("noiseFloor", "quietest 10% of 1024-sample Hann frames of the mono mix: RMS in dBFS and spectral flatness "
                + "(geometric/arithmetic mean of the averaged power spectrum; 1.0 white, near 0 tonal)");
        d.put("wordErrorRate", "word edit distance to the clean transcript divided by its word count (lowercased words)");
        return d;
    }

    // ---- reopen / replay ----

    public Optional<AudioOutput> reopen(String tenantId, String principalId, String artifactId) {
        Optional<MediaArtifact> found = runtime.artifact(tenantId, principalId, artifactId);
        if (found.isEmpty()) return Optional.empty();
        MediaArtifact artifact = found.get();
        Object restoration = artifact.metadata().get("restorationSchema");
        Object comparison = artifact.metadata().get("comparisonSchema");
        if (SCHEMA_RESTORATION.equals(restoration) && "audio/wav".equals(artifact.contentType())) {
            return Optional.of(new AudioOutput("RESTORATION", artifact, lineageOf(artifact), null, true));
        }
        if (SCHEMA_COMPARISON.equals(comparison)) {
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            try {
                runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), content,
                        MAX_COMPARISON_DOCUMENT_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                byte[] bytes = content.toByteArray();
                if (bytes.length != artifact.sizeBytes()
                        || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                    throw new IllegalStateException("comparison bytes do not match the registered artifact");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> document = JSON.readValue(bytes, Map.class);
                Map<String, Object> lineage = lineageOf(artifact);
                if (!SCHEMA_COMPARISON.equals(document.get("schema"))
                        || !(document.get("requestId") instanceof String requestId) || requestId.isBlank()
                        || !requestId.equals(lineage.get("requestId"))
                        || !(document.get("source") instanceof Map<?, ?> source)
                        || !source.equals(lineage.get("source"))
                        || !(document.get("restored") instanceof Map<?, ?> restored)
                        || !restored.equals(lineage.get("restored"))
                        || !Objects.equals(document.get("reference"), lineage.get("reference"))) {
                    throw new IllegalStateException("comparison measurements do not match the registered lineage");
                }
                return Optional.of(new AudioOutput("COMPARISON", artifact, lineage, document, true));
            } catch (IOException | RuntimeException unreadable) {
                if (unreadable instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException) return Optional.empty();
                throw new AudioRegistrationFailedException(unreadable);
            }
        }
        return Optional.empty();
    }

    private AudioOutput replay(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
                               String principalId, List<OutputRef> outputs, String lane) {
        context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
        if (outputs.size() != 1) throw MediaDevRequestLedger.outputUnavailable(lane);
        OutputRef ref = outputs.getFirst();
        final Optional<MediaArtifact> currentOutput;
        try {
            currentOutput = runtime.artifact(tenantId, principalId, ref.artifactId());
        } catch (RuntimeException unavailable) {
            throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
        }
        MediaArtifact output = currentOutput
                .filter(artifact -> MediaDevRequestLedger.matchesOutput(artifact, ref))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(lane));
        requireArtifactWorkspace(context, output, lane);
        AudioOutput replayed = reopen(tenantId, principalId, ref.artifactId())
                .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), ref))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(lane));
        if (LANE_RESTORE.equals(lane) && "RESTORATION".equals(replayed.kind())) {
            return revalidateReplayDerivedRights(context, tenantId, principalId, replayed);
        }
        return replayed;
    }

    private AudioOutput revalidateReplayDerivedRights(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenantId, String principalId, AudioOutput replayed) {
        MediaOperationDeadline deadline = MediaDevDerivedLicenseSupport.deadline(Duration.ofSeconds(30));
        try {
            Map<String, Object> sourceRef = mapValue(replayed.lineage().get("source"), "source");
            String sourceId = stringValue(sourceRef.get("artifactId"), "source.artifactId");
            String sourceVersion = stringValue(sourceRef.get("artifactVersionId"), "source.artifactVersionId");
            String sourceSha = stringValue(sourceRef.get("sha256"), "source.sha256");
            MediaArtifact source = runtime.artifact(tenantId, principalId,
                    new com.ghatana.media.runtime.MediaArtifactVersionReference(sourceId, sourceVersion), deadline)
                    .filter(found -> found.sha256().equals(sourceSha))
                    .orElseThrow(() -> new MediaDevRequestLedger.OutcomeUnknownException(
                            "restoration source exact version is unavailable during rights recovery"));
            Resolution admission = rights.resolve(new ResolutionRequest(tenantId, source.artifactId(),
                    source.versionId(), source.sha256(), Scope.PROCESSING, LANE_RESTORE), deadline);
            if (!admission.admitted()) throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "restoration source PROCESSING admission is no longer current during rights recovery");
            MediaDevDerivedLicenseSupport.Result registration = registerRestorationDerivedRights(context,
                    replayed.artifact(), replayed.lineage(), source, admission, deadline);
            Map<String, Object> lineage = new LinkedHashMap<>(replayed.lineage());
            lineage.put("derivedOutputRights", registration.view());
            return new AudioOutput(replayed.kind(), replayed.artifact(), lineage, replayed.document(), true);
        } catch (RuntimeException unavailable) {
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "restoration output exists but exact derived-rights recovery is unresolved");
        }
    }

    private MediaDevDerivedLicenseSupport.Result registerRestorationDerivedRights(
            MediaDevProjectRenderRuntime.RegistrationContext context, MediaArtifact output,
            Map<String, Object> lineage, MediaArtifact source, Resolution sourceAdmission,
            MediaOperationDeadline deadline) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("requestId", lineage.get("requestId"));
        parameters.put("source", lineage.get("source"));
        parameters.put("operations", lineage.get("operations"));
        parameters.put("filterGraph", lineage.get("filterGraph"));
        parameters.put("engine", lineage.get("engine"));
        parameters.put("format", lineage.get("format"));
        String filterGraph = stringValue(lineage.get("filterGraph"), "filterGraph");
        String profile = "AUDIO_RESTORE_FILTER_" + MediaDevProjectRenderRuntime.sha256Hex(
                filterGraph.getBytes(StandardCharsets.UTF_8)).substring(0, 24);
        Map<String, Object> engine = mapValue(lineage.get("engine"), "engine");
        return MediaDevDerivedLicenseSupport.register(context, runtime, rights,
                derivedRightsRegistrar == null ? null : derivedRightsRegistrar.authority(),
                derivedRightsRegistrar, output,
                List.of(new MediaDevDerivedLicenseSupport.Input(source, sourceAdmission)), LANE_RESTORE,
                profile, "ffmpeg", MediaDevDerivedLicenseSupport.engineVersion(String.valueOf(engine.get("version"))),
                parameters, deadline);
    }

    private void requireArtifactWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                         MediaArtifact artifact, String lane) {
        final String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(artifact.tenantId(), artifact.principalId(),
                    artifact.artifactId(), artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
        }
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
        }
        if (!context.workspaceId().equals(workspaceId)) {
            throw MediaDevRequestLedger.outputUnavailable(lane);
        }
    }

    private static void requireRequestContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId, String requestId) {
        Objects.requireNonNull(context, "registration context");
        if (!tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new SecurityException("audio request does not match its server-resolved registration context");
        }
    }

    // ---- shared helpers ----

    private MediaArtifact exactVersion(String tenantId, String principalId, String artifactId, String versionId) {
        MediaArtifact found = runtime.artifact(tenantId, principalId, artifactId)
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!found.versionId().equals(versionId)) {
            throw new AudioRefusedException(409, "SOURCE_VERSION_STALE",
                    "the named version is not the current version of this artifact; reload it",
                    Map.of("requestedVersionId", versionId, "currentVersionId", found.versionId()));
        }
        return found;
    }

    private MediaArtifact exactOwnerVersion(String tenantId, String principalId, String artifactId, String versionId) {
        MediaArtifact found = runtime.artifact(tenantId, principalId, artifactId)
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!found.versionId().equals(versionId)) {
            throw new AudioRefusedException(409, "SOURCE_VERSION_STALE",
                    "the named owner-issued version is not the current version of this artifact; reload it",
                    Map.of("requestedVersionId", versionId, "currentVersionId", found.versionId()));
        }
        return found;
    }

    private MediaDevAudioWav.Pcm decode(String tenantId, String principalId, MediaArtifact artifact) {
        return decode(artifact, readContent(tenantId, principalId, artifact));
    }

    private static void requireWavMetadata(MediaArtifact artifact) {
        if (!WAV_TYPES.contains(artifact.contentType().toLowerCase(Locale.ROOT))) {
            throw new AudioRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED",
                    "audio restoration requires an audio/wav (PCM16) artifact version", Map.of());
        }
        if (artifact.sizeBytes() > MAX_SOURCE_BYTES) {
            throw new AudioRefusedException(422, "AUDIO_LIMIT_EXCEEDED", "the audio exceeds the byte ceiling",
                    Map.of("maxBytes", MAX_SOURCE_BYTES));
        }
    }

    private static MediaDevAudioWav.Pcm decode(MediaArtifact artifact, byte[] bytes) {
        if (!MediaDevProjectRenderRuntime.sha256Hex(bytes).equals(artifact.sha256())) {
            throw new AudioRefusedException(502, "SOURCE_CONTENT_DIGEST_MISMATCH",
                    "the stored bytes do not match the registered digest; nothing was processed", Map.of());
        }
        try {
            return MediaDevAudioWav.parse(bytes);
        } catch (MediaDevAudioWav.WavException refused) {
            throw new AudioRefusedException(422, refused.code(), refused.getMessage(), Map.of());
        }
    }

    private byte[] readContent(String tenantId, String principalId, MediaArtifact artifact) {
        ByteArrayOutputStream staged = new ByteArrayOutputStream((int) Math.min(artifact.sizeBytes(), MAX_SOURCE_BYTES));
        try {
            runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), staged,
                    MAX_SOURCE_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException failure) {
            throw new IllegalStateException("artifact content could not be read", failure);
        }
        return staged.toByteArray();
    }

    private static boolean sameVersion(MediaArtifact left, MediaArtifact right) {
        return left.artifactId().equals(right.artifactId()) && left.versionId().equals(right.versionId());
    }

    private static void requireSameShape(MediaDevAudioWav.Pcm a, MediaDevAudioWav.Pcm b, String what) {
        if (a.sampleRate() != b.sampleRate() || a.channels() != b.channels() || a.frames() != b.frames()) {
            throw new AudioRefusedException(422, "COMPARISON_SHAPE_MISMATCH",
                    what + " must have the same sample rate, channels and length; no alignment is guessed",
                    Map.of("what", what));
        }
    }

    private Resolution requireRightsAdmission(String tenantId, MediaArtifact artifact) {
        Resolution resolution;
        try {
            resolution = Objects.requireNonNull(rights.resolve(new ResolutionRequest(tenantId, artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(), Scope.PROCESSING, LANE_RESTORE)), "rights resolution");
        } catch (RuntimeException unavailable) {
            throw new AudioRefusedException(503, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "source rights and consent could not be resolved; no output was registered", Map.of("scope", "PROCESSING"));
        }
        switch (resolution.verdict()) {
            case ADMITTED -> { return resolution; }
            case UNAVAILABLE -> throw new AudioRefusedException(503, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "source rights and consent could not be resolved; no output was registered", Map.of("scope", "PROCESSING"));
            case DENIED -> throw denied("RIGHTS_DECISION_DENIED");
            case REVOKED -> throw denied("RIGHTS_DECISION_REVOKED");
            case STALE -> throw denied("RIGHTS_DECISION_STALE");
            case MISMATCH -> throw denied("RIGHTS_DECISION_MISMATCH");
        }
        throw new IllegalStateException("unhandled rights verdict " + resolution.verdict());
    }

    private static String rightsEvidence(Resolution resolution) {
        return "rights-attestation:" + String.join(",", resolution.attestationIds());
    }

    private void revalidateRightsBeforeRegistration(String tenantId, MediaArtifact artifact,
                                                    Resolution admittedSnapshot) {
        Resolution current = requireRightsAdmission(tenantId, artifact);
        if (!admittedSnapshot.equals(current)) {
            throw new AudioRefusedException(409, "RIGHTS_DECISION_CHANGED",
                    "the exact source version's PROCESSING admission changed during audio processing; nothing was registered",
                    Map.of("scope", "PROCESSING", "artifactId", artifact.artifactId(),
                            "artifactVersionId", artifact.versionId()));
        }
    }

    private static AudioRefusedException denied(String code) {
        return new AudioRefusedException(403, code,
                "source rights and consent do not admit this operation; no output was registered",
                Map.of("scope", "PROCESSING"));
    }

    private MediaArtifact register(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, UploadRequest upload, String lane,
                                   String requestId, byte[] bytes, String sha) {
        requireRequestContext(context, tenantId, principalId, requestId);
        // One registration per (principal, lane, requestId): a retry after an UNKNOWN run collides in the durable
        // idempotency store instead of creating a second artifact.
        String idempotencyKey = "dev-audio:" + lane + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                (tenantId + "\u0000" + principalId + "\u0000" + requestId).getBytes(StandardCharsets.UTF_8));
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            registered = registrar.register(context, upload, idempotencyKey, bytes);
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new AudioRequestReusedException();
            }
            throw new AudioRegistrationFailedException(conflict);
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException authorityFailure) {
            throw authorityFailure;
        } catch (RuntimeException failure) {
            throw new AudioRegistrationFailedException(failure);
        }
        if (!registered.artifact().sha256().equals(sha)) {
            throw new AudioRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return registered.artifact();
    }

    private static Map<String, Object> sourceRef(MediaArtifact artifact) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("artifactId", artifact.artifactId());
        ref.put("artifactVersionId", artifact.versionId());
        ref.put("sha256", artifact.sha256());
        ref.put("contentType", artifact.contentType());
        return ref;
    }

    private static Map<String, Object> ownerVersionSourceRef(MediaArtifact artifact) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("artifactId", artifact.artifactId());
        ref.put("artifactVersionId", artifact.versionId());
        ref.put("sha256", artifact.sha256());
        ref.put("contentType", artifact.contentType());
        return ref;
    }

    static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return lineage;
    }

    private static String safeName(String value) {
        String safe = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    private static String boundedId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque id");
        }
        return value;
    }

    private static void checkRef(String value, int max, String name) {
        if (value != null && (value.isBlank() || value.length() > max)) {
            throw invalid("input2.payload." + name + " must be 1-" + max + " characters");
        }
    }
}
