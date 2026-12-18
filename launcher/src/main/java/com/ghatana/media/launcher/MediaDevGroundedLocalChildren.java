package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceV1.Box;

import com.ghatana.audio.video.vision.local.LocalVisionEngine;
import com.ghatana.audio.video.vision.local.LocalVisionSidecarClient;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.FrameRequest;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.Roi;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.Recognized;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.Rejected;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceFrameResolution;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceFrameResolved;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceFrameRefused;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.stt.local.LocalMediaAudioExtractor;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Production wiring of the grounded-answer children: real FFmpeg/FFprobe (absolute operator-configured paths, bounded
 * process runner, cleared environment), real whisper.cpp through {@link LocalWhisperCppRunner}, real Florence-2
 * caption/detection and Qwen2.5-VL through the loopback vision sidecar. Generic OCR remains owned by Document
 * Intelligence and is not synthesized into grounded evidence by this local child.
 *
 * <p>Time binding: ffprobe gives the container {@code start_time} and per-stream {@code start_pts}/{@code time_base}.
 * Whisper offsets are admitted only after the decoded sample interval matches the stream origin, sample rate
 * and exact resampled extent. A segment starts at {@code audio.startMicros + segmentMillis * 1000}. Frame evidence uses the decoded
 * frame's own PTS (listed by ffprobe, extracted by frame number) converted with the video stream timebase.
 *
 * @doc.type class
 * @doc.purpose real FFmpeg/Whisper/Florence/Qwen children of the DEV grounded-answer lane
 * @doc.layer product
 * @doc.pattern Adapter
 */
