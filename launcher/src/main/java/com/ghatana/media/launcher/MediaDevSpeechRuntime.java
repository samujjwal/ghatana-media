package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.audio.video.infrastructure.cache.AudioVideoCache;
import com.ghatana.audio.video.infrastructure.cache.TranscriptionCacheService;
import com.ghatana.core.async.AsyncOperation;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.local.WebVttWriter;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.tts.local.LocalTtsException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * DEV_ONLY local speech lane (outside the canonical route manifest/OpenAPI): real Whisper large-v3-turbo
 * (whisper.cpp, MIT) speech-to-text and Kokoro-82M (Apache-2.0, no voice cloning) text-to-speech on this host,
 * per the owner decision recorded in the verified model manifests. Outputs are registered as NEW immutable artifacts
 * through the canonical idempotent upload path with lineage that names the exact source version, model weights
 * digest and runtime. The source artifact is never modified.
 *
 * <ul>
 *   <li>transcription: one exact owner-visible PCM16 WAV artifact version becomes a transcript JSON artifact and a
 *       derived WebVTT artifact. The WebVTT is an unreviewed rendering of the recognizer segments, not a caption
 *       authority;</li>
 *   <li>synthesis: text becomes a mono 24 kHz PCM16 WAV artifact using a manifest-listed Kokoro voice pack.</li>
 * </ul>
 *
 * <p>Rights are an injectable port ({@link SpeechRightsGate}). The default STT gate asks the runtime's configured
 * source-authorization authority exactly like the canonical STT admission, so an absent authority stays
 * {@code RIGHTS_AUTHORITY_UNAVAILABLE}; the default TTS policy admits only exact pinned stock packs in DEV.
 * This lane never self-approves rights or consent and makes no quality, measurement or production claim.</p>
 */
public final class MediaDevSpeechRuntime {
    public static final String SCHEMA = "media.dev.speech-output.v1";
    static final String SCHEMA_FIELD = "speechSchema";
    public static final String KIND_TRANSCRIPT = "LOCAL_STT_TRANSCRIPT";
    public static final String KIND_CAPTIONS = "LOCAL_STT_WEBVTT_UNREVIEWED";
    public static final String KIND_SYNTHESIS = "LOCAL_TTS_AUDIO";
    static final int MAX_SOURCE_BYTES = 4 * 1024 * 1024;
    /** Default Kokoro Spanish stock voice (Spanish is admitted by the owner delegate decision of 2026-11-15). */
    public static final String DEFAULT_SPANISH_VOICE = "ef_dora";
    static final String LANE_TRANSCRIBE = "speech.transcribe";
    static final String LANE_SYNTHESIZE = "speech.synthesize";
    private static final Set<String> WAV_TYPES = Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave");
    private static final List<String> LINEAGE_KEYS = List.of("speechSchema", "scope", "kind", "requestId", "engine",
            "source", "sourceClockEvidence", "language", "locale", "model", "runtime", "rightsDecision", "voice", "speakingRate", "inputTextSha256",
            "inputTextChars", "audio", "cueCount", "transcriptArtifactId", "transcript", "cacheSourceAuthorization", "note");

    /** Which speech operation a rights decision is requested for. */
    public enum Operation { SPEECH_TO_TEXT, TEXT_TO_SPEECH }

    /** Injectable rights/consent port. An implementation must not approve on its own authority in production. */
    public interface SpeechRightsGate {
        enum Outcome { ALLOWED, DENIED, UNAVAILABLE }

        record Decision(Outcome outcome, String code, String evidenceRef) {
            public Decision {
                Objects.requireNonNull(outcome, "outcome");
                code = code == null ? "" : code;
                evidenceRef = evidenceRef == null ? "" : evidenceRef;
            }
            public static Decision unavailable() {
                return new Decision(Outcome.UNAVAILABLE, "RIGHTS_AUTHORITY_UNAVAILABLE", "");
            }
        }

        /** {@code source} is the exact source artifact for STT and null for synthesis from request text. */
        Decision authorize(String tenantId, String principalId, Operation operation, MediaArtifact source);

        /** A generic speech decision cannot authorize an exact stock pack. */
        default Decision authorizeStock(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        LocalModelInstall install, String voice, String locale, String purpose) {
            return Decision.unavailable();
        }

        static SpeechRightsGate unavailable() { return (tenant, principal, operation, source) -> Decision.unavailable(); }
    }

    public record TranscribeRequest(String requestId, String artifactId, String artifactVersionId, String language) {
        public TranscribeRequest {
            requestId = boundedId(requestId, "requestId");
            artifactId = Objects.requireNonNull(artifactId, "artifactId");
            artifactVersionId = Objects.requireNonNull(artifactVersionId, "artifactVersionId");
            language = language == null || language.isBlank() ? "en" : language;
            if (!language.matches("[a-z]{2,3}")) throw new IllegalArgumentException("language must be a 2-3 letter tag");
        }
    }

    /** One exact artifact version named as a voice or likeness reference (never an unqualified artifact id). */
    public record ArtifactVersionRef(String artifactId, String artifactVersionId) {
        public ArtifactVersionRef {
            artifactId = Objects.requireNonNull(artifactId, "artifactId");
            artifactVersionId = Objects.requireNonNull(artifactVersionId, "artifactVersionId");
        }
    }

    /**
     * Synthesis input: text, one manifest-listed stock voice, a BCP-47 locale and optional reference inputs. The
     * reference inputs exist only so a clone attempt is refused truthfully: they are gated by the confirmed
     * {@code VOICE_OR_LIKENESS_USE} statement and, even when that is admitted, refused as unsupported.
     */
    public record SynthesizeRequest(String requestId, String text, String voice, double speakingRate, String locale,
                                    ArtifactVersionRef voiceReference, ArtifactVersionRef likenessReference) {
        public SynthesizeRequest {
            requestId = boundedId(requestId, "requestId");
            if (text == null || text.isBlank() || text.length() > LocalKokoroSynthesizer.MAX_TEXT_CHARS) {
                throw new IllegalArgumentException("text must be 1-" + LocalKokoroSynthesizer.MAX_TEXT_CHARS
                        + " characters");
            }
            if (!Double.isFinite(speakingRate) || speakingRate < 0.5 || speakingRate > 2.0) {
                throw new IllegalArgumentException("speakingRate must be within [0.5, 2.0]");
            }
            locale = locale == null || locale.isBlank() ? "en" : locale;
            if (!locale.matches("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8}){0,3}")) {
                throw new IllegalArgumentException("locale must be a BCP-47 language tag");
            }
            voice = voice == null || voice.isBlank() ? defaultVoiceFor(locale) : voice;
        }

        /** Default stock voice of a locale's primary language (Spanish: ef_dora, everything else: the English default). */
        static String defaultVoiceFor(String locale) {
            return "es".equalsIgnoreCase(locale.split("[-_]", 2)[0]) ? DEFAULT_SPANISH_VOICE
                    : LocalKokoroTtsProvider.DEFAULT_VOICE;
        }

        public SynthesizeRequest(String requestId, String text, String voice, double speakingRate) {
            this(requestId, text, voice, speakingRate, null, null, null);
        }

        /** Primary language subtag, lower case ("en-US" becomes "en"). */
        String language() { return locale.split("[-_]", 2)[0].toLowerCase(Locale.ROOT); }
    }

    /** Durable view of a registered speech output, reconstructible from the artifact alone after restart. */
    public record SpeechOutput(MediaArtifact artifact, Map<String, Object> lineage, boolean replayed) { }

    public record TranscriptionResult(SpeechOutput transcript, SpeechOutput captions, String text, int cueCount) { }

