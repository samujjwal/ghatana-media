package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import com.ghatana.tts.local.LocalKokoroTtsProvider;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Host composition of the DEV_ONLY translation and dubbing routes. The translation engine is the local vision engine
 * (Qwen2.5-VL, text-only; models root, sidecar URL and token), synthesis is the verified local Kokoro install, and tempo
 * adjustment needs the absolute {@code MEDIA_DEV_RENDER_FFMPEG}. Anything absent is reported as unavailable by the routes
 * rather than faked; when neither the engine nor the synthesizer is configured there are no routes. The rights resolver
 * defaults to the fail-closed one.
 */
final class MediaDevDubbingComposition {
    static final String RECORDER_FFMPEG = "MEDIA_DEV_RECORDER_FFMPEG";
    static final String RECORDER_FFPROBE = "MEDIA_DEV_RECORDER_FFPROBE";

    private MediaDevDubbingComposition() { }

    record RecorderTools(Path ffmpeg, Path ffprobe) { }

    static RecorderTools recorderTools(Map<String, String> environment) {
        String ffmpeg = environment.get(RECORDER_FFMPEG);
        String ffprobe = environment.get(RECORDER_FFPROBE);
        boolean explicit = (ffmpeg != null && !ffmpeg.isBlank()) || (ffprobe != null && !ffprobe.isBlank());
        if (!explicit) {
            ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
            ffprobe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        }
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) {
            if (explicit) throw new IllegalArgumentException("both recorder executable paths are required");
            return new RecorderTools(null, null);
        }
        Path encoder = Path.of(ffmpeg), probe = Path.of(ffprobe);
        if (!encoder.isAbsolute() || !probe.isAbsolute() || !encoder.equals(encoder.normalize())
                || !probe.equals(probe.normalize())) {
            throw new IllegalArgumentException("recorder executable paths must be absolute and normalized");
        }
        String encoderPin = environment.get(MediaDevCompositeRenderRuntime.RECORDER_FFMPEG_PIN_ENV);
        String probePin = environment.get(MediaDevCompositeRenderRuntime.RECORDER_FFPROBE_PIN_ENV);
        if ((encoderPin == null) != (probePin == null)
                || (encoderPin != null && (!encoderPin.matches("[0-9a-f]{64}") || !probePin.matches("[0-9a-f]{64}")))) {
            throw new IllegalArgumentException("both recorder executable digests are required");
        }
        if (explicit && encoderPin == null) throw new IllegalArgumentException("explicit recorder tools require both digests");
        return new RecorderTools(encoder, probe);
    }

    static MediaDevDubRoutes compose(MediaRuntime runtime, Map<String, String> environment,
                                     Map<String, String> speechEnvironment, RightsConsentResolver resolver,
                                     MediaDevRequestLedger ledger, MediaDevSpeechRuntime speech, MediaDevRightsRuntime derivedRights) {
        var vision = MediaLocalVisionComposition.engineFrom(environment).orElse(null);
        LocalKokoroTtsProvider tts = LocalKokoroTtsProvider.fromEnvironment(speechEnvironment);
        LocalWhisperCppSttProvider stt = LocalWhisperCppSttProvider.fromEnvironment(speechEnvironment);
        if (vision == null && tts == null) return null;
        MediaDevDubSupport support = new MediaDevDubSupport(runtime,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), resolver).withDerivedRights(derivedRights);
        MediaDevTranslationRuntime translations = new MediaDevTranslationRuntime(runtime, support,
                vision == null ? null : MediaDevTranslationRuntime.localEngine(vision),
                () -> speechLanguages(stt, tts), ledger);
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        MediaDevDubTiming.TempoAdjuster tempo = ffmpeg == null || ffmpeg.isBlank() ? null
                : MediaDevDubbingRuntime.ffmpegTempo(Path.of(ffmpeg));
        MediaDevDubbingRuntime dubbing = new MediaDevDubbingRuntime(runtime, support, translations, speech,
                tts == null ? null : MediaDevDubbingRuntime.localSynthesizer(tts), tempo,
                MediaDevSpeechRuntime.canonicalJobLaneTtsGate(runtime), ledger);
        RecorderTools recorder = recorderTools(environment);
        var muxer = new MediaDevDubVideoMuxer(recorder.ffmpeg(), recorder.ffprobe(),
                environment.get(MediaDevCompositeRenderRuntime.RECORDER_FFMPEG_PIN_ENV),
                environment.get(MediaDevCompositeRenderRuntime.RECORDER_FFPROBE_PIN_ENV));
        return new MediaDevDubRoutes(translations, dubbing, runtime)
                .withVideoRuntime(new MediaDevDubVideoRuntime(runtime, support, dubbing, ledger, muxer));
    }

    /** Languages verified by every installed speech manifest (Whisper and Kokoro); empty when none is usable. */
    static Set<String> speechLanguages(LocalWhisperCppSttProvider stt, LocalKokoroTtsProvider tts) {
        Set<String> languages = null;
        if (stt != null && stt.install() != null && stt.install().usable()) {
            languages = new HashSet<>(stt.install().manifest().verifiedLanguages());
        }
        if (tts != null && tts.install() != null && tts.install().usable()) {
            if (languages == null) languages = new HashSet<>(tts.install().manifest().verifiedLanguages());
            else languages.retainAll(tts.install().manifest().verifiedLanguages());
        }
        return languages == null ? Set.of() : languages;
    }
}