final class MediaDevGroundedLocalChildren implements MediaDevGroundedAnswerRuntime.Children,
        MediaDevGroundedAnswerRuntime.Probe {
    static final int FRAME_SAMPLES = 3;
    static final int MAX_FRAME_INDEX_BYTES = 4 * 1024 * 1024;
    private static final Duration FFMPEG_TIMEOUT = Duration.ofSeconds(120);
    private static final int MAX_PER_FRAME = 12;

    private final Path ffmpeg;
    private final Path ffprobe;
    private final LocalWhisperCppSttProvider stt;
    private final LocalVisionEngine vision;
    private final SceneTextRecognitionService sceneTextRecognition;
    private final MediaRuntimeSceneTextSource sceneTextSource;

    MediaDevGroundedLocalChildren(Path ffmpeg, Path ffprobe, LocalWhisperCppSttProvider stt, LocalVisionEngine vision) {
        this(ffmpeg, ffprobe, stt, vision, null);
    }

    private MediaDevGroundedLocalChildren(Path ffmpeg, Path ffprobe, LocalWhisperCppSttProvider stt,
                                          LocalVisionEngine vision,
                                          DocumentIntelligenceSceneTextFactory.Binding documentIntelligence) {
        if (!ffmpeg.isAbsolute() || !ffprobe.isAbsolute()) {
            throw new IllegalArgumentException("ffmpeg and ffprobe paths must be absolute");
        }
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.stt = stt;
        this.vision = vision;
        this.sceneTextRecognition = documentIntelligence == null ? null : documentIntelligence.recognitionService();
        this.sceneTextSource = documentIntelligence == null ? null : documentIntelligence.sourceResolver();
    }

    /** Null unless FFmpeg, FFprobe and the vision engine are all configured: nothing is resolved through PATH. */
    static MediaDevGroundedLocalChildren from(Map<String, String> environment, LocalVisionEngine vision,
                                              LocalWhisperCppSttProvider stt) {
        return from(environment, vision, stt, java.util.Optional.empty());
    }

    static MediaDevGroundedLocalChildren from(Map<String, String> environment, LocalVisionEngine vision,
                                              LocalWhisperCppSttProvider stt,
                                              java.util.Optional<DocumentIntelligenceSceneTextFactory.Binding> documentIntelligence) {
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        if (vision == null || ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) return null;
        return new MediaDevGroundedLocalChildren(Path.of(ffmpeg), Path.of(ffprobe), stt, vision,
                documentIntelligence.orElse(null));
    }

    // ---- probe ----

    @Override
    public MediaDevGroundedClock probe(MediaDevGroundedAnswerRuntime.Source source) throws IOException {
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-v", "error",
                "-of", "json", "-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate",
                source.file().toString()), source.file().getParent(), Map.of(), FFMPEG_TIMEOUT, 256 * 1024, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, source.file(), Long.MAX_VALUE);
        if (!result.succeeded()) {
            throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_UNDETERMINED",
                    "ffprobe could not read the source");
        }
        return MediaDevGroundedClock.parse(result.stdout(), source.artifact().sha256());
    }

    @Override
    public void revalidateSource(com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact,
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
        // No DI binding means the mandatory DI child itself reports UNAVAILABLE before any inference.
        if (sceneTextSource == null) return;
        var status = sceneTextSource.revalidateGroundedSource(artifact, principal);
        if (status == SceneTextRecognitionService.SourceStatus.UNAVAILABLE) {
            throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "The exact source authorization could not be checked");
        }
        if (status != SceneTextRecognitionService.SourceStatus.ADMITTED) {
            throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(403, "SOURCE_AUTHORIZATION_DENIED",
                    "Current source rights and consent do not authorize this exact version and purpose");
        }
    }

    // ---- Document Intelligence child ----

    @Override
    public MediaDevGroundedAnswerRuntime.ChildResult documentIntelligence(
            MediaDevGroundedAnswerRuntime.Source source, MediaDevGroundedClock clock,
            MediaDevGroundedClock.Pin pin) {
        if (sceneTextRecognition == null || sceneTextSource == null) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                    MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "DOCUMENT_INTELLIGENCE_NOT_CONFIGURED");
        }
        try {
            long[] ptsList = framePts(source, clock);
            if (ptsList.length == 0) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                        MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_INDEX_UNAVAILABLE");
            }
            var guided = source.guidedFrames(ptsList);
            List<Integer> chosen = guided == null ? sampledFrames(ptsList, clock.video())
                    : guided.stream().map(MediaDevGroundedSpeechFrames.Selection::ordinal).toList();
            if (chosen.isEmpty()) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                        MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_TIME_NOT_REPRESENTABLE");
            }
            List<MediaDevGroundedEvidence.Item> items = new ArrayList<>();
            Map<String, Object> model = Map.of("providerRef", "ghatana.paddleocr",
                    "providerVersion", "0.1.0", "modelRef", "PP-OCRv5-en",
                    "modelVersion", "PP-OCRv5-local-en", "workerCapabilityVersion", "document-intelligence-worker.v1");
            int dropped = 0;
            int frameIndex = 0;
            List<MediaDevGroundedAnswerRuntime.SceneTextFrame> sampledCrops = new ArrayList<>();
            List<MediaDevGroundedEvidence.Item> derivedLines = new ArrayList<>();
            for (int frameNumber : chosen) {
                long ptsTicks = ptsList[frameNumber];
                long ptsUs = MediaDevGroundedClock.ticksToMicros(ptsTicks,
                        clock.video().timebaseNum(), clock.video().timebaseDen());
                Roi roi = new Roi(0, 0, clock.video().width(), clock.video().height());
                SceneTextRecognitionService.CropRequest frameRequest = new SceneTextRecognitionService.CropRequest(
                        source.artifact().tenantId(), source.authenticatedPrincipal().principalId(),
                        MediaDevGroundedAnswerRuntime.PROCESSING_PURPOSE, source.artifact().artifactId(),
                        source.artifact().version().value(), Integer.toString(frameNumber), ptsUs,
                        clock.video().width(), clock.video().height(), roi, "image/png",
                        source.authenticatedPrincipal());
                var frameOutcome = sceneTextSource.resolveSourceFrame(frameRequest);
                if (frameOutcome instanceof SourceFrameRefused refused) {
                    return failedSource(refused.status());
                }
                SourceFrameResolution sourceFrame = ((SourceFrameResolved) frameOutcome).metadata();
                if (sourceFrame.frameNumber() != frameNumber || sourceFrame.ptsUs() != ptsUs
                        || !sourceFrame.sourceTimestampKnown() || sourceFrame.sourcePts() != ptsTicks
                        || sourceFrame.timeBaseNumerator() != clock.video().timebaseNum()
                        || sourceFrame.timeBaseDenominator() != clock.video().timebaseDen()
                        || !sourceFrame.tenantId().equals(source.artifact().tenantId())
                        || !sourceFrame.principalId().equals(source.authenticatedPrincipal().principalId())
                        || !sourceFrame.sourceArtifactId().equals(source.artifact().artifactId())
                        || !sourceFrame.sourceSha256().equals(source.artifact().sha256())
                        || !roi.equals(sourceFrame.roi())
                        || sourceFrame.frameWidth() != clock.video().width()
                        || sourceFrame.frameHeight() != clock.video().height()
                        || !sourceFrame.sourceVersion().equals(source.artifact().version().value())
                        || !sourceFrame.frameSha256().matches("[a-f0-9]{64}")
                        || !sourceFrame.cropSha256().matches("[a-f0-9]{64}")) {
                    return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                            MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_BINDING_MISMATCH");
                }
                String operationId = source.requestId() + ".di." + frameNumber;
                FrameRequest request = new FrameRequest(operationId, source.artifact().tenantId(),
                        source.authenticatedPrincipal().principalId(), MediaDevGroundedAnswerRuntime.PROCESSING_PURPOSE,
                        source.artifact().artifactId(), source.artifact().version().value(),
                        Integer.toString(frameNumber), ptsUs, sourceFrame.frameWidth(), sourceFrame.frameHeight(),
                        roi, "image/png", null, sourceFrame.frameSha256(), null, java.util.Optional.of("en"),
                        source.authenticatedPrincipal());
                SceneTextRecognitionService.Outcome outcome = sceneTextRecognition.recognize(request,
                        com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceV1.Cancellation.none());
                if (outcome instanceof Rejected rejected) return rejectedDocumentIntelligence(rejected);
                Recognized recognized = (Recognized) outcome;
                var binding = recognized.videoFrameBinding();
                var provenance = recognized.provenance();
                if (!model.get("providerRef").equals(provenance.providerRef())
                        || !model.get("providerVersion").equals(provenance.providerVersion())
                        || !model.get("modelRef").equals(provenance.modelRef().orElse(null))
                        || !model.get("modelVersion").equals(provenance.modelVersion().orElse(null))) {
                    return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                            MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "DOCUMENT_INTELLIGENCE_PROVENANCE_MISMATCH");
                }
                if (!operationId.equals(recognized.operationId())
                        || !source.artifact().tenantId().equals(recognized.tenantId())
                        || !recognized.sourceVersion().equals(source.artifact().version().value())
                        || !recognized.sourceArtifactId().equals(source.artifact().artifactId())
                        || !recognized.frameId().equals(Integer.toString(frameNumber))
                        || recognized.ptsUs() != ptsUs
                        || binding == null || binding.frameNumber() != frameNumber || binding.sourcePts() != ptsTicks
                        || binding.timeBaseNumerator() != clock.video().timebaseNum()
                        || binding.timeBaseDenominator() != clock.video().timebaseDen()
                        || !binding.roi().equals(roi) || !binding.sourceSha256().equals(source.artifact().sha256())
                        || !binding.frameSha256().equals(sourceFrame.frameSha256())
                        || !binding.cropSha256().equals(sourceFrame.cropSha256())) {
                    return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                            MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_BINDING_MISMATCH");
                }
                sampledCrops.add(new MediaDevGroundedAnswerRuntime.SceneTextFrame(
                            frameNumber, ptsTicks, clock.video().timebase(), ptsUs, binding.frameWidth(),
                            binding.frameHeight(), binding.frameSha256(), binding.cropSha256()));
                MediaDevGroundedEvidence.Frame frame = new MediaDevGroundedEvidence.Frame(ptsTicks,
                        clock.video().timebase(), sourceFrame.frameWidth(), sourceFrame.frameHeight(), frameNumber);
                List<MediaDevGroundedEvidence.Item> frameItems = new ArrayList<>();
                for (var observation : recognized.observations()) {
                    if (items.size() >= MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_ITEMS) {
                        dropped++;
                        continue;
                    }
                    var box = observation.frameBox();
                    var item = new MediaDevGroundedEvidence.Item("DI" + frameIndex + "." + items.size(),
                            MediaDevGroundedEvidence.Kind.FRAME_TEXT, ptsUs, ptsUs, frame,
                            pixelBox(box, frame),
                            observation.text(), "Document Intelligence/ghatana.paddleocr@0.1.0/PP-OCRv5-en");
                    items.add(item);
                    frameItems.add(item);
                }
                if (guided != null) derivedLines.addAll(MediaDevGroundedTextLines.derive(frameItems, frameIndex));
                frameIndex++;
            }
            for (var line : derivedLines) {
                if (items.size() >= MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_ITEMS) break;
                items.add(line);
            }
            return new MediaDevGroundedAnswerRuntime.ChildResult("DOCUMENT_INTELLIGENCE",
                    MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED, pin, items, model,
                    items.isEmpty() ? "NO_SCENE_TEXT_DETECTED" : "", dropped, null,
                    sampledCrops);
        } catch (MediaDevGroundedClock.ClockBindingException refused) {
            throw refused;
        } catch (IOException failure) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_INDEX_UNAVAILABLE");
        } catch (RuntimeException failure) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "DOCUMENT_INTELLIGENCE_FAILED");
        }
    }

    static List<Integer> sampledFrames(long[] pts, MediaDevGroundedClock.Stream stream) {
        // The scene-text contract requires exact integer microseconds, including on VFR streams.
        // Keep original ordinals and sample across only the representable PTS positions.
        var scaled = java.math.BigInteger.valueOf(stream.timebaseNum()).multiply(java.math.BigInteger.valueOf(1_000_000));
        var denominator = java.math.BigInteger.valueOf(stream.timebaseDen());
        long step = denominator.divide(denominator.gcd(scaled)).longValueExact();
        List<Integer> eligible = new ArrayList<>();
        for (int i = 0; i < pts.length; i++) {
            if (pts[i] >= 0 && pts[i] % step == 0) eligible.add(i);
        }
        int frameCount = eligible.size();
        int samples = Math.min(FRAME_SAMPLES, frameCount);
        List<Integer> chosen = new ArrayList<>();
        for (int i = 0; i < samples; i++) {
            int index = samples == 1 ? 0 : (int) Math.round(i * (frameCount - 1) / (double) (samples - 1));
            chosen.add(eligible.get(index));
        }
        return chosen;
    }

    private static MediaDevGroundedAnswerRuntime.ChildResult failedSource(
            com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceStatus status) {
        return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                status == com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceStatus.UNAVAILABLE
                        ? MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE
                        : MediaDevGroundedAnswerRuntime.ChildStatus.FAILED,
                status == com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService.SourceStatus.UNAVAILABLE
                        ? "SOURCE_AUTHORITY_UNAVAILABLE" : "SOURCE_AUTHORIZATION_DENIED");
    }

    private static MediaDevGroundedAnswerRuntime.ChildResult rejectedDocumentIntelligence(Rejected rejected) {
        MediaDevGroundedAnswerRuntime.ChildStatus status = switch (rejected.code()) {
            case UNKNOWN_OUTCOME -> MediaDevGroundedAnswerRuntime.ChildStatus.OUTCOME_UNKNOWN;
            case DEADLINE_EXCEEDED -> MediaDevGroundedAnswerRuntime.ChildStatus.TIMED_OUT;
            case DI_UNAVAILABLE, SOURCE_UNAVAILABLE -> MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE;
            default -> MediaDevGroundedAnswerRuntime.ChildStatus.FAILED;
        };
        return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE", status,
                "DOCUMENT_INTELLIGENCE_" + rejected.code().name());
    }

    // ---- speech child ----

    static boolean matchesAudioClock(MediaDevGroundedClock.Stream audio, LocalMediaAudioExtractor.AudioSpan span,
                                     PcmWav.Pcm decoded) {
        if (span == null || !audio.present() || audio.timebaseNum() != 1 || audio.timebaseDen() != span.sampleRate()
                || audio.startPts() != span.startPts() || audio.sampleRate() != span.sampleRate()
                || span.sampleCount() < 1 || decoded.sampleRate() != 16_000) return false;
        Long expected = MultimodalOperationSpec.mapExtentToSourceTicks(span.sampleCount(), span.sampleRate(), 16_000);
        return expected != null && expected == decoded.samples().length;
    }

    static boolean withinAudio(LocalWhisperCppRunner.Segment segment, int decodedSamples) {
        return segment.startMillis() >= 0 && segment.endMillis() > segment.startMillis()
                && segment.endMillis() <= decodedSamples / 16L;
    }

    @Override
    public MediaDevGroundedAnswerRuntime.ChildResult speech(MediaDevGroundedAnswerRuntime.Source source,
                                                           MediaDevGroundedClock clock,
                                                           MediaDevGroundedClock.Pin pin, String language) {
        LocalWhisperCppRunner runner = stt == null ? null : stt.runner();
        if (runner == null) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "SPEECH_RUNTIME_UNAVAILABLE");
        }
        if (!clock.pin(source.artifact().versionId(), source.artifact().sha256()).equals(pin)) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_CLOCK_MISMATCH");
        }
        if (!clock.audio().present()) {
            return new MediaDevGroundedAnswerRuntime.ChildResult("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED, pin, List.of(), Map.of(),
                    "NO_AUDIO_STREAM", 0, null);
        }
        if (!stt.install().manifest().verifiedLanguages().contains(language)) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "LANGUAGE_UNSUPPORTED");
        }
        try {
            var extractor = LocalMediaAudioExtractor.forExecutable(ffmpeg, FFMPEG_TIMEOUT);
            if (extractor == null) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                        MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "AUDIO_EXTRACTION_FAILED");
            }
            var extracted = extractor.extractStaged(source.file(), FFMPEG_TIMEOUT,
                    BoundedProcessRunner.CancellationToken.NEVER, ffprobe);
            var decoded = PcmWav.decode(extracted.wav());
            if (!matchesAudioClock(clock.audio(), extracted.span().orElse(null), decoded)) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                        MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_CLOCK_MISMATCH");
            }
            byte[] mono16k = PcmWav.encode(decoded);
            LocalWhisperCppRunner.Transcription transcription = runner.transcribe(mono16k, language,
                    Duration.ofMinutes(5), BoundedProcessRunner.CancellationToken.NEVER);
            if (!stt.install().stillCurrent()) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                        MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "SPEECH_RUNTIME_CHANGED");
            }
            long audioStart = clock.audio().startMicros();
            List<MediaDevGroundedEvidence.Item> items = new ArrayList<>();
            int n = 0;
            for (LocalWhisperCppRunner.Segment segment : transcription.segments()) {
                String text = segment.text() == null ? "" : segment.text().strip();
                if (text.isEmpty()) continue;
                if (!withinAudio(segment, decoded.samples().length)) {
                    return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                            MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_CLOCK_MISMATCH");
                }
                items.add(new MediaDevGroundedEvidence.Item("T" + n++, MediaDevGroundedEvidence.Kind.TRANSCRIPT_SEGMENT,
                        Math.addExact(audioStart, segment.startMillis() * 1000L),
                        Math.addExact(audioStart, segment.endMillis() * 1000L), null,
                        null, text, "whisper.cpp/" + stt.modelKey()));
            }
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("id", stt.modelKey());
            model.put("engine", "whisper.cpp/" + stt.providerVersion());
            model.put("modelSha256", transcription.modelSha256());
            model.put("language", language);
            return new MediaDevGroundedAnswerRuntime.ChildResult("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED, pin, items, model,
                    items.isEmpty() ? "NO_SPEECH_DETECTED" : "", 0, null);
        } catch (LocalSpeechException failure) {
            // A recognizer that could not start is UNAVAILABLE (nothing ran), one that ended abnormally may have run
            // (UNKNOWN) and a deadline miss is TIMED_OUT; only a definite input/limit refusal is a plain failure.
            MediaDevGroundedAnswerRuntime.ChildStatus status = switch (failure.code()) {
                case RUNTIME_UNAVAILABLE -> MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE;
                case PROCESS_FAILED, OUTPUT_INVALID -> MediaDevGroundedAnswerRuntime.ChildStatus.OUTCOME_UNKNOWN;
                case TIMEOUT -> MediaDevGroundedAnswerRuntime.ChildStatus.TIMED_OUT;
                default -> MediaDevGroundedAnswerRuntime.ChildStatus.FAILED;
            };
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT", status, "STT_" + failure.code().name());
        } catch (ArithmeticException overflow) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_CLOCK_MISMATCH");
        }
    }

    // ---- vision child ----

    @Override
    public MediaDevGroundedAnswerRuntime.ChildResult vision(MediaDevGroundedAnswerRuntime.Source source,
                                                           MediaDevGroundedClock clock,
                                                           MediaDevGroundedClock.Pin pin) {
        try {
            long[] ptsList = source.framePts();
            if (ptsList == null || ptsList.length == 0) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                        MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "SOURCE_FRAME_INDEX_UNAVAILABLE");
            }
            var guided = source.guidedFrames(ptsList);
            List<Integer> chosen = new ArrayList<>();
            if (guided != null) {
                chosen.addAll(guided.stream().map(MediaDevGroundedSpeechFrames.Selection::ordinal).toList());
            } else {
                int samples = Math.min(FRAME_SAMPLES, ptsList.length);
                for (int i = 0; i < samples; i++) {
                    int index = samples == 1 ? 0 : (int) Math.round(i * (ptsList.length - 1) / (double) (samples - 1));
                    chosen.add(index);
                }
            }
            List<MediaDevGroundedEvidence.Item> items = new ArrayList<>();
            Map<String, Object> model = null;
            byte[] firstFrame = null;
            int dropped = 0;
            for (int f = 0; f < chosen.size(); f++) {
                int frameNumber = chosen.get(f);
                byte[] png = extractFrame(source, frameNumber);
                if (firstFrame == null) firstFrame = png;
                Map<String, Object> inference = vision.analyze(png, MediaDevProjectRenderRuntime.sha256Hex(png),
                        Set.of("caption", "detect"));
                if (model == null) {
                    @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) inference.get("model");
                    model = m;
                }
                @SuppressWarnings("unchecked") Map<String, Object> input = (Map<String, Object>) inference.get("input");
                int width = ((Number) input.get("width")).intValue();
                int height = ((Number) input.get("height")).intValue();
                long ptsTicks = ptsList[frameNumber];
                long micros = MediaDevGroundedClock.ticksToMicros(ptsTicks, clock.video().timebaseNum(),
                        clock.video().timebaseDen());
                MediaDevGroundedEvidence.Frame frame = new MediaDevGroundedEvidence.Frame(ptsTicks,
                        clock.video().timebase(), width, height, frameNumber);
                @SuppressWarnings("unchecked") Map<String, Object> results = (Map<String, Object>) inference.get("results");
                String origin = "florence-2-large (local, not Document Intelligence)";
                String caption = String.valueOf(results.getOrDefault("caption", "")).strip();
                if (!caption.isEmpty()) {
                    var original = new MediaDevGroundedEvidence.Item("F" + f, MediaDevGroundedEvidence.Kind.FRAME,
                            micros, micros, frame, null, caption, origin);
                    items.add(original);
                    if (guided != null) items.addAll(MediaDevGroundedFrameSentences.derive(original));
                }
                int o = 0;
                if (results.get("objects") instanceof List<?> objects) {
                    for (Object raw : objects) {
                        if (o >= MAX_PER_FRAME) break;
                        Map<?, ?> object = (Map<?, ?>) raw;
                        Map<?, ?> box = (Map<?, ?>) object.get("boundingBox");
                        String label = String.valueOf(object.get("label")).strip();
                        if (label.isEmpty() || box == null) continue;
                        items.add(new MediaDevGroundedEvidence.Item("F" + f + ".O" + o++,
                                MediaDevGroundedEvidence.Kind.FRAME_OBJECT, micros, micros, frame,
                                new MediaDevGroundedEvidence.Box(num(box.get("x")), num(box.get("y")),
                                        num(box.get("width")), num(box.get("height"))), label, origin));
                    }
                }
            }
            return new MediaDevGroundedAnswerRuntime.ChildResult("VISION",
                    MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED, pin, items, model, "", dropped, firstFrame);
        } catch (LocalVisionEngine.NotAdmittedException refusal) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                    MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "LOCAL_MODEL_NOT_ADMITTED:" + refusal.code());
        } catch (LocalVisionSidecarClient.SidecarUnavailableException unavailable) {
            return switch (unavailable.reach()) {
                // The connection was never established: nothing ran.
                case NOT_REACHED -> MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                        MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE, "LOCAL_VISION_SIDECAR_UNREACHABLE");
                case TIMED_OUT -> MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                        MediaDevGroundedAnswerRuntime.ChildStatus.TIMED_OUT, "LOCAL_VISION_TIMEOUT");
                // The sidecar was lost mid-inference: whether the model finished is unknown.
                case CONNECTION_LOST -> MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                        MediaDevGroundedAnswerRuntime.ChildStatus.OUTCOME_UNKNOWN, "LOCAL_VISION_SIDECAR_UNAVAILABLE");
            };
        } catch (LocalVisionSidecarClient.SidecarRejectedException rejected) {
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                    MediaDevVisionRuntime.providerFailure(rejected)
                            ? MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE
                            : MediaDevGroundedAnswerRuntime.ChildStatus.FAILED,
                    "LOCAL_VISION_REJECTED:" + rejected.code());
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof MediaDevGroundedClock.ClockBindingException refused) throw refused;
            return MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, "FRAME_PROCESSING_FAILED");
        }
    }

    private static double num(Object value) {
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    /** Decoded frame PTS values (video stream ticks) in decoded ordinal order. */
    @Override
    public long[] framePts(MediaDevGroundedAnswerRuntime.Source source, MediaDevGroundedClock clock)
            throws IOException {
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-v", "error",
                "-select_streams", "v:0", "-show_frames", "-show_entries", "frame=pts:frame_side_data=", "-of", "flat",
                source.file().toString()),
                source.file().getParent(), Map.of(), FFMPEG_TIMEOUT, MAX_FRAME_INDEX_BYTES, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, source.file(), Long.MAX_VALUE);
        if (!result.succeeded()) throw new IOException("frame index unavailable");
        return parseFrameIndex(result.stdout());
    }

    static long[] parseFrameIndex(byte[] output) throws IOException {
        List<Long> pts = new ArrayList<>();
        for (String line : new String(output, StandardCharsets.US_ASCII).split("\\R")) {
            String trimmed = line.strip();
            String prefix = "frames.frame." + pts.size() + ".pts=";
            if (!trimmed.startsWith(prefix)) {
                throw new IOException("frame index contains a frame without PTS");
            }
            try {
                pts.add(Long.parseLong(trimmed.substring(prefix.length())));
            } catch (NumberFormatException invalidPts) {
                throw new IOException("frame index contains an invalid PTS", invalidPts);
            }
        }
        return pts.stream().mapToLong(Long::longValue).toArray();
    }

    private byte[] extractFrame(MediaDevGroundedAnswerRuntime.Source source, int frameNumber) throws IOException {
        Path out = source.file().resolveSibling("frame-" + frameNumber + ".png");
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-v",
                "error", "-i", source.file().toString(), "-map", "0:v:0", "-vf", "select=gte(n\\," + frameNumber + ")",
                "-frames:v", "1", "-fps_mode", "passthrough", "-f", "image2", "-c:v", "png", "-y", out.toString()),
                source.file().getParent(), Map.of(), FFMPEG_TIMEOUT, 1024, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, out, 64L * 1024 * 1024);
        if (!result.succeeded() || !Files.isRegularFile(out) || Files.size(out) == 0) {
            throw new IOException("frame extraction did not produce a frame");
        }
        return Files.readAllBytes(out);
    }

    // ---- answer ----

    @Override
    public MediaDevGroundedAnswerRuntime.Answered answer(byte[] framePng, String prompt,
                                                        Map<String, List<String>> evidenceGroups) {
        try {
            // Grounded replies use a compact JSON claim format. Bound CPU generation independently of
            // the general image-question endpoint, which retains its own larger budget.
            Map<String, Object> inference = vision.askGrounded(framePng, MediaDevProjectRenderRuntime.sha256Hex(framePng),
                    prompt, MediaDevGroundedEvidence.MAX_ANSWER_TOKENS, evidenceGroups);
            @SuppressWarnings("unchecked") Map<String, Object> model = (Map<String, Object>) inference.get("model");
            return new MediaDevGroundedAnswerRuntime.Answered(String.valueOf(inference.get("answer")), model);
        } catch (LocalVisionEngine.NotAdmittedException refusal) {
            throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503, "LOCAL_MODEL_NOT_ADMITTED",
                    "the answering model is not digest-qualified; nothing was dispatched",
                    Map.of("modelId", refusal.modelId(), "reason", refusal.code()));
        } catch (LocalVisionSidecarClient.SidecarUnavailableException unavailable) {
            switch (unavailable.reach()) {
                case NOT_REACHED -> throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503,
                        "GROUNDED_UNAVAILABLE", "the answering model's sidecar could not be reached; nothing ran, "
                        + "nothing was registered and the same requestId may be retried");
                case TIMED_OUT -> throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(504,
                        "GROUNDED_TIMEOUT", "the answering model exceeded its time budget and was abandoned; nothing "
                        + "was registered and the same requestId may be retried");
                default -> throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503, "GROUNDED_OUTCOME_UNKNOWN",
                        "the vision sidecar was lost while answering; the outcome is unknown, nothing was registered "
                                + "and the same requestId may be retried");
            }
        } catch (LocalVisionSidecarClient.SidecarRejectedException rejected) {
            if (MediaDevVisionRuntime.providerFailure(rejected)) {
                throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503, "GROUNDED_UNAVAILABLE",
                        "the answering model failed to serve the request (" + rejected.code() + "); no answer was "
                                + "produced and nothing was registered");
            }
            throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(502, "GROUNDED_ANSWER_FAILED",
                    "the answering model rejected the request (" + rejected.code() + ")");
        }
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("florence", vision.florenceAdmission().state().name());
        out.put("qwen", vision.qwenAdmission().state().name());
        out.put("sidecarHealthy", vision.sidecarHealthy());
        out.put("speechToText", stt != null && stt.runner() != null ? "AVAILABLE" : "UNAVAILABLE");
        out.put("documentIntelligence", documentIntelligenceStatus());
        return out;
    }

    private Map<String, Object> documentIntelligenceStatus() {
        boolean configured = sceneTextRecognition != null && sceneTextSource != null;
        return configured
                ? Map.of("kind", "DOCUMENT_INTELLIGENCE", "status", "CONFIGURED", "binding", "CONFIGURED",
                        "health", "NOT_CHECKED")
                : MediaDevGroundedAnswerRuntime.documentIntelligenceUnavailable();
    }

    static MediaDevGroundedEvidence.Box pixelBox(Box normalized, MediaDevGroundedEvidence.Frame frame) {
        return new MediaDevGroundedEvidence.Box(normalized.x() * frame.width(), normalized.y() * frame.height(),
                normalized.width() * frame.width(), normalized.height() * frame.height());
    }
}