    /** Typed refusal. {@code code} is surfaced to the caller; no tool output or content is carried. */
    public static final class SpeechRefusedException extends RuntimeException {
        private final String code;
        private final int status;
        private final Map<String, Object> details;
        private final boolean noEffect;
        SpeechRefusedException(int status, String code, String message) { this(status, code, message, Map.of()); }
        SpeechRefusedException(int status, String code, String message, Map<String, Object> details) {
            this(status, code, message, details, false);
        }
        SpeechRefusedException(int status, String code, String message, Map<String, Object> details, boolean noEffect) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
            this.noEffect = noEffect;
        }
        public int status() { return status; }
        public String code() { return code; }
        public Map<String, Object> details() { return details; }
        boolean noEffect() { return noEffect; }
    }

    public static final class SpeechRequestReusedException extends IllegalStateException {
        SpeechRequestReusedException(Throwable cause) {
            super("speech requestId was already used for a different request", cause);
        }
    }

    public static final class SpeechRegistrationFailedException extends IllegalStateException {
        SpeechRegistrationFailedException(Throwable cause) {
            super("speech output could not be registered as an immutable artifact", cause);
        }
    }

    private static final tools.jackson.databind.ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private final MediaRuntime runtime;
    private final MediaDevSpeechReadAdmission synthesisStreamReads =
            new MediaDevSpeechReadAdmission(2, Duration.ofSeconds(60));
    // Bound queued stream preparations before shared creative admission. The default uses one
    // worker; an explicitly configured DEV CPU pool can admit additional preparations.
    private MediaDevSpeechSynthesisAdmission synthesisStreamPreparations =
            new MediaDevSpeechSynthesisAdmission(64, 1);
    private MediaDevSpeechSynthesisPool synthesisPool;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final LocalWhisperCppSttProvider stt;
    private final LocalKokoroTtsProvider tts;
    private final SpeechRightsGate sttGate;
    private final SpeechRightsGate ttsGate;
    private final RightsConsentResolver referenceResolver;
    private MediaDevRightsRuntime derivedRightsRegistrar;

    MediaDevSpeechRuntime withDerivedRights(MediaDevRightsRuntime registrar) {
        this.derivedRightsRegistrar = registrar;
        return this;
    }

    private final MediaDevSpeechSpool spool;
    private final MediaDevRequestLedger ledger;
    boolean hasDurableRequestLedger() { return ledger.durable(); }
    private final TranscriptionCacheService transcriptCache;
    /** Wall-clock budget of one recognition or synthesis; {@code MEDIA_DEV_SPEECH_TIMEOUT_SECONDS} may only shorten it. */
    static final String TIMEOUT_ENV = "MEDIA_DEV_SPEECH_TIMEOUT_SECONDS";
    private Duration sttBudget = Duration.ofMinutes(5);
    private Duration ttsBudget = Duration.ofMinutes(3);
    private String streamConsentId = "";

    /** Applies the operator's shorter budget (1..600 seconds) to both operations; never lengthens the defaults. */
    MediaDevSpeechRuntime withBudgetFrom(Map<String, String> environment) {
        String raw = environment.get(TIMEOUT_ENV);
        if (raw == null || raw.isBlank()) return this;
        try {
            long seconds = Long.parseLong(raw.trim());
            if (seconds < 1 || seconds > 600) throw new NumberFormatException();
            sttBudget = Duration.ofSeconds(Math.min(seconds, sttBudget.toSeconds()));
            ttsBudget = Duration.ofSeconds(Math.min(seconds, ttsBudget.toSeconds()));
            return this;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(TIMEOUT_ENV + " must be an integer within [1, 600]");
        }
    }

    MediaDevSpeechRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                          LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts,
                          SpeechRightsGate sttGate, SpeechRightsGate ttsGate) {
        this(runtime, registrar, stt, tts, sttGate, ttsGate, RightsConsentResolver.unavailable(), privateSpool());
    }

    private static MediaDevSpeechSpool privateSpool() {
        try {
            return new MediaDevSpeechSpool(java.nio.file.Files.createTempDirectory("media-dev-speech-spool-"));
        } catch (IOException failure) {
            throw new IllegalStateException("speech spool directory could not be created", failure);
        }
    }

    MediaDevSpeechRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                          LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts,
                          SpeechRightsGate sttGate, SpeechRightsGate ttsGate, RightsConsentResolver referenceResolver,
                          MediaDevSpeechSpool spool) {
        this(runtime, registrar, stt, tts, sttGate, ttsGate, referenceResolver, spool, MediaDevRequestLedger.inMemory());
    }

    MediaDevSpeechRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                          LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts,
                          SpeechRightsGate sttGate, SpeechRightsGate ttsGate, RightsConsentResolver referenceResolver,
                          MediaDevSpeechSpool spool, MediaDevRequestLedger ledger) {
        this(runtime, registrar, stt, tts, sttGate, ttsGate, referenceResolver, spool, ledger, null);
    }

    MediaDevSpeechRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                          LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts,
                          SpeechRightsGate sttGate, SpeechRightsGate ttsGate, RightsConsentResolver referenceResolver,
                          MediaDevSpeechSpool spool, MediaDevRequestLedger ledger,
                          TranscriptionCacheService transcriptCache) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.referenceResolver = Objects.requireNonNull(referenceResolver, "referenceResolver");
        this.spool = Objects.requireNonNull(spool, "spool");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.stt = stt;
        this.tts = tts;
        this.sttGate = Objects.requireNonNull(sttGate, "sttGate");
        this.ttsGate = Objects.requireNonNull(ttsGate, "ttsGate");
        this.transcriptCache = transcriptCache;
    }

    /** Closes only the optional cache backend owned by this DEV_ONLY runtime. */
    void close() {
        if (synthesisPool != null) synthesisPool.close();
        if (transcriptCache != null) transcriptCache.close();
    }

    private MediaDevSpeechRuntime withSynthesisPoolFrom(Map<String, String> environment) {
        synthesisPool = MediaDevSpeechSynthesisPool.fromEnvironment(tts, environment);
        if (synthesisPool != null) {
            synthesisStreamPreparations = new MediaDevSpeechSynthesisAdmission(64, synthesisPool.capacity());
        }
        return this;
    }

    /**
     * Server-owned composition: verified providers from the manifests, the rights-and-consent resolver (the DEV_ONLY
     * attestation authority when enabled with MEDIA_RIGHTS_DEV_ENABLED, otherwise the fail-closed
     * {@code RightsConsentResolver.unavailable()}) for STT, and the canonical-job-lane rule for TTS.
     *
     * <p>Rights decision for synthesis: plain synthesis accepts request text, a locale and a stock Kokoro voice pack
     * and needs no media-rights statement. A {@code voiceReference} or {@code likenessReference} names an exact
     * artifact version: it must first be admitted for {@code Scope.VOICE_OR_LIKENESS_USE} (a second-person-confirmed
     * identifiable-person consent) and is then still refused, because the pinned model does not support cloning.</p>
     */
    static MediaDevSpeechRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                         RightsConsentResolver resolver) {
        return compose(runtime, environment, resolver, MediaDevRequestLedger.inMemory());
    }

    static MediaDevSpeechRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                         RightsConsentResolver resolver, MediaDevRequestLedger ledger) {
        RightsConsentResolver effective = resolver == null ? RightsConsentResolver.unavailable() : resolver;
        LocalWhisperCppSttProvider stt = LocalWhisperCppSttProvider.fromEnvironment(environment);
        LocalKokoroTtsProvider tts = LocalKokoroTtsProvider.fromEnvironment(environment);
        MediaDevSpeechSpool spool = MediaDevSpeechSpool.fromEnvironment(environment);
        TranscriptionCacheService cache = null;
        if (stt != null && permitsTransientCache(stt.providerDataRetention())) {
            try {
                cache = TranscriptionCacheService.createDevOnlyRedisIfEnabled(environment, JSON);
            } catch (RuntimeException optionalCacheUnavailable) {
                // The cache is an optimization only. Invalid or unavailable optional backend configuration must
                // leave the established immutable artifact read path usable.
            }
        }
        try {
            return new MediaDevSpeechRuntime(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), stt,
                    tts, resolverGate(effective), canonicalJobLaneTtsGate(runtime), effective, spool, ledger, cache)
                    .withBudgetFrom(environment)
                    .withStreamConsentFrom(environment)
                    .withSynthesisPoolFrom(environment);
        } catch (RuntimeException compositionFailure) {
            if (cache != null) {
                try { cache.close(); }
                catch (RuntimeException cleanupFailure) { compositionFailure.addSuppressed(cleanupFailure); }
            }
            throw compositionFailure;
        }
    }

    static MediaDevSpeechRuntime compose(MediaRuntime runtime, Map<String, String> environment) {
        return compose(runtime, environment, null);
    }

    /**
     * STT on one exact source artifact version needs a {@code Scope.PROCESSING} admission from the rights-and-consent
     * resolver. UNAVAILABLE (including an unconfigured authority) maps to RIGHTS_AUTHORITY_UNAVAILABLE and every
     * other non-ADMITTED verdict to its matching admission reason; nothing is inferred as allowed.
     */
    static SpeechRightsGate resolverGate(RightsConsentResolver resolver) {
        return (tenantId, principalId, operation, source) -> {
            if (operation != Operation.SPEECH_TO_TEXT || source == null) return SpeechRightsGate.Decision.unavailable();
            try {
                var resolution = resolver.resolve(new ResolutionRequestBuilder(tenantId, source).build());
                return switch (resolution.verdict()) {
                    case ADMITTED -> new SpeechRightsGate.Decision(SpeechRightsGate.Outcome.ALLOWED, "",
                            "rights-attestation:" + String.join(",", resolution.attestationIds()));
                    case UNAVAILABLE -> SpeechRightsGate.Decision.unavailable();
                    case DENIED -> denied("RIGHTS_DECISION_DENIED");
                    case REVOKED -> denied("RIGHTS_DECISION_REVOKED");
                    case STALE -> denied("RIGHTS_DECISION_STALE");
                    case MISMATCH -> denied("RIGHTS_DECISION_MISMATCH");
                };
            } catch (RuntimeException unavailable) {
                return SpeechRightsGate.Decision.unavailable();
            }
        };
    }

    private static SpeechRightsGate.Decision denied(String code) {
        return new SpeechRightsGate.Decision(SpeechRightsGate.Outcome.DENIED, code, "");
    }

    /** Builds the exact-identity resolution request; digest and version come from the real artifact record. */
    private record ResolutionRequestBuilder(String tenantId, MediaArtifact source) {
        MediaRightsConsentContracts.ResolutionRequest build() {
            return new MediaRightsConsentContracts.ResolutionRequest(tenantId, source.artifactId(),
                    source.versionId(), source.sha256(), MediaRightsConsentContracts.Scope.PROCESSING, "transcription");
        }
    }

    /** Asks the runtime's configured source-authorization authority (the same one canonical STT admission uses). */
    static SpeechRightsGate runtimeAuthorityGate(MediaRuntime runtime) {
        return (tenantId, principalId, operation, source) -> {
            if (operation != Operation.SPEECH_TO_TEXT || source == null) return SpeechRightsGate.Decision.unavailable();
            try {
                MediaSourceAuthorizationContracts.Decision decision = runtime.resolveSourceAuthorization(
                        tenantId, principalId, source.artifactId(), source.version(), JobType.SPEECH_TO_TEXT,
                        "transcription", new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                                tenantId, principalId, Instant.now()));
                if (decision == null) return SpeechRightsGate.Decision.unavailable();
                return switch (decision.status()) {
                    case ALLOWED -> new SpeechRightsGate.Decision(SpeechRightsGate.Outcome.ALLOWED, "",
                            "source-authorization:" + decision.evidence().decisionId());
                    case UNAVAILABLE -> SpeechRightsGate.Decision.unavailable();
                    default -> new SpeechRightsGate.Decision(SpeechRightsGate.Outcome.DENIED,
                            "RIGHTS_DECISION_" + decision.status().name(), "");
                };
            } catch (RuntimeException unavailable) {
                return SpeechRightsGate.Decision.unavailable();
            }
        };
    }

    /**
     * Bind the recorded local owner decision to a verified stock pack in DEV. A generic decision has no
     * source artifact and cannot establish stock-voice permission. Production-like profiles always refuse.
     */
    static SpeechRightsGate canonicalJobLaneTtsGate(MediaRuntime runtime) {
        return new SpeechRightsGate() {
            @Override public Decision authorize(String tenantId, String principalId, Operation operation, MediaArtifact source) {
                return Decision.unavailable();
            }

            @Override public Decision authorizeStock(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                     LocalModelInstall install, String voice, String locale, String purpose) {
                return MediaDevStockVoicePolicy.decide(runtime.config().productionLike()
                        || !"dev".equalsIgnoreCase(runtime.config().profile()), context, install, voice, locale, purpose);
            }
        };
    }

    // ---- provider access for the DEV_ONLY provider catalog ----

    LocalWhisperCppSttProvider sttProvider() { return stt; }

    record DubWordEvidence(byte[] input, com.ghatana.stt.local.WhisperWordAlignment.Result result,
                           String rightsEvidence) { }

    /** Runs local ASR only for the exact registered dub with current transcription authority. */
    DubWordEvidence alignDubWords(MediaDevProjectRenderRuntime.RegistrationContext context, MediaArtifact audio,
                                  byte[] wav, String language, String expectedText)
            throws LocalSpeechException {
        if (stt == null || stt.install() == null || !stt.install().usable() || stt.runner() == null
                || !stt.install().manifest().verifiedLanguages().contains(language)
                || !("en".equals(language) || "es".equals(language))
                || wav.length > MAX_SOURCE_BYTES || !audio.sha256().equals(
                        com.ghatana.stt.local.WhisperWordAlignment.sha256(wav))) return null;
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        SpeechRightsGate.Decision before = sttGate.authorize(context.tenantId(), context.principalId(),
                Operation.SPEECH_TO_TEXT, audio);
        requireAllowed(before, Operation.SPEECH_TO_TEXT);
        byte[] input = PcmWav.toMono16k(wav);
        var result = stt.runner().alignWords(input, language, expectedText, sttBudget,
                BoundedProcessRunner.CancellationToken.NEVER);
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        SpeechRightsGate.Decision after = sttGate.authorize(context.tenantId(), context.principalId(),
                Operation.SPEECH_TO_TEXT, audio);
        requireAllowed(after, Operation.SPEECH_TO_TEXT);
        if (!before.evidenceRef().equals(after.evidenceRef()) || after.evidenceRef().isBlank()) return null;
        return result.map(value -> new DubWordEvidence(input, value, after.evidenceRef())).orElse(null);
    }

    LocalKokoroTtsProvider ttsProvider() { return tts; }

    /** Language of a Kokoro stock voice from its pack id prefix (a/b English, e Spanish); empty when unknown. */
    static String voiceLanguage(String voice) {
        if (voice == null || voice.isEmpty()) return "";
        return switch (voice.charAt(0)) {
            case 'a', 'b' -> "en";
            case 'e' -> "es";
            default -> "";
        };
    }

    /** Kokoro's English phonemizers distinguish US and UK pronunciation by voice prefix. */
    static boolean voiceSupportsLocale(String voice, String locale) {
        if (voice == null || locale == null || voiceLanguage(voice).isEmpty()
                || !voiceLanguage(voice).equalsIgnoreCase(locale.split("[-_]", 2)[0])) return false;
        if (!"en".equals(voiceLanguage(voice))) return true;
        String region = Locale.forLanguageTag(locale.replace('_', '-')).getCountry();
        return region.isEmpty() || (voice.charAt(0) == 'a' ? "US".equals(region) : "GB".equals(region));
    }

    /** Languages verified by the model and represented by a voice served by this runtime. */
    static Set<String> offeredVoiceLanguages(Set<String> verified, Set<String> voices) {
        Set<String> offered = new java.util.TreeSet<>();
        for (String voice : voices) {
            String language = voiceLanguage(voice);
            if (!language.isEmpty() && verified.contains(language)) offered.add(language);
        }
        return offered;
    }

    // ---- capabilities ----

    /** Read-only readiness view. No filesystem path, weight location or tool output is exposed. */
    public Map<String, Object> capabilities() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scope", "DEV_ONLY");
        view.put("speechToText", engineView(stt == null ? null : stt.install(), stt != null && stt.ready(), null));
        view.put("textToSpeech", engineView(tts == null ? null : tts.install(), tts != null && tts.ready(),
                tts == null ? Set.of() : tts.voices()));
        return view;
    }

    private static Map<String, Object> engineView(LocalModelInstall install, boolean ready, Set<String> voices) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ready", ready);
        view.put("installState", install == null ? "NOT_CONFIGURED" : install.state().name());
        if (install != null && install.usable()) {
            view.put("modelId", install.manifest().modelId());
            view.put("revision", install.manifest().source().revision());
            view.put("licenseSpdx", install.manifest().license().spdx());
            view.put("manifestSha256", install.manifestSha256());
            view.put("productionEligible", install.manifest().admission().productionEligible());
            view.put("verifiedLanguages", voices == null
                    ? new java.util.TreeSet<>(install.manifest().verifiedLanguages())
                    : offeredVoiceLanguages(install.manifest().verifiedLanguages(), voices));
            view.put("attribution", Map.of("noticeRequired", install.manifest().attribution().noticeRequired(),
                    "notice", install.manifest().attribution().notice()));
            if (voices != null) view.put("voiceCloning", install.manifest().voiceCloning());
        }
        if (voices != null) view.put("voices", new java.util.TreeSet<>(voices));
        if (voices != null) {
            Map<String, String> voiceLanguages = new java.util.TreeMap<>();
            for (String voice : voices) voiceLanguages.put(voice, voiceLanguage(voice));
            view.put("voiceLanguages", voiceLanguages);
        }
        if (install != null && install.usable() && !install.manifest().languageAdmissions().isEmpty()) {
            List<Map<String, Object>> admissions = new ArrayList<>();
            for (var admission : install.manifest().languageAdmissions()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("language", admission.language());
                entry.put("ownerDecisionDate", admission.ownerDecisionDate());
                entry.put("evidencePath", admission.evidencePath());
                entry.put("evidenceSha256", admission.evidenceSha256());
                admissions.add(entry);
            }
            view.put("languageAdmissions", admissions);
        }
        if (voices != null) view.put("defaultVoice", LocalKokoroTtsProvider.DEFAULT_VOICE);
        if (voices != null) view.put("maxTextChars", LocalKokoroSynthesizer.MAX_TEXT_CHARS);
        return view;
    }

    // ---- transcription ----

    public TranscriptionResult transcribe(String tenantId, String principalId, TranscribeRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "speech transcription requires a server-resolved producer and output registration context");
    }

    public TranscriptionResult transcribe(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          String tenantId, String principalId, TranscribeRequest request) {
        return transcribe(context, tenantId, principalId, request, false);
    }

    private MediaDevSpeechRuntime withStreamConsentFrom(Map<String, String> environment) {
        String value = environment.getOrDefault("MEDIA_DEV_SPEECH_STREAM_CONSENT_ID", "");
        if (!value.isEmpty() && (!value.equals(value.strip()) || value.length() > 128
                || value.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("invalid DEV speech stream consent identity");
        }
        streamConsentId = value;
        return this;
    }

    com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRegistration openStream(
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            TranscribeRequest request) {
        requireContext(context, tenant, principal, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        if (streamConsentId.isBlank()) throw new SpeechRefusedException(503, "STREAM_CONSENT_UNAVAILABLE",
                "a deployment-configured consent identity is required");
        var source = MediaDevSpeechStream.verifiedSource(runtime, stt, sttGate, tenant, principal, request).artifact();
        var classification = com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.valueOf(source.classification());
        var governance = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext(
                streamConsentId, "transcription", classification, "local", java.util.Set.of("local"),
                false, "none", false, false, "", com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
        var stream = new com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest(tenant, principal,
                request.requestId(), com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.AUDIO,
                MediaDevWhisperStreamProvider.ID, MediaDevSpeechStream.FRAME_BYTES, Duration.ofSeconds(30),
                Map.of(MediaDevWhisperStreamProvider.LANGUAGE_KEY, request.language(),
                        MediaDevWhisperStreamProvider.MODEL_BINDING_KEY, stt.streamConfigurationDigest()), governance, "pcm-16000");
        var canonical = new com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest(
                stream, MediaDevSpeechStream.sourceRef(source.artifactId(), source.versionId()), 0);
        var opened = runtime.openDevSpeechStream(canonical, context.authenticatedPrincipal(), context.workspaceId());
        try {
            var connected = runtime.connectStream(tenant, principal, opened.session().sessionId(), opened.connectionToken());
            return new com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRegistration(connected, opened.connectionToken());
        } catch (RuntimeException failure) {
            try { runtime.closeStream(tenant, principal, opened.session().sessionId(), opened.connectionToken()); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Prepares a source-bound DEV stream using the existing canonical session and speech authorities. */
    MediaDevSpeechStream prepareStream(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, TranscribeRequest request,
                                       String streamId, String connectionToken) {
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        return MediaDevSpeechStream.prepare(runtime, this, stt, sttGate, sttBudget, context,
                tenantId, principalId, request, streamId, connectionToken);
    }

    TranscriptionResult transcribe(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, TranscribeRequest request, boolean replayOnly) {
        return transcribe(context, tenantId, principalId, request, replayOnly, null);
    }

    /** A streaming caller supplies its remaining end-to-end budget for final inference. */
    TranscriptionResult transcribe(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, TranscribeRequest request,
                                   boolean replayOnly, Duration remainingBudget) {
        return transcribe(context, tenantId, principalId, request, replayOnly, remainingBudget,
                BoundedProcessRunner.CancellationToken.NEVER);
    }

    TranscriptionResult transcribe(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, TranscribeRequest request,
                                   boolean replayOnly, Duration remainingBudget,
                                   BoundedProcessRunner.CancellationToken cancellation) {
        long started = System.nanoTime();
        MediaOperationDeadline deadline = remainingBudget == null ? null
                : () -> remainingBudget.toNanos() - (System.nanoTime() - started);
        Objects.requireNonNull(request, "request");
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        try {
            if (deadline != null) deadline.requireRemainingNanos();
            return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "speech_transcribe", tenantId,
                    () -> transcribeAdmitted(context, tenantId, principalId, request, replayOnly, deadline, cancellation));
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw new SpeechRefusedException(503, "SPEECH_TIMEOUT", "the stream exceeded its processing budget");
        }
    }

    /** Recheck the exact source and current rights immediately before returning a registered transcript. */
    void requireCurrentTranscription(String tenantId, String principalId, TranscribeRequest request,
                                     TranscriptionResult result) {
        MediaArtifact source = runtime.artifact(tenantId, principalId,
                        new com.ghatana.media.runtime.MediaArtifactVersionReference(
                                request.artifactId(), request.artifactVersionId()))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        Object evidence = result.transcript().lineage().get("rightsDecision");
        requireCurrentSpeech(sttGate, tenantId, principalId, Operation.SPEECH_TO_TEXT, source,
                evidence instanceof String text ? text : "");
    }

    private TranscriptionResult transcribeAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                   String tenantId, String principalId,
                                                   TranscribeRequest request, boolean replayOnly,
                                                   MediaOperationDeadline deadline,
                                                   BoundedProcessRunner.CancellationToken cancellation) {
        context.authorize(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE);
        LocalWhisperCppRunner runner = stt == null ? null : stt.runner();
        if (runner == null) {
            throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                    "no verified local speech-to-text model is installed for this server");
        }
        MediaArtifact source = runtime.artifact(tenantId, principalId,
                        new com.ghatana.media.runtime.MediaArtifactVersionReference(
                                request.artifactId(), request.artifactVersionId()))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!WAV_TYPES.contains(source.contentType().toLowerCase(Locale.ROOT))) {
            throw new SpeechRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED",
                    "speech-to-text requires an audio/wav (PCM16) source artifact version");
        }
        if (source.sizeBytes() > MAX_SOURCE_BYTES) {
            throw new SpeechRefusedException(422, "SPEECH_LIMIT_EXCEEDED", "source exceeds the byte ceiling");
        }
        if (!stt.install().manifest().verifiedLanguages().contains(request.language())) {
            throw new SpeechRefusedException(422, "LANGUAGE_UNSUPPORTED",
                    "this local profile has no verified qualification for language " + request.language());
        }
        SpeechRightsGate.Decision rights = sttGate.authorize(tenantId, principalId, Operation.SPEECH_TO_TEXT, source);
        requireAllowed(rights, Operation.SPEECH_TO_TEXT);

        // Rights were re-checked above on every call, so a revoked source refuses even a replay. The ledger maps the
        // requestId to its registered outputs and runs the (nondeterministic) recognizer at most once per request.
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.speech.transcribe.v1", source.artifactId(),
                source.versionId(), source.sha256(), request.language());
        if (replayOnly) return ledger.replayOnly(tenantId, principalId, LANE_TRANSCRIBE, request.requestId(),
                fingerprint, outputs -> replayTranscription(context, tenantId, principalId, outputs, source),
                () -> new SpeechRequestReusedException(new IllegalArgumentException("requestId used with a different request")));
        return ledger.run(tenantId, principalId, LANE_TRANSCRIBE, request.requestId(), fingerprint,
                outputs -> replayTranscription(context, tenantId, principalId, outputs, source),
                () -> produceTranscription(context, tenantId, principalId, request, runner, source, rights,
                        deadline, cancellation),
                result -> List.of(
                        new OutputRef("transcript", result.transcript().artifact().artifactId(),
                                result.transcript().artifact().versionId()),
                        new OutputRef("captions", result.captions().artifact().artifactId(),
                                result.captions().artifact().versionId())),
                () -> new SpeechRequestReusedException(new IllegalArgumentException("requestId used with a different request")), deadline);
    }

    private TranscriptionResult replayTranscription(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                    String tenantId, String principalId, List<OutputRef> outputs,
                                                    MediaArtifact source) {
        SpeechOutput transcript = reopenExact(tenantId, principalId, outputs, "transcript");
        SpeechOutput captions = reopenExact(tenantId, principalId, outputs, "captions");
        finalizeTranscriptionRights(context, source, transcript, captions);
        try {
            byte[] transcriptBytes = readTranscriptBytesWithOptionalCache(tenantId, principalId, source, transcript);
            tools.jackson.databind.JsonNode document = JSON.readTree(transcriptBytes);
            return new TranscriptionResult(transcript, captions, document.path("text").asString(""),
                    document.path("segments").size());
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof MediaDevRequestLedger.LedgerRefusedException refused) throw refused;
            throw MediaDevRequestLedger.outputUnavailable(LANE_TRANSCRIBE);
        }
    }

    private byte[] readTranscriptBytesWithOptionalCache(String tenantId, String principalId, MediaArtifact source,
                                                        SpeechOutput transcript) throws IOException {
        MediaSourceAuthorizationContracts.Evidence evidence = cacheEvidence(transcript.lineage());
        if (transcriptCache == null || evidence == null
                || !permitsTransientCache(evidence.providerRetention())) {
            return readExactTranscript(tenantId, principalId, transcript.artifact());
        }
        try {
            MediaArtifact currentSource = runtime.artifact(tenantId, principalId,
                    MediaArtifactVersionReference.from(source)).orElse(null);
            MediaArtifact currentTranscript = runtime.artifact(tenantId, principalId,
                    MediaArtifactVersionReference.from(transcript.artifact())).orElse(null);
            CacheScopeParts parts = cacheScopeParts(tenantId, principalId, currentSource, currentTranscript,
                    evidence, transcript.lineage());
            if (parts == null) return readOwnerTranscriptAfterCurrentGate(tenantId, principalId, source, transcript);
            Duration ttl = Duration.between(Instant.now(), parts.validUntil());
            if (ttl.isZero() || ttl.isNegative() || ttl.toMillis() < 1) {
                return readOwnerTranscriptAfterCurrentGate(tenantId, principalId, source, transcript);
            }
            AudioVideoCache.ScopedAuthority authority = requested -> AsyncOperation.success(
                    currentCacheAuthority(tenantId, principalId, MediaArtifactVersionReference.from(source),
                            MediaArtifactVersionReference.from(transcript.artifact()), evidence, transcript.lineage(), requested));
            byte[] cached = awaitCache(transcriptCache.getOrLoadImmutableTranscriptWithScopedSnapshot(
                    parts.scope(), currentSource.artifactId(), currentSource.versionId(), currentSource.sha256(),
                    currentTranscript.artifactId(), currentTranscript.versionId(), currentTranscript.sha256(), ttl,
                    authority, loadExactTranscriptSnapshot(tenantId, principalId, currentSource,
                            currentTranscript, parts.scope())));
            if (cached != null) return cached;
        } catch (RuntimeException cacheFailure) {
            // A cache failure or denied/stale authority never supplies bytes. Recheck the existing consent gate,
            // then retain the prior owner-backed immutable transcript read behavior.
        }
        return readOwnerTranscriptAfterCurrentGate(tenantId, principalId, source, transcript);
    }

    private AudioVideoCache.ScopedAuthorityResult currentCacheAuthority(
            String tenantId, String principalId, MediaArtifactVersionReference sourceRef,
            MediaArtifactVersionReference transcriptRef,
            MediaSourceAuthorizationContracts.Evidence evidence, Map<String, Object> lineage,
            AudioVideoCache.CacheKeyScope requested) {
        try {
            MediaArtifact source = runtime.artifact(tenantId, principalId, sourceRef).orElse(null);
            MediaArtifact transcript = runtime.artifact(tenantId, principalId, transcriptRef).orElse(null);
            CacheScopeParts parts = cacheScopeParts(tenantId, principalId, source, transcript, evidence, lineage);
            if (parts == null || !requested.equals(parts.scope())) {
                return AudioVideoCache.ScopedAuthorityResult.rejected(parts == null ? null : parts.scope());
            }
            MediaSourceAuthorizationContracts.Request request = requestFromEvidence(evidence);
            MediaSourceAuthorizationContracts.Decision current = runtime.revalidateSourceAuthorization(request,
                    evidence, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            tenantId, principalId, Instant.now()));
            if (current.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || current.evidence() == null
                    || !current.evidence().authorityId().equals(evidence.authorityId())
                    || !current.evidence().decisionId().equals(evidence.decisionId())
                    || !current.evidence().rightsDecisionId().equals(evidence.rightsDecisionId())
                    || !current.evidence().consentDecisionId().equals(evidence.consentDecisionId())
                    || !current.evidence().policyDecisionId().equals(evidence.policyDecisionId())
                    || !current.evidence().policyVersion().equals(evidence.policyVersion())
                    || !current.evidence().matches(requestFromEvidence(evidence))) {
                return AudioVideoCache.ScopedAuthorityResult.rejected(null);
            }
            Instant expiresAt = min(source.expiresAt(), transcript.expiresAt(), evidence.expiresAt());
            if (!expiresAt.isAfter(Instant.now())) return AudioVideoCache.ScopedAuthorityResult.rejected(null);
            return AudioVideoCache.ScopedAuthorityResult.current(parts.scope(), expiresAt);
        } catch (RuntimeException unavailable) {
            return AudioVideoCache.ScopedAuthorityResult.unknown();
        }
    }

    private CacheScopeParts cacheScopeParts(String tenantId, String principalId, MediaArtifact source,
                                           MediaArtifact transcript,
                                           MediaSourceAuthorizationContracts.Evidence evidence,
                                           Map<String, Object> lineage) {
        // The key binds both immutable artifact revisions/digests plus the exact principal, current consent set,
        // policy decision/version, revocation epoch, purpose/classification, and model weights/license. Retention
        // NONE, any provider-tuple mismatch, stale/absent authority, or changed consent always bypasses caching.
        if (source == null || transcript == null || evidence == null
                || !tenantId.equals(source.tenantId()) || !principalId.equals(source.principalId())
                || !tenantId.equals(transcript.tenantId()) || !principalId.equals(transcript.principalId())
                || !tenantId.equals(evidence.tenantId()) || !principalId.equals(evidence.principalId())
                || !source.artifactId().equals(evidence.artifactId())
                || !source.versionId().equals(evidence.sourceVersionId())
                || !source.sha256().equals(evidence.sourceSha256())
                || !source.expiresAt().isAfter(Instant.now()) || !transcript.expiresAt().isAfter(Instant.now())
                || !source.classification().equals(transcript.classification())
                || !permitsTransientCache(evidence.providerRetention()) || !matchesCurrentSttProvider(evidence)
                || !evidence.currentAt(java.time.Clock.systemUTC())) return null;
        MediaRightsConsentContracts.Resolution resolution;
        try {
            resolution = referenceResolver.resolve(new ResolutionRequestBuilder(tenantId, source).build());
        } catch (RuntimeException unavailable) {
            return null;
        }
        if (resolution == null || resolution.verdict() != MediaRightsConsentContracts.Verdict.ADMITTED) return null;
        Object modelObject = lineage.get("model");
        if (!(modelObject instanceof Map<?, ?> model)) return null;
        String modelId = stringField(model, "modelId");
        String revision = stringField(model, "revision");
        String weights = stringField(model, "weightsSha256");
        String manifest = stringField(model, "manifestSha256");
        String license = stringField(model, "licenseSpdx");
        if (modelId.isBlank() || revision.isBlank() || !weights.matches("[0-9a-f]{64}")
                || !manifest.matches("[0-9a-f]{64}") || license.isBlank()) return null;
        String rights = digest(evidence.rightsDecisionId() + "\u0000" + evidence.consentDecisionId() + "\u0000"
                + resolution.attestationIds().stream().sorted().collect(java.util.stream.Collectors.joining("\u0000")));
        String modelLicense = digest(modelId + "\u0000" + revision + "\u0000" + weights + "\u0000"
                + manifest + "\u0000" + license);
        AudioVideoCache.CacheKeyScope scope = new AudioVideoCache.CacheKeyScope(tenantId, principalId, rights,
                evidence.purpose(), source.classification(), source.artifactId(), source.versionId(),
                transcript.versionId(), source.sha256(), evidence.policyDecisionId() + "@" + evidence.policyVersion(),
                modelLicense, evidence.revocationEpoch());
        return new CacheScopeParts(scope, min(source.expiresAt(), transcript.expiresAt(), evidence.expiresAt()));
    }

    private record CacheScopeParts(AudioVideoCache.CacheKeyScope scope, Instant validUntil) { }

    private TranscriptionCacheService.ImmutableTranscriptLoader loadExactTranscriptSnapshot(
            String tenantId, String principalId, MediaArtifact source, MediaArtifact transcript,
            AudioVideoCache.CacheKeyScope scope) {
        return () -> {
            try {
                // A miss performs owner-backed readback of both exact immutable versions before caching transcript
                // bytes; the source receipt binds the cache entry to the actual source store object.
                ByteArrayOutputStream sourceBytes = new ByteArrayOutputStream((int) Math.min(source.sizeBytes(), MAX_SOURCE_BYTES));
                var sourceReceipt = runtime.copyArtifactContent(tenantId, principalId, MediaArtifactVersionReference.from(source),
                        sourceBytes, MAX_SOURCE_BYTES).orElse(null);
                if (sourceReceipt == null || !sourceReceipt.sha256().equals(source.sha256())
                        || sourceReceipt.bytesCopied() != source.sizeBytes()) return AsyncOperation.success(Optional.empty());
                ByteArrayOutputStream transcriptBytes = new ByteArrayOutputStream((int) Math.min(
                        transcript.sizeBytes(), MAX_SOURCE_BYTES));
                var transcriptReceipt = runtime.copyArtifactContent(tenantId, principalId, MediaArtifactVersionReference.from(transcript),
                        transcriptBytes, MAX_SOURCE_BYTES).orElse(null);
                if (transcriptReceipt == null || !transcriptReceipt.sha256().equals(transcript.sha256())
                        || transcriptReceipt.bytesCopied() != transcript.sizeBytes()) {
                    return AsyncOperation.success(Optional.empty());
                }
                return AsyncOperation.success(Optional.of(TranscriptionCacheService.ImmutableTranscriptSnapshot.fromBytes(
                        scope, source.artifactId(), source.versionId(), source.sha256(), transcript.artifactId(),
                        transcript.versionId(), transcript.sha256(), transcriptBytes.toByteArray())));
            } catch (IOException | RuntimeException unavailable) {
                return AsyncOperation.success(Optional.empty());
            }
        };
    }

    private byte[] readExactTranscript(String tenantId, String principalId, MediaArtifact transcript) throws IOException {
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.min(transcript.sizeBytes(), MAX_SOURCE_BYTES));
        runtime.copyArtifactContent(tenantId, principalId, MediaArtifactVersionReference.from(transcript), content,
                MAX_SOURCE_BYTES).orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_TRANSCRIBE));
        byte[] bytes = content.toByteArray();
        if (bytes.length != transcript.sizeBytes() || !transcript.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
            throw MediaDevRequestLedger.outputUnavailable(LANE_TRANSCRIBE);
        }
        return bytes;
    }

    private static byte[] awaitCache(AsyncOperation<byte[]> operation) {
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        operation.whenComplete((value, failure) -> {
            if (failure == null) future.complete(value);
            else future.completeExceptionally(failure);
        });
        try { return future.get(2500, TimeUnit.MILLISECONDS); }
        catch (Exception failure) { throw new IllegalStateException("transcription cache read failed", failure); }
    }

    private byte[] readOwnerTranscriptAfterCurrentGate(String tenantId, String principalId, MediaArtifact source,
                                                       SpeechOutput transcript) throws IOException {
        SpeechRightsGate.Decision stillAllowed = sttGate.authorize(tenantId, principalId,
                Operation.SPEECH_TO_TEXT, source);
        requireAllowed(stillAllowed, Operation.SPEECH_TO_TEXT);
        return readExactTranscript(tenantId, principalId, transcript.artifact());
    }

    private static MediaSourceAuthorizationContracts.Request requestFromEvidence(
            MediaSourceAuthorizationContracts.Evidence evidence) {
        return new MediaSourceAuthorizationContracts.Request(evidence.tenantId(), evidence.principalId(),
                evidence.artifactId(), evidence.sourceVersion(), evidence.sourceSha256(), evidence.operation(),
                evidence.purpose(), evidence.providerId(), evidence.providerVersion(), evidence.processingBoundary(),
                evidence.processingRegion(), evidence.providerRetention(), evidence.sourceVersionId());
    }

    private static MediaSourceAuthorizationContracts.Evidence cacheEvidence(Map<String, Object> lineage) {
        Object raw = lineage.get("cacheSourceAuthorization");
        if (raw == null) return null;
        try { return JSON.convertValue(raw, MediaSourceAuthorizationContracts.Evidence.class); }
        catch (IllegalArgumentException malformed) { return null; }
    }

    private static Map<String, Object> evidenceMetadata(MediaSourceAuthorizationContracts.Evidence evidence) {
        try {
            return JSON.convertValue(JSON.valueToTree(evidence),
                    new tools.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (RuntimeException unavailable) {
            return Map.of();
        }
    }

    private MediaSourceAuthorizationContracts.Evidence currentTransientCacheEvidence(
            String tenantId, String principalId, MediaArtifact source) {
        if (stt == null || !permitsTransientCache(stt.providerDataRetention())) return null;
        try {
            MediaSourceAuthorizationContracts.Decision decision = runtime.resolveSourceAuthorization(tenantId,
                    principalId, source.artifactId(), source.version(), JobType.SPEECH_TO_TEXT, "transcription",
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(tenantId, principalId,
                            Instant.now()));
            if (decision == null || decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || decision.evidence() == null
                    || !tenantId.equals(decision.evidence().tenantId())
                    || !principalId.equals(decision.evidence().principalId())
                    || !source.artifactId().equals(decision.evidence().artifactId())
                    || !source.versionId().equals(decision.evidence().sourceVersionId())
                    || !source.version().equals(decision.evidence().sourceVersion())
                    || !source.sha256().equals(decision.evidence().sourceSha256())
                    || !JobType.SPEECH_TO_TEXT.name().equals(decision.evidence().operation())
                    || !"transcription".equals(decision.evidence().purpose())
                    || !matchesCurrentSttProvider(decision.evidence())
                    || !decision.evidence().currentAt(java.time.Clock.systemUTC())) return null;
            return decision.evidence();
        } catch (RuntimeException unavailable) {
            // This optional evidence is only for caching. The completed transcription and its normal lineage remain
            // valid under the pre-existing rights gate even when this independent cache authority is unavailable.
            return null;
        }
    }

    static boolean permitsTransientCache(MediaRuntimeContracts.ProviderDataRetention retention) {
        return retention == MediaRuntimeContracts.ProviderDataRetention.TRANSIENT;
    }

    private boolean matchesCurrentSttProvider(MediaSourceAuthorizationContracts.Evidence evidence) {
        return stt != null && evidence.providerId().equals(stt.providerId())
                && evidence.providerVersion().equals(stt.providerVersion())
                && evidence.processingBoundary() == stt.processingBoundary()
                && evidence.processingRegion().equalsIgnoreCase(stt.processingRegion())
                && evidence.providerRetention() == stt.providerDataRetention();
    }

    private static String stringField(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value instanceof String text ? text : "";
    }

    private static Instant min(Instant first, Instant second, Instant third) {
        return first.isBefore(second) ? (first.isBefore(third) ? first : third)
                : (second.isBefore(third) ? second : third);
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte item : bytes) result.append(String.format(Locale.ROOT, "%02x", item & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    SpeechOutput reopenExact(String tenantId, String principalId, List<OutputRef> outputs, String role) {
        OutputRef ref = outputs.stream().filter(candidate -> candidate.role().equals(role)).findFirst()
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_TRANSCRIBE));
        return runtime.artifact(tenantId, principalId, new MediaArtifactVersionReference(ref.artifactId(), ref.versionId()))
                .filter(MediaDevSpeechRuntime::hasValidSpeechOutputLineage)
                .filter(found -> MediaDevRequestLedger.matchesOutput(found, ref))
                .map(MediaDevSpeechRuntime::reopenedOutput)
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_TRANSCRIBE));
    }

    // Conservative maximum for an unqualified Whisper end estimate extending into the padded analysis window.
    private static final long MAX_FINAL_TIMESTAMP_OVERRUN_MILLIS = 1000;

    /** A Whisper end estimate can extend into its padded analysis window. Only the final end may be bounded. */
    record TranscriptTiming(List<LocalWhisperCppRunner.Segment> segments, Map<String, Object> adjustment) { }

    static TranscriptTiming boundTranscriptTiming(List<LocalWhisperCppRunner.Segment> raw, int sampleRate,
                                                   int sampleFrames) {
        if (sampleRate <= 0 || sampleFrames <= 0 || raw == null || raw.isEmpty()) {
            throw invalidTranscriptTiming();
        }
        long sourceMillis = (sampleFrames * 1000L + sampleRate - 1) / sampleRate;
        long previousEnd = 0;
        List<LocalWhisperCppRunner.Segment> bounded = new ArrayList<>();
        Map<String, Object> adjustment = Map.of();
        for (int index = 0; index < raw.size(); index++) {
            var segment = raw.get(index);
            if (segment == null || segment.startMillis() < previousEnd || segment.endMillis() <= segment.startMillis()
                    || segment.startMillis() >= sourceMillis) throw invalidTranscriptTiming();
            long end = segment.endMillis();
            if (end > sourceMillis) {
                // A larger overrun or an earlier overrun cannot be attributed to the final padded window.
                if (index != raw.size() - 1 || end - sourceMillis > MAX_FINAL_TIMESTAMP_OVERRUN_MILLIS) {
                    throw invalidTranscriptTiming();
                }
                adjustment = Map.of("status", "FINAL_END_BOUNDED_TO_SOURCE_PCM", "segmentIndex", index,
                        "rawStartMillis", segment.startMillis(), "rawEndMillis", end, "boundedEndMillis", sourceMillis,
                        "sourceSampleRate", sampleRate, "sourceSampleFrames", sampleFrames);
                end = sourceMillis;
            }
            bounded.add(new LocalWhisperCppRunner.Segment(segment.startMillis(), end, segment.text()));
            previousEnd = segment.endMillis();
        }
        return new TranscriptTiming(List.copyOf(bounded), adjustment);
    }

    private static SpeechRefusedException invalidTranscriptTiming() {
        return new SpeechRefusedException(422, "TRANSCRIPT_TIMING_INVALID",
                "recognizer segments overlap or cannot be bounded to the exact source PCM clock");
    }

    /** Bind optional word estimates to this transcript and its exact normalized input clock. */
    static Map<String, Object> wordTimingDocument(LocalWhisperCppRunner.TimedTranscription timed, byte[] mono16k,
                                                  PcmWav.Pcm sourcePcm) {
        var unavailable = Map.<String, Object>of("status", "UNAVAILABLE");
        if (timed == null || timed.alignment().isEmpty() || sourcePcm.sampleRate() <= 0) return unavailable;
        var alignment = timed.alignment().orElseThrow();
        var transcript = timed.transcription();
        if (transcript == null || !"WHISPER_TOKEN_TIMESTAMPS".equals(alignment.timingBasis())
                || !transcript.modelSha256().equals(alignment.modelSha256())
                || !alignment.runtimeSha256().matches("[a-f0-9]{64}")
                || !com.ghatana.stt.local.WhisperWordAlignment.sha256(mono16k).equals(alignment.inputWavSha256())
                || !com.ghatana.stt.local.WhisperWordAlignment.sha256(transcript.text().getBytes(StandardCharsets.UTF_8))
                        .equals(alignment.textSha256())
                || !com.ghatana.stt.local.WhisperWordAlignment.normalizedWords(transcript.text())
                        .equals(alignment.words().stream().map(w -> w.text()).toList())
                || alignment.words().isEmpty()) return unavailable;
        long sourceMillis = (sourcePcm.samples().length * 1000L + sourcePcm.sampleRate() - 1) / sourcePcm.sampleRate();
        long previous = 0;
        List<Map<String, Object>> words = new ArrayList<>();
        for (var word : alignment.words()) {
            if (word.startMillis() < previous || word.endMillis() <= word.startMillis() || word.endMillis() > sourceMillis) {
                return unavailable;
            }
            words.add(Map.of("text", word.text(), "startMillis", word.startMillis(), "endMillis", word.endMillis()));
            previous = word.endMillis();
        }
        return Map.of("status", "ESTIMATED", "basis", alignment.timingBasis(), "words", words,
                "inputWavSha256", alignment.inputWavSha256(), "textSha256", alignment.textSha256(),
                "modelSha256", alignment.modelSha256(), "runtimeSha256", alignment.runtimeSha256(),
                "sourceSampleRate", sourcePcm.sampleRate(), "sourceSampleFrames", sourcePcm.samples().length,
                "timeBase", "milliseconds from decoded source start");
    }

    private TranscriptionResult produceTranscription(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                     String tenantId, String principalId, TranscribeRequest request,
                                                     LocalWhisperCppRunner runner, MediaArtifact source,
                                                     SpeechRightsGate.Decision rights, MediaOperationDeadline deadline,
                                                     BoundedProcessRunner.CancellationToken cancellation) {
        ByteArrayOutputStream staged = new ByteArrayOutputStream((int) source.sizeBytes());
        try {
            runtime.copyArtifactContent(tenantId, principalId, MediaArtifactVersionReference.from(source), staged,
                    MAX_SOURCE_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException failure) {
            throw new IllegalStateException("source artifact content could not be read", failure);
        }
        byte[] sourceBytes = staged.toByteArray();
        if (sourceBytes.length != source.sizeBytes()
                || !source.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(sourceBytes))) {
            throw new SpeechRefusedException(422, "SOURCE_INTEGRITY_MISMATCH",
                    "source bytes do not match the registered version");
        }
        final LocalWhisperCppRunner.Transcription result;
        final PcmWav.Pcm sourcePcm;
        final LocalWhisperCppRunner.TimedTranscription timed;
        final byte[] mono16k;
        try {
            sourcePcm = PcmWav.decode(sourceBytes);
            mono16k = PcmWav.encode(PcmWav.resample(sourcePcm, 16_000));
            Duration timeout = sttBudget;
            if (deadline != null) {
                long remainingNanos = deadline.remainingNanos();
                if (remainingNanos <= 0) {
                    // No recognizer has been dispatched, so the ledger may release the reserved request.
                    throw new SpeechRefusedException(503, "SPEECH_TIMEOUT", "the stream exceeded its processing budget",
                            Map.of(), true);
                }
                Duration remaining = Duration.ofNanos(remainingNanos);
                if (remaining.compareTo(timeout) < 0) timeout = remaining;
            }
            requireSpeechActive(cancellation, request.requestId());
            timed = runner.transcribeWithTokenTiming(mono16k, request.language(), timeout, cancellation);
            result = timed.transcription();
        } catch (LocalSpeechException failure) {
            throw speechFailure(failure, request.requestId());
        }
        requireSpeechActive(cancellation, request.requestId());
        if (!stt.install().stillCurrent()) {
            throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                    "the local model changed during inference; the output was discarded");
        }
        if (result.text().isBlank()) {
            throw new SpeechRefusedException(422, "SPEECH_NO_SPEECH_DETECTED",
                    "the recognizer produced no text for this source; nothing was registered");
        }
        TranscriptTiming timing = boundTranscriptTiming(result.segments(), sourcePcm.sampleRate(),
                sourcePcm.samples().length);

        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put(SCHEMA_FIELD, SCHEMA);
        shared.put("scope", "DEV_ONLY");
        shared.put("requestId", request.requestId());
        shared.put("engine", "whisper.cpp/" + stt.providerVersion() + "+" + stt.modelKey());
        Map<String, Object> sourceRef = new LinkedHashMap<>();
        sourceRef.put("artifactId", source.artifactId());
        sourceRef.put("artifactVersionId", source.versionId());
        sourceRef.put("sha256", source.sha256());
        sourceRef.put("contentType", source.contentType());
        shared.put("source", sourceRef);
        // This is a measurement of the verified original PCM bytes, independent of the
        // recognizer's unqualified millisecond estimates and of the source rights decision.
        MediaDevSourceClockEvidence.pcmReceipt(source, sourceBytes)
                .ifPresent(receipt -> shared.put("sourceClockEvidence", receipt));
        shared.put("language", request.language());
        shared.put("model", modelRef(stt.install(), result.modelSha256()));
        shared.put("runtime", runtimeRef(stt.install()));
        shared.put("rightsDecision", rights.evidenceRef());

        Map<String, Object> transcriptLineage = new LinkedHashMap<>(shared);
        transcriptLineage.put("kind", KIND_TRANSCRIPT);
        MediaSourceAuthorizationContracts.Evidence cacheEvidence = currentTransientCacheEvidence(
                tenantId, principalId, source);
        if (cacheEvidence != null) {
            Map<String, Object> evidenceMetadata = evidenceMetadata(cacheEvidence);
            if (!evidenceMetadata.isEmpty()) {
                transcriptLineage.put("cacheSourceAuthorization", evidenceMetadata);
            }
        }
        transcriptLineage.put("cueCount", result.segments().size());
        transcriptLineage.put("note", "Recognizer output for the exact source version; unreviewed and not a quality, "
                + "measurement or approval claim. The source artifact version is unchanged.");
        Map<String, Object> transcriptDocument = new LinkedHashMap<>();
        transcriptDocument.put("schema", "media.dev.speech-transcript.v1");
        transcriptDocument.put("language", request.language());
        transcriptDocument.put("text", result.text());
        List<Map<String, Object>> documentCues = new ArrayList<>();
        for (LocalWhisperCppRunner.Segment segment : timing.segments()) {
            documentCues.add(Map.of("startMillis", segment.startMillis(), "endMillis", segment.endMillis(),
                    "text", segment.text()));
        }
        transcriptDocument.put("segments", documentCues);
        transcriptDocument.put("segmentTimeBase", "milliseconds from the start of the decoded audio; unqualified");
        transcriptDocument.put("wordTiming", wordTimingDocument(timed, mono16k, sourcePcm));
        if (!timing.adjustment().isEmpty()) transcriptDocument.put("recognizerTimingAdjustment", timing.adjustment());
        // Non-content registration marker: the store refuses byte-identical bytes under a new request, so
        // re-transcribing the same audio under a new requestId must differ. The transcript text is never altered.
        transcriptDocument.put("registration", Map.of("requestId", request.requestId()));
        final byte[] transcriptBytes;
        try {
            transcriptBytes = JSON.writeValueAsBytes(transcriptDocument);
        } catch (RuntimeException failure) {
            throw new SpeechRegistrationFailedException(failure);
        }
        SpeechOutput transcript = register(context, MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE,
                tenantId, principalId, source.classification(), "stt-transcript",
                request.requestId(), transcriptBytes, "application/json", "json",
                "transcript-" + safeName(source.artifactId()), transcriptLineage, source,
                cancellation);

        List<WebVttWriter.Cue> cues = new ArrayList<>();
        for (LocalWhisperCppRunner.Segment segment : timing.segments()) {
            cues.add(new WebVttWriter.Cue(segment.startMillis(), segment.endMillis(), segment.text()));
        }
        Map<String, Object> captionLineage = new LinkedHashMap<>(shared);
        captionLineage.put("kind", KIND_CAPTIONS);
        captionLineage.put("cueCount", cues.size());
        captionLineage.put("transcriptArtifactId", transcript.artifact().artifactId());
        captionLineage.put("transcript", Map.of("artifactId", transcript.artifact().artifactId(),
                "artifactVersionId", transcript.artifact().versionId(), "sha256", transcript.artifact().sha256()));
        captionLineage.put("note", "Derived WebVTT rendering of recognizer segments (times relative to the start of the "
                + "decoded audio); not reviewed, not a caption authority, and not source-clock bound.");
        SpeechOutput captions = register(context, MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE,
                tenantId, principalId, source.classification(), "stt-webvtt",
                request.requestId(), withRequestNote(WebVttWriter.write(cues), request.requestId()), "text/vtt", "vtt",
                "captions-" + safeName(source.artifactId()), captionLineage, source,
                cancellation);
        finalizeTranscriptionRights(context, source, transcript, captions);
        return new TranscriptionResult(transcript, captions, result.text(), cues.size());
    }

    private void finalizeTranscriptionRights(MediaDevProjectRenderRuntime.RegistrationContext context,
                                             MediaArtifact source, SpeechOutput transcript, SpeechOutput captions) {
        if (!(referenceResolver instanceof com.ghatana.media.runtime.MediaRightsConsentAuthority)) return;
        Map<String, Object> lineage = transcript.lineage();
        MediaDevDerivedLicenseSupport.finalizeOutputs(context, runtime, referenceResolver, derivedRightsRegistrar,
                List.of(transcript.artifact(), captions.artifact()), List.of(source), "transcription",
                "WHISPER_TRANSCRIPTION", "whisper.cpp", String.valueOf(lineage.get("engine")),
                Map.of("requestId", lineage.get("requestId"), "source", MediaDevDubSupport.ref(source),
                        "model", lineage.get("model"), "runtime", lineage.get("runtime")));
    }

    /** Inserts a WebVTT NOTE block naming the request after the header (so identical captions differ per request). */
    private static byte[] withRequestNote(byte[] vtt, String requestId) {
        String text = new String(vtt, StandardCharsets.UTF_8);
        int headerEnd = text.indexOf("\n\n");
        if (headerEnd < 0) return vtt;
        return (text.substring(0, headerEnd + 2) + "NOTE speech request " + requestId + "\n\n"
                + text.substring(headerEnd + 2)).getBytes(StandardCharsets.UTF_8);
    }

    // ---- synthesis ----

    public SpeechOutput synthesize(String tenantId, String principalId, SynthesizeRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "speech synthesis requires a server-resolved producer and output registration context");
    }

    MediaDevSpeechSynthesisStream prepareSynthesisStream(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenant, String principal, SynthesizeRequest request, boolean replayOnly) {
        // A repeated stream request may already have a durable output. Resolve that case under
        // read admission so it never competes for a model/render permit. Replay still checks the
        // fingerprint, current rights, selected workspace and exact registered artifact.
        requireContext(context, tenant, principal, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
        boolean readback = replayOnly || synthesisStreamReads.call(() -> ledger.find(tenant, principal,
                LANE_SYNTHESIZE, request.requestId()).map(entry -> entry.state()
                        == com.ghatana.media.runtime.MediaRequestLedgerContracts.State.COMPLETED).orElse(false));
        var outputEvidence = new java.util.concurrent.atomic.AtomicReference<String>();
        var cancellation = streamCancellation();
        // The registered output carries the exact rights decision used for synthesis.
        java.util.function.Supplier<MediaDevSpeechSynthesisStream> prepare = () ->
                MediaDevSpeechSynthesisStream.prepare(runtime, this, context, tenant, principal, request, readback,
                        cancellation, () -> {
            context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
            String evidence = outputEvidence.get();
            if (evidence != null) requireCurrentStockVoice(context, ttsGate, tts, request.voice(), request.locale(),
                    "media.dev.speech.synthesize.v1", evidence);
            if (tts == null || !tts.ready()) throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                    "the local synthesis model is no longer current");
        }, output -> {
            if (!runtime.artifactWorkspaceId(tenant, principal, output.artifact().artifactId(),
                    output.artifact().versionId()).filter(context.workspaceId()::equals).isPresent()) {
                throw new SpeechRefusedException(403, "WORKSPACE_ACCESS_DENIED",
                        "the registered speech output belongs to a different workspace");
            }
            Object evidence = output.lineage().get("rightsDecision");
            if (!(evidence instanceof String value) || value.isBlank()) {
                throw new SpeechRefusedException(403, "RIGHTS_AUTHORITY_UNAVAILABLE", "output rights evidence is unavailable");
            }
            outputEvidence.set(value);
        });
        // Replays use read admission. Fresh preparations queue before acquiring creative capacity,
        // then recheck live authority and reserve the durable ledger through the normal synthesize path.
        MediaDevSpeechSynthesisStream stream = readback ? synthesisStreamReads.call(prepare)
                : synthesisStreamPreparations.call(ttsBudget, prepare);
        return stream.withReadAdmission(synthesisStreamReads);
    }

    /** Capture the call context before entering the provider. HTTP callers also observe interruption. */
    static BoundedProcessRunner.CancellationToken streamCancellation() {
        var context = io.grpc.Context.current();
        return () -> Thread.currentThread().isInterrupted() || context.isCancelled()
                || context.getDeadline() != null && context.getDeadline().isExpired();
    }

    public SpeechOutput synthesize(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, SynthesizeRequest request) {
        return synthesize(context, tenantId, principalId, request, false);
    }

    SpeechOutput synthesize(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, SynthesizeRequest request, boolean replayOnly) {
        return synthesize(context, tenantId, principalId, request, replayOnly, BoundedProcessRunner.CancellationToken.NEVER);
    }

    SpeechOutput synthesize(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, SynthesizeRequest request, boolean replayOnly,
                            BoundedProcessRunner.CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(request, "request");
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
        if (replayOnly) return synthesizeAdmitted(context, tenantId, principalId, request, true, cancellation);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "speech_synthesize", tenantId,
                () -> synthesizeAdmitted(context, tenantId, principalId, request, replayOnly, cancellation));
    }

    private SpeechOutput synthesizeAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                            String tenantId, String principalId, SynthesizeRequest request,
                                            boolean replayOnly, BoundedProcessRunner.CancellationToken cancellation) {
        context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
        LocalKokoroSynthesizer synthesizer = tts == null ? null : tts.synthesizer();
        if (synthesizer == null) {
            throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                    "no verified local text-to-speech model is installed for this server");
        }
        refuseReferenceInputs(tenantId, principalId, request, MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
        Set<String> verified = tts.install().manifest().verifiedLanguages();
        if (!verified.contains(request.language())) {
            throw new SpeechRefusedException(422, "LOCALE_NOT_ADMITTED",
                    "the locale is not among the verified languages of the model installation",
                    Map.of("locale", request.locale(), "verifiedLanguages", new java.util.TreeSet<>(verified)));
        }
        if (!synthesizer.voices().contains(request.voice())) {
            throw new SpeechRefusedException(422, "VOICE_NOT_ADMITTED",
                    "the voice is not part of the verified model installation; voice cloning is not supported");
        }
        if (!voiceSupportsLocale(request.voice(), request.locale())) {
            throw new SpeechRefusedException(422, "VOICE_LOCALE_MISMATCH",
                    "the stock voice does not speak the requested language",
                    Map.of("voice", request.voice(), "voiceLanguage", voiceLanguage(request.voice()),
                            "locale", request.locale()));
        }
        SpeechRightsGate.Decision rights = stockVoiceDecision(context, ttsGate, tts, request.voice(), request.locale(),
                "media.dev.speech.synthesize.v1");
        requireAllowed(rights, Operation.TEXT_TO_SPEECH);
        // Rights were re-checked above on every call. The ledger maps the requestId to its registered output, so a
        // retry after success replays that output (also after a restart or after the byte cache evicted it) and a
        // a different request under the same requestId is refused. The spool retains the exact output bytes for
        // reconciliation if registration is interrupted; an uncertain dispatch is never repeated.
        String spoolKey = MediaDevSpeechSpool.ownerRequestKey(tenantId, principalId, request.requestId());
        String spoolFingerprint = MediaDevProjectRenderRuntime.sha256Hex((request.voice() + "\u0000" + request.locale()
                + "\u0000" + request.speakingRate() + "\u0000" + request.text()).getBytes(StandardCharsets.UTF_8));
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.speech.synthesize.v1", request.voice(),
                request.locale(), request.speakingRate(), request.text());
        if (replayOnly) return ledger.replayOnly(tenantId, principalId, LANE_SYNTHESIZE, request.requestId(),
                fingerprint, outputs -> replaySynthesis(context, tenantId, principalId, request, rights.evidenceRef(), outputs),
                () -> new SpeechRequestReusedException(new IllegalArgumentException("requestId used with a different request")));
        return ledger.run(tenantId, principalId, LANE_SYNTHESIZE, request.requestId(), fingerprint,
                outputs -> replaySynthesis(context, tenantId, principalId, request, rights.evidenceRef(), outputs),
                () -> produceSynthesis(context, tenantId, principalId, request, synthesizer, rights,
                        spoolKey, spoolFingerprint, cancellation),
                output -> List.of(new OutputRef("audio", output.artifact().artifactId(),
                        output.artifact().versionId())),
                () -> new SpeechRequestReusedException(new IllegalArgumentException("requestId used with a different request")));
    }

    private SpeechOutput replaySynthesis(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          String tenantId, String principalId, SynthesizeRequest request, String rightsEvidence,
                                          List<OutputRef> outputs) {
        if (outputs.size() != 1 || !"audio".equals(outputs.getFirst().role())) {
            throw MediaDevRequestLedger.outputUnavailable(LANE_SYNTHESIZE);
        }
        OutputRef ref = outputs.getFirst();
        String textDigest = MediaDevProjectRenderRuntime.sha256Hex(request.text().getBytes(StandardCharsets.UTF_8));
        SpeechOutput output = reopen(tenantId, principalId, ref.artifactId())
                .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), ref)
                        && "audio/wav".equals(found.artifact().contentType())
                        && KIND_SYNTHESIS.equals(found.lineage().get("kind"))
                        && request.requestId().equals(found.lineage().get("requestId"))
                        && request.voice().equals(found.lineage().get("voice"))
                        && request.locale().equals(found.lineage().get("locale"))
                        && textDigest.equals(found.lineage().get("inputTextSha256"))
                        && found.lineage().get("speakingRate") instanceof Number rate
                        && request.speakingRate() == rate.doubleValue())
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_SYNTHESIZE));
        context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
        requireCurrentStockVoice(context, ttsGate, tts, request.voice(), request.locale(),
                "media.dev.speech.synthesize.v1", rightsEvidence);
        if (tts == null || !tts.ready()) {
            throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE", "the local synthesis model is no longer current");
        }
        requireMatchingSynthesisLineage(output.lineage(), rightsEvidence, tts.install().manifestSha256());
        return output;
    }

    /** A replay must not disclose a result under a different grant or installed model. */
    static void requireMatchingSynthesisLineage(Map<String, Object> lineage, String rightsEvidence, String manifestSha256) {
        if (rightsEvidence == null || rightsEvidence.isBlank() || !rightsEvidence.equals(lineage.get("rightsDecision"))
                || !(lineage.get("model") instanceof Map<?, ?> model)
                || manifestSha256 == null || !manifestSha256.equals(model.get("manifestSha256"))) {
            throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE",
                    "the saved synthesis does not match the current authorization and model");
        }
    }

    private SpeechOutput produceSynthesis(MediaDevProjectRenderRuntime.RegistrationContext context,
                                          String tenantId, String principalId, SynthesizeRequest request,
                                          LocalKokoroSynthesizer synthesizer, SpeechRightsGate.Decision rights,
                                          String key, String fingerprint, BoundedProcessRunner.CancellationToken cancellation) {
        requireSpeechActive(cancellation, request.requestId());
        MediaDevSpeechSpool.Entry entry = spool.find(key).orElse(null);
        if (entry != null && !entry.fingerprint().equals(fingerprint)) {
            throw new SpeechRequestReusedException(new IllegalArgumentException("requestId used with a different request"));
        }
        if (entry == null) {
            // The ledger claim and spool lookup can block after the initial decision.
            // Recheck the exact voice and purpose before the provider receives text.
            context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
            try {
                requireCurrentStockVoice(context, ttsGate, tts, request.voice(), request.locale(),
                        "media.dev.speech.synthesize.v1", rights.evidenceRef());
            } catch (SpeechRefusedException deniedBeforeDispatch) {
                // No provider call has occurred for this claim, so the ledger can release it.
                throw new SpeechRefusedException(deniedBeforeDispatch.status(), deniedBeforeDispatch.code(),
                        deniedBeforeDispatch.getMessage(), deniedBeforeDispatch.details(), true);
            }
            requireSpeechActive(cancellation, request.requestId());
            final LocalKokoroSynthesizer.Synthesis result;
            try {
                // Only stream calls carry a cancellable token. Unary synthesis retains its existing provider.
                result = synthesisPool != null && cancellation != BoundedProcessRunner.CancellationToken.NEVER
                        ? synthesisPool.synthesize(request.text(), request.voice(), request.speakingRate(), ttsBudget, cancellation)
                        : synthesizer.synthesize(request.text(), request.voice(), request.speakingRate(), ttsBudget, cancellation);
            } catch (LocalTtsException failure) {
                throw speechFailure(failure, request.requestId());
            }
            if (!tts.install().stillCurrent()) {
                throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                        "the local model changed during synthesis; the output was discarded");
            }
            Map<String, Object> lineage = new LinkedHashMap<>();
            lineage.put(SCHEMA_FIELD, SCHEMA);
            lineage.put("scope", "DEV_ONLY");
            lineage.put("kind", KIND_SYNTHESIS);
            lineage.put("requestId", request.requestId());
            lineage.put("engine", "kokoro/" + tts.providerVersion());
            lineage.put("model", modelRef(tts.install(), result.modelSha256()));
            lineage.put("runtime", runtimeRef(tts.install()));
            lineage.put("rightsDecision", rights.evidenceRef());
            lineage.put("voice", result.voice());
            lineage.put("locale", request.locale());
            lineage.put("speakingRate", request.speakingRate());
            // The input text is user content: only its digest and length are recorded, never the text itself.
            lineage.put("inputTextSha256", MediaDevProjectRenderRuntime.sha256Hex(
                    request.text().getBytes(StandardCharsets.UTF_8)));
            lineage.put("inputTextChars", request.text().length());
            lineage.put("audio", Map.of("sampleRate", result.sampleRate(), "channels", 1, "bitsPerSample", 16,
                    "durationMillis", result.durationMillis(), "voiceCloning", "NOT_SUPPORTED"));
            lineage.put("note", "Synthesized with a stock Kokoro voice pack; no voice cloning. Synthesized-speech "
                    + "disclosure applies to downstream use; not a quality or approval claim.");
            context.authorize(MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE);
            requireCurrentStockVoice(context, ttsGate, tts, request.voice(), request.locale(),
                    "media.dev.speech.synthesize.v1", rights.evidenceRef());
            requireSpeechActive(cancellation, request.requestId());
            entry = spool.put(key, fingerprint, result.wav(), lineage);
        }
        if (!rights.evidenceRef().equals(entry.lineage().get("rightsDecision"))
                || !(entry.lineage().get("model") instanceof Map<?, ?> model)
                || !tts.install().manifestSha256().equals(model.get("manifestSha256"))) {
            throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE",
                    "the cached synthesis does not match the current authorization and model");
        }
        requireSpeechActive(cancellation, request.requestId());
        return register(context, MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE,
                tenantId, principalId, "INTERNAL", "tts-audio", request.requestId(), entry.wav(),
                "audio/wav", "wav", "speech-" + request.voice(), entry.lineage(), null, cancellation);
    }

    /** A cancelled dispatch may have reached the worker, so retain the durable UNKNOWN fence. */
    static void requireSpeechActive(BoundedProcessRunner.CancellationToken cancellation, String requestId) {
        if (cancellation.isCancelled()) throw unknownSpeech(requestId, 503, "SPEECH_CANCELLED", "CANCELLED");
    }

    /**
     * A voice or likeness reference is never acted on. Each named exact version must first carry a confirmed
     * {@code VOICE_OR_LIKENESS_USE} statement (absent, unconfirmed, revoked, expired, stale or mismatching
     * statements and an unavailable authority are refused with the matching reason, and are re-evaluated on every
     * call so a revocation between a first attempt and a retry takes effect); when all are admitted the request is
     * still refused as {@code VOICE_CLONING_NOT_SUPPORTED}. Nothing is synthesized and nothing is registered.
     */
    /** Package-private entry for the dubbing lane: the same voice/likeness reference refusal as plain synthesis. */
    void refuseReferences(String tenantId, String principalId, ArtifactVersionRef voiceReference,
                          ArtifactVersionRef likenessReference) {
        refuseReferenceInputs(tenantId, principalId, new SynthesizeRequest("dub-reference-check", "x", null, 1.0, "en",
                voiceReference, likenessReference), MediaDevDubbingRuntime.DUB_PURPOSE);
    }

    private void refuseReferenceInputs(String tenantId, String principalId, SynthesizeRequest request, String purpose) {
        Map<String, ArtifactVersionRef> references = new LinkedHashMap<>();
        if (request.voiceReference() != null) references.put("voiceReference", request.voiceReference());
        if (request.likenessReference() != null) references.put("likenessReference", request.likenessReference());
        if (references.isEmpty()) return;
        for (Map.Entry<String, ArtifactVersionRef> entry : references.entrySet()) {
            ArtifactVersionRef ref = entry.getValue();
            MediaArtifact artifact = runtime.artifact(tenantId, principalId,
                            new MediaArtifactVersionReference(ref.artifactId(), ref.artifactVersionId()))
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            MediaRightsConsentContracts.Resolution resolution;
            try {
                resolution = referenceResolver.resolve(new MediaRightsConsentContracts.ResolutionRequest(tenantId,
                        artifact.artifactId(), artifact.versionId(), artifact.sha256(),
                        MediaRightsConsentContracts.Scope.VOICE_OR_LIKENESS_USE, purpose));
            } catch (RuntimeException unavailable) {
                resolution = null;
            }
            if (resolution == null || resolution.verdict() == MediaRightsConsentContracts.Verdict.UNAVAILABLE) {
                throw new SpeechRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                        "voice or likeness use cannot be admitted without a rights and consent authority",
                        Map.of("reference", entry.getKey(), "scope", "VOICE_OR_LIKENESS_USE"));
            }
            if (resolution.verdict() != MediaRightsConsentContracts.Verdict.ADMITTED) {
                throw new SpeechRefusedException(403, "RIGHTS_DECISION_" + resolution.verdict().name(),
                        "a confirmed VOICE_OR_LIKENESS_USE statement for the exact version is required",
                        Map.of("reference", entry.getKey(), "scope", "VOICE_OR_LIKENESS_USE"));
            }
        }
        throw new SpeechRefusedException(422, "VOICE_CLONING_NOT_SUPPORTED",
                "the pinned text-to-speech model has no voice cloning or likeness synthesis; the confirmed statement "
                        + "does not change that",
                Map.of("references", List.copyOf(references.keySet()), "voiceCloning", "NOT_SUPPORTED"));
    }

    // ---- shared ----

    static void requireCurrentSynthesis(SpeechRightsGate gate, String tenantId, String principalId, String evidence) {
        requireCurrentSpeech(gate, tenantId, principalId, Operation.TEXT_TO_SPEECH, null, evidence);
    }

    /** Resolve a stock pack from the current verified installation. This is a DEV scope binding,
     * never evidence of a person's consent or production qualification. */
    static SpeechRightsGate.Decision stockVoiceDecision(MediaDevProjectRenderRuntime.RegistrationContext context,
            SpeechRightsGate gate, LocalKokoroTtsProvider provider, String voice, String locale, String purpose) {
        if (provider == null || locale == null || !provider.ready() || !provider.voices().contains(voice)
                || !provider.install().manifest().verifiedLanguages().contains(voiceLanguage(voice))
                || !voiceSupportsLocale(voice, locale)) {
            return SpeechRightsGate.Decision.unavailable();
        }
        return stockVoiceDecision(context, gate, provider.install(), voice, locale, purpose);
    }

    static SpeechRightsGate.Decision stockVoiceDecision(MediaDevProjectRenderRuntime.RegistrationContext context,
            SpeechRightsGate gate, LocalModelInstall install, String voice, String locale, String purpose) {
        if (gate == null || install == null || !install.usable() || !install.stillCurrent()) {
            return SpeechRightsGate.Decision.unavailable();
        }
        try {
            SpeechRightsGate.Decision decision = gate.authorizeStock(context, install, voice, locale, purpose);
            return decision == null ? SpeechRightsGate.Decision.unavailable() : decision;
        }
        catch (RuntimeException unavailable) { return SpeechRightsGate.Decision.unavailable(); }
    }

    static void requireCurrentStockVoice(MediaDevProjectRenderRuntime.RegistrationContext context, SpeechRightsGate gate,
            LocalKokoroTtsProvider provider, String voice, String locale, String purpose, String evidence) {
        requireStockDecision(stockVoiceDecision(context, gate, provider, voice, locale, purpose), evidence);
    }

    static void requireStockDecision(SpeechRightsGate.Decision current, String evidence) {
        requireAllowed(current, Operation.TEXT_TO_SPEECH);
        if (evidence == null || evidence.isBlank() || !current.evidenceRef().equals(evidence)) {
            throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "the stock voice authorization changed");
        }
    }

    static void requireCurrentSpeech(SpeechRightsGate gate, String tenantId, String principalId,
                                     Operation operation, MediaArtifact source, String evidence) {
        SpeechRightsGate.Decision current;
        try {
            current = gate.authorize(tenantId, principalId, operation, source);
        } catch (RuntimeException unavailable) {
            current = null;
        }
        if (current == null) current = SpeechRightsGate.Decision.unavailable();
        requireAllowed(current, operation);
        if (!current.evidenceRef().equals(evidence)) {
            throw new SpeechRefusedException(403, "RIGHTS_DECISION_STALE", "the speech authorization changed");
        }
    }

    static void requireAllowed(SpeechRightsGate.Decision rights, Operation operation) {
        if (rights.outcome() == SpeechRightsGate.Outcome.ALLOWED) return;
        throw new SpeechRefusedException(rights.outcome() == SpeechRightsGate.Outcome.UNAVAILABLE ? 422 : 403,
                rights.code().isBlank() ? "RIGHTS_AUTHORITY_UNAVAILABLE" : rights.code(),
                "source rights and consent do not admit this " + operation.name() + " request",
                Map.of("operation", operation.name()));
    }

    static Map<String, Object> modelRef(LocalModelInstall install, String weightsSha256) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("modelId", install.manifest().modelId());
        model.put("revision", install.manifest().source().revision());
        model.put("weightsSha256", weightsSha256);
        model.put("manifestSha256", install.manifestSha256());
        model.put("licenseSpdx", install.manifest().license().spdx());
        model.put("ownerDecisionDate", install.manifest().ownerDecision().date());
        return model;
    }

    static Map<String, Object> runtimeRef(LocalModelInstall install) {
        var binding = install.manifest().runtime();
        Map<String, Object> ref = new LinkedHashMap<>();
        if (binding != null) {
            ref.put("name", binding.name());
            ref.put("version", binding.version());
            ref.put("revision", binding.revision());
        }
        return ref;
    }

    private static SpeechRefusedException speechFailure(LocalSpeechException failure) {
        return switch (failure.code()) {
            case INVALID_INPUT -> new SpeechRefusedException(422, "SPEECH_INPUT_INVALID", failure.getMessage(), Map.of(), true);
            case TIMEOUT -> new SpeechRefusedException(504, "SPEECH_TIMEOUT", "local inference exceeded its time budget");
            case CANCELLED -> new SpeechRefusedException(503, "SPEECH_CANCELLED", "local inference was cancelled");
            case OUTPUT_TOO_LARGE -> new SpeechRefusedException(422, "SPEECH_LIMIT_EXCEEDED", "output exceeded its ceiling");
            default -> new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE", "local inference failed");
        };
    }

    /**
     * A recognizer worker that ended abnormally (killed, crashed, no valid output) leaves the provider run's outcome
     * unknown: it is reported as SPEECH_OUTCOME_UNKNOWN and the request cannot dispatch again.
     */
    static SpeechRefusedException speechFailure(LocalSpeechException failure, String requestId) {
        SpeechRefusedException cause = speechFailure(failure);
        if (cause.noEffect()) return cause;
        return unknownSpeech(requestId, cause.status(), cause.code(), failure.code().name());
    }

    static SpeechRefusedException speechFailure(LocalTtsException failure, String requestId) {
        SpeechRefusedException cause = speechFailure(failure);
        if (cause.noEffect()) return cause;
        return unknownSpeech(requestId, cause.status(), cause.code(), failure.code().name());
    }

    private static SpeechRefusedException unknownSpeech(String requestId, int causeStatus, String causeCode, String providerCode) {
        return new SpeechRefusedException(503, "SPEECH_OUTCOME_UNKNOWN",
                "the provider outcome is unknown; the original request cannot dispatch again",
                Map.of("requestId", requestId, "registered", false, "retrySafe", false,
                        "causeStatus", causeStatus, "causeCode", causeCode, "providerCode", providerCode));
    }

    private static SpeechRefusedException speechFailure(LocalTtsException failure) {
        return switch (failure.code()) {
            case INVALID_INPUT -> new SpeechRefusedException(422, "SPEECH_INPUT_INVALID", failure.getMessage(), Map.of(), true);
            case VOICE_NOT_ADMITTED -> new SpeechRefusedException(422, "VOICE_NOT_ADMITTED", failure.getMessage(), Map.of(), true);
            case TIMEOUT -> new SpeechRefusedException(504, "SPEECH_TIMEOUT", "local synthesis exceeded its time budget");
            case CANCELLED -> new SpeechRefusedException(503, "SPEECH_CANCELLED", "local synthesis was cancelled");
            case OUTPUT_TOO_LARGE -> new SpeechRefusedException(422, "SPEECH_LIMIT_EXCEEDED", "output exceeded its ceiling");
            // The synthesis process ended without a verified result (killed, crashed or unreadable output): the
            // outcome is UNKNOWN; the original request cannot dispatch again.
            case PROCESS_FAILED, OUTPUT_INVALID -> new SpeechRefusedException(503, "SPEECH_OUTCOME_UNKNOWN",
                    "the synthesis process ended without a verified result; the original request cannot dispatch again");
            case WORKER_UNAVAILABLE, WORKER_BUSY -> new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                    "the local worker did not accept the request", Map.of(), true);
            default -> new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE", "local synthesis failed");
        };
    }

    private SpeechOutput register(MediaDevProjectRenderRuntime.RegistrationContext context, String operationScope,
                                  String tenantId, String principalId, String classification, String lane,
                                  String requestId, byte[] bytes, String contentType, String extension,
                                  String namePrefix, Map<String, Object> lineage, MediaArtifact source,
                                  BoundedProcessRunner.CancellationToken cancellation) {
        requireContext(context, tenantId, principalId, requestId);
        context.authorize(operationScope);
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "speech-output");
        UploadRequest upload = new UploadRequest(tenantId, principalId, namePrefix + "." + extension, contentType,
                bytes.length, sha256, classification, Duration.ofDays(30), metadata);
        String idempotencyKey = "dev-speech:" + lane + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                (tenantId + "\u0000" + principalId + "\u0000" + requestId).getBytes(StandardCharsets.UTF_8));
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            requireSpeechActive(cancellation, requestId);
            registered = registrar.register(context, upload, idempotencyKey, bytes, () -> {
                context.authorize(operationScope);
                if (MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE.equals(operationScope)) {
                    // Transcript and WebVTT are separate durable effects. A revocation between them
                    // must prevent publication of the second artifact even after successful inference.
                    MediaArtifact current = runtime.artifact(tenantId, principalId, MediaArtifactVersionReference.from(source))
                            .filter(found -> found.sha256().equals(source.sha256()))
                            .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                    requireCurrentSpeech(sttGate, tenantId, principalId, Operation.SPEECH_TO_TEXT,
                            current, (String) lineage.get("rightsDecision"));
                } else if (MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE.equals(operationScope)) {
                    requireCurrentStockVoice(context, ttsGate, tts, (String) lineage.get("voice"),
                            (String) lineage.get("locale"), "media.dev.speech.synthesize.v1",
                            (String) lineage.get("rightsDecision"));
                    if (!tts.install().stillCurrent()) {
                        throw new SpeechRefusedException(503, "SPEECH_RUNTIME_UNAVAILABLE",
                                "the synthesis model changed before registration");
                    }
                }
                requireSpeechActive(cancellation, requestId);
            });
        } catch (SpeechRefusedException | MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException
                 | MediaDevProjectRenderRuntime.SourceVersionUnavailableException refusal) {
            throw refusal;
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new SpeechRequestReusedException(conflict);
            }
            throw new SpeechRegistrationFailedException(conflict);
        } catch (RuntimeException failure) {
            throw new SpeechRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new SpeechRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return new SpeechOutput(artifact, lineage, registered.replayed());
    }

    private static void requireContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, String requestId) {
        if (context == null || !tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "speech operation requires a matching server-resolved registration context");
        }
    }

    /** Reopens a registered speech output for its owner; anything else is absent. */
    public Optional<SpeechOutput> reopen(String tenantId, String principalId, String artifactId) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(MediaDevSpeechRuntime::hasValidSpeechOutputLineage)
                .map(MediaDevSpeechRuntime::reopenedOutput);
    }

    /** Reopens only the named immutable version for its owner. */
    public Optional<SpeechOutput> reopen(String tenantId, String principalId, MediaArtifactVersionReference reference) {
        return runtime.artifact(tenantId, principalId, reference)
                .filter(MediaDevSpeechRuntime::hasValidSpeechOutputLineage)
                .map(MediaDevSpeechRuntime::reopenedOutput);
    }

    private static SpeechOutput reopenedOutput(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return new SpeechOutput(artifact, lineage, true);
    }

    private static boolean hasValidSpeechOutputLineage(MediaArtifact artifact) {
        Map<String, Object> metadata = artifact.metadata();
        if (!SCHEMA.equals(metadata.get(SCHEMA_FIELD)) || !"DEV_ONLY".equals(metadata.get("scope"))
                || !isRequestId(metadata.get("requestId")) || !isNonBlank(metadata.get("engine"))
                || !hasModelReference(metadata.get("model")) || !hasRuntimeReference(metadata.get("runtime"))) {
            return false;
        }
        Object kind = metadata.get("kind");
        if (KIND_SYNTHESIS.equals(kind)) return isValidSynthesisLineage(artifact, metadata);
        if (KIND_TRANSCRIPT.equals(kind)) {
            return "application/json".equals(artifact.contentType())
                    && hasSourceReference(metadata.get("source"))
                    && isNonBlank(metadata.get("language"));
        }
        if (KIND_CAPTIONS.equals(kind)) {
            return "text/vtt".equals(artifact.contentType())
                    && hasSourceReference(metadata.get("source"))
                    && isNonBlank(metadata.get("language"))
                    && isNonBlank(metadata.get("transcriptArtifactId"));
        }
        return false;
    }

    private static boolean isValidSynthesisLineage(MediaArtifact artifact, Map<String, Object> metadata) {
        if (!"audio/wav".equals(artifact.contentType()) || !isNonBlank(metadata.get("voice"))
                || !isNonBlank(metadata.get("locale")) || !isSha256(metadata.get("inputTextSha256"))) {
            return false;
        }
        Object rate = metadata.get("speakingRate");
        Object chars = metadata.get("inputTextChars");
        Object audioObject = metadata.get("audio");
        if (!(rate instanceof Number speakingRate) || !Double.isFinite(speakingRate.doubleValue())
                || speakingRate.doubleValue() < 0.5 || speakingRate.doubleValue() > 2.0
                || !(chars instanceof Number inputTextChars) || !Double.isFinite(inputTextChars.doubleValue())
                || inputTextChars.doubleValue() < 1
                || inputTextChars.doubleValue() != Math.rint(inputTextChars.doubleValue())
                || !(audioObject instanceof Map<?, ?> audio)) {
            return false;
        }
        return isNumber(audio.get("sampleRate"), 24_000)
                && isNumber(audio.get("channels"), 1)
                && isNumber(audio.get("bitsPerSample"), 16)
                && audio.get("durationMillis") instanceof Number duration
                && Double.isFinite(duration.doubleValue()) && duration.doubleValue() > 0
                && "NOT_SUPPORTED".equals(audio.get("voiceCloning"));
    }

    private static boolean hasModelReference(Object value) {
        return value instanceof Map<?, ?> model && isNonBlank(model.get("modelId"))
                && isNonBlank(model.get("revision")) && isSha256(model.get("weightsSha256"))
                && isSha256(model.get("manifestSha256")) && isNonBlank(model.get("licenseSpdx"))
                && isNonBlank(model.get("ownerDecisionDate"));
    }

    private static boolean hasRuntimeReference(Object value) {
        if (!(value instanceof Map<?, ?> runtime)) return false;
        // The pin itself and its revision are optional in the manifest; a present pin still needs name and version.
        Object revision = runtime.get("revision");
        return runtime.isEmpty() || isNonBlank(runtime.get("name")) && isNonBlank(runtime.get("version"))
                && (revision == null || revision instanceof String);
    }

    private static boolean hasSourceReference(Object value) {
        return value instanceof Map<?, ?> source && isNonBlank(source.get("artifactId"))
                && isNonBlank(source.get("artifactVersionId")) && isSha256(source.get("sha256"))
                && isNonBlank(source.get("contentType"));
    }

    private static boolean isRequestId(Object value) {
        return value instanceof String id && id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    }

    private static boolean isNonBlank(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    private static boolean isSha256(Object value) {
        return value instanceof String digest && digest.matches("[0-9a-f]{64}");
    }

    private static boolean isNumber(Object value, double expected) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() == expected;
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
}
