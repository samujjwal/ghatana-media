/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maps each supported Media agent tool's declared intent to a launcher operation, and refuses (typed, no dispatch)
 * everything the launcher operation cannot honour truthfully. Multimodal inference has a structural canonical
 * request mapper, but remains unadmitted until owner-backed reference/profile/rights resolution and canonical
 * runtime submit/result readback are wired and admitted.
 *
 * <table>
 *   <caption>tool to launcher operation</caption>
 *   <tr><td>av.speech-to-text</td><td>POST /dev/v1/speech/transcriptions (local Whisper; PROCESSING rights admission of the exact version)</td></tr>
 *   <tr><td>av.text-to-speech</td><td>POST /dev/v1/speech/syntheses (local Kokoro stock voice, WAV artifact)</td></tr>
 *   <tr><td>av.vision-analysis</td><td>POST /dev/v1/vision/analyses (local Florence-2: detect, ocr, caption)</td></tr>
 *   <tr><td>av.multimodal-inference</td><td>NOT_ADMITTED (owner-backed resolution and canonical runtime submit/result path are not admitted)</td></tr>
 * </table>
 *
 * @doc.type class
 * @doc.purpose tool-call to launcher-call planning and typed refusal
 * @doc.layer product
 * @doc.pattern Mapper
 */
final class MediaDelegatedPlans {

    /** The call is valid but outside what the delegated launcher operation can do: a typed NOT_ADMITTED refusal. */
    static final class NotAdmittedException extends RuntimeException {
        NotAdmittedException(String code) { super(code, null, false, false); }
    }

    private MediaDelegatedPlans() { }

    /** Plans the call for the envelope's tool, or null for a tool this delegate does not cover. */
    static MediaLauncherDelegate.Call plan(ToolExecutionEnvelope envelope, ToolContract contract) {
        return switch (envelope.toolId()) {
            case SpeechToTextToolHandler.TOOL_ID -> speechToText(envelope, contract);
            case TextToSpeechToolHandler.TOOL_ID -> textToSpeech(envelope, contract);
            case VisionAnalysisToolHandler.TOOL_ID -> vision(envelope, contract);
            case MultimodalInferenceToolHandler.TOOL_ID -> multimodal(envelope, contract);
            default -> null;
        };
    }

    /** Shared handler tail: plan, then execute or return the typed refusal. */
    static io.activej.promise.Promise<ToolExecutionResult> run(MediaLauncherDelegate delegate,
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal,
            ToolExecutionEnvelope envelope, ToolContract contract, Instant start, String inputInvalidCode,
            Set<String> knownValidationCodes) {
        final MediaLauncherDelegate.Call call;
        try {
            call = plan(envelope, contract);
        } catch (NotAdmittedException refused) {
            return io.activej.promise.Promise.of(MediaLauncherDelegate.notAdmitted(envelope, refused.getMessage(), start));
        } catch (RuntimeException invalid) {
            String message = invalid.getMessage();
            String code = message != null && (knownValidationCodes.contains(message) || message.startsWith("SOURCE_"))
                    ? message : inputInvalidCode;
            return io.activej.promise.Promise.of(MediaLauncherDelegate.invalid(envelope, code, start));
        }
        return delegate.execute(envelope, principal, call, start);
    }

    private static MediaLauncherDelegate.Call speechToText(ToolExecutionEnvelope envelope, ToolContract contract) {
        Map<String, Object> input = AgentToolInput.checked(envelope, contract, SpeechToTextToolHandler.TOOL_ID,
                Set.of("audioSource", "languageCode", "enableDiarization", "model", "sourceArtifactVersion"));
        String source = AgentToolInput.source(input, "audioSource", "audioBytes", 20 * 1024 * 1024, false);
        String language = AgentToolInput.languageTag(input.get("languageCode"), "en-US");
        if (!(input.getOrDefault("enableDiarization", Boolean.FALSE) instanceof Boolean diarization))
            throw new IllegalArgumentException("INVALID_ENABLE_DIARIZATION");
        if (!Set.of("default", "enhanced", "telephony").contains(input.getOrDefault("model", "default")))
            throw new IllegalArgumentException("INVALID_MODEL");
        String artifactId = AgentToolInput.sourceArtifactId(source);
        String version = launcherSourceVersion(input, artifactId);
        if (diarization) throw new NotAdmittedException("STT_DIARIZATION_NOT_ADMITTED");
        if (!"default".equals(input.getOrDefault("model", "default"))) throw new NotAdmittedException("STT_MODEL_TIER_NOT_ADMITTED");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        body.put("language", language.split("-", 2)[0].toLowerCase(java.util.Locale.ROOT));
        return new MediaLauncherDelegate.Call(MediaLauncherDelegate.Operation.SPEECH_TRANSCRIBE, artifactId, body,
                view -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    JsonNode transcriptText = view.get("text");
                    if (transcriptText == null || !transcriptText.isString()) {
                        throw new IllegalArgumentException("MEDIA_LAUNCHER_RESULT_INVALID");
                    }
                    out.put("transcript", transcriptText.asString());
                    out.put("languageDetected", body.get("language"));
                    JsonNode cueCount = view.path("cueCount");
                    if (!cueCount.isIntegralNumber() || !cueCount.canConvertToInt() || cueCount.intValue() < 0) {
                        throw new IllegalArgumentException("MEDIA_LAUNCHER_RESULT_INVALID");
                    }
                    out.put("cueCount", cueCount.intValue());
                    out.put("sourceArtifactId", artifactId);
                    out.put("sourceArtifactVersion", version);
                    out.put("transcriptArtifactId", resultString(view, "transcript", "artifact", "artifactId"));
                    out.put("transcriptArtifactVersion", resultString(view, "transcript", "artifact", "artifactVersionId"));
                    out.put("captionsArtifactId", resultString(view, "captions", "artifact", "artifactId"));
                    out.put("captionsArtifactVersion", resultString(view, "captions", "artifact", "artifactVersionId"));
                    return out;
                });
    }

    private static MediaLauncherDelegate.Call textToSpeech(ToolExecutionEnvelope envelope, ToolContract contract) {
        Map<String, Object> input = AgentToolInput.checked(envelope, contract, TextToSpeechToolHandler.TOOL_ID,
                Set.of("text", "voiceId", "speakingRate", "pitch", "audioEncoding", "storeAsArtifact",
                        "sourceArtifactId", "sourceArtifactVersion"));
        String text = AgentToolInput.requiredString(input, "text", 10_000);
        String voice = input.containsKey("voiceId") ? AgentToolInput.requiredString(input, "voiceId", 128) : "en-US-default";
        double rate = AgentToolInput.boundedRate(input.getOrDefault("speakingRate", 1.0));
        String encoding = input.containsKey("audioEncoding")
                ? AgentToolInput.requiredString(input, "audioEncoding", 16) : "MP3";
        if (!Set.of("MP3", "WAV", "OGG_OPUS", "LINEAR16").contains(encoding)) throw new IllegalArgumentException("INVALID_AUDIO_ENCODING");
        Object pitch = input.getOrDefault("pitch", 0.0);
        if (!(pitch instanceof Number pitchNumber) || !Double.isFinite(pitchNumber.doubleValue())
                || pitchNumber.doubleValue() < -20.0 || pitchNumber.doubleValue() > 20.0)
            throw new IllegalArgumentException("INVALID_PITCH");
        if (!(input.getOrDefault("storeAsArtifact", Boolean.FALSE) instanceof Boolean store))
            throw new IllegalArgumentException("INVALID_STORE_AS_ARTIFACT");
        // The launcher synthesizes a stock-voice WAV artifact: refuse what it cannot honour truthfully.
        if (!"WAV".equals(encoding)) throw new IllegalArgumentException("TTS_AUDIO_ENCODING_NOT_SUPPORTED");
        if (!store) throw new NotAdmittedException("TTS_STORE_AS_ARTIFACT_REQUIRED");
        if (pitchNumber.doubleValue() != 0.0) throw new NotAdmittedException("TTS_PITCH_NOT_ADMITTED");
        if (input.containsKey("sourceArtifactId") || input.containsKey("sourceArtifactVersion"))
            throw new NotAdmittedException("TTS_SOURCE_ARTIFACT_NOT_ADMITTED");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        if (!"en-US-default".equals(voice)) body.put("voice", voice);
        body.put("speakingRate", rate);
        return new MediaLauncherDelegate.Call(MediaLauncherDelegate.Operation.SPEECH_SYNTHESIZE, null, body,
                view -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    String contentType = resultString(view, "artifact", "contentType");
                    if (!"audio/wav".equals(contentType)) {
                        throw new IllegalArgumentException("MEDIA_LAUNCHER_RESULT_INVALID");
                    }
                    JsonNode sizeBytes = view.path("artifact").path("sizeBytes");
                    if (!sizeBytes.isIntegralNumber() || !sizeBytes.canConvertToLong() || sizeBytes.longValue() <= 0) {
                        throw new IllegalArgumentException("MEDIA_LAUNCHER_RESULT_INVALID");
                    }
                    out.put("mediaArtifactId", resultString(view, "artifact", "artifactId"));
                    out.put("mediaArtifactVersion", resultString(view, "artifact", "artifactVersionId"));
                    out.put("audioEncoding", "WAV");
                    out.put("sizeBytes", sizeBytes.longValue());
                    out.put("sha256", resultString(view, "artifact", "sha256"));
                    return out;
                });
    }

    private static MediaLauncherDelegate.Call vision(ToolExecutionEnvelope envelope, ToolContract contract) {
        Map<String, Object> input = AgentToolInput.checked(envelope, contract, VisionAnalysisToolHandler.TOOL_ID,
                Set.of("mediaSource", "analysisTypes", "maxResults", "confidenceThreshold", "customModelId",
                        "sourceArtifactVersion"));
        Object rawSource = input.get("mediaSource");
        if (rawSource instanceof Map<?, ?> source && source.containsKey("imageBytes"))
            throw new IllegalArgumentException("INLINE_IMAGE_NOT_ADMITTED");
        String artifactId = AgentToolInput.sourceArtifactId(
                AgentToolInput.source(input, "mediaSource", "imageBytes", 20 * 1024 * 1024, true));
        Object rawTypes = input.getOrDefault("analysisTypes", List.of("OBJECT_DETECTION"));
        if (!(rawTypes instanceof List<?> types) || types.isEmpty() || types.size() > 8
                || types.stream().anyMatch(type -> !(type instanceof String s) || !Set.of("OBJECT_DETECTION",
                        "SCENE_CLASSIFICATION", "OCR", "FACE_DETECTION", "LABEL_DETECTION", "CUSTOM_MODEL").contains(s)))
            throw new IllegalArgumentException("INVALID_ANALYSIS_TYPES");
        int maxResults = AgentToolInput.boundedInt(input.getOrDefault("maxResults", 10));
        Object confidence = input.getOrDefault("confidenceThreshold", 0.5);
        if (!(confidence instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() < 0 || n.doubleValue() > 1)
            throw new IllegalArgumentException("INVALID_CONFIDENCE_THRESHOLD");
        // The DEV launcher analysis route currently accepts tasks only. Until it binds these controls to the
        // exact analysis request, do not claim that a caller-selected result cap or threshold was applied.
        if (maxResults != 10) throw new NotAdmittedException("VISION_MAX_RESULTS_NOT_ADMITTED");
        if (Double.compare(((Number) confidence).doubleValue(), 0.5) != 0)
            throw new NotAdmittedException("VISION_CONFIDENCE_THRESHOLD_NOT_ADMITTED");
        String version = launcherSourceVersion(input, artifactId);
        Set<String> tasks = new LinkedHashSet<>();
        for (Object type : types) {
            switch ((String) type) {
                case "OBJECT_DETECTION" -> tasks.add("detect");
                // MDI-001 makes Document Intelligence the only OCR executor/gateway.
                // Keep the agent tool fail-closed until it delegates through the DI public client.
                case "OCR" -> throw new NotAdmittedException("VISION_ANALYSIS_TYPE_NOT_ADMITTED");
                case "SCENE_CLASSIFICATION", "LABEL_DETECTION" -> tasks.add("caption");
                default -> throw new NotAdmittedException("VISION_ANALYSIS_TYPE_NOT_ADMITTED");
            }
        }
        if (input.containsKey("customModelId")) throw new NotAdmittedException("VISION_ANALYSIS_TYPE_NOT_ADMITTED");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        body.put("tasks", new ArrayList<>(tasks));
        return new MediaLauncherDelegate.Call(MediaLauncherDelegate.Operation.VISION_ANALYZE, artifactId, body,
                view -> visionOutput(view, artifactId, version, "analysis"));
    }

    private static String launcherSourceVersion(Map<String, Object> input, String artifactId) {
        Object value = input.get(MediaToolJobBridge.SOURCE_VERSION_FIELD);
        if (value == null) throw new IllegalArgumentException("SOURCE_VERSION_REQUIRED");
        if (!(value instanceof String version)) throw new IllegalArgumentException("SOURCE_VERSION_INVALID");
        try {
            return new com.ghatana.media.runtime.MediaArtifactVersionReference(artifactId, version).versionId();
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("SOURCE_VERSION_INVALID");
        }
    }

    private static MediaLauncherDelegate.Call multimodal(ToolExecutionEnvelope envelope, ToolContract contract) {
        Map<String, Object> input = AgentToolInput.checked(envelope, contract, MultimodalInferenceToolHandler.TOOL_ID,
                Set.of("input1", "input2"));
        MultimodalInferenceToolHandler.validateCanonicalInput(input);
        // VISION_TRACK is a vision-only observation, not the bound cross-modal operation. Reject every valid input
        // variant here so a configured launcher cannot turn this tool call into a provider or job dispatch.
        throw new NotAdmittedException(MultimodalInferenceToolHandler.NOT_ADMITTED_CODE);
    }

    private static Map<String, Object> visionOutput(JsonNode view, String artifactId, String version, String role) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resultArtifactId", resultString(view, "artifact", "artifactId"));
        out.put("resultArtifactVersion", resultString(view, "artifact", "artifactVersionId"));
        out.put("resultSha256", resultString(view, "artifact", "sha256"));
        out.put("resultRole", role);
        out.put("sourceArtifactId", artifactId);
        out.put("sourceArtifactVersion", version);
        return out;
    }

    /** Read a source-defined response string without Jackson's numeric-to-string coercion. */
    private static String resultString(JsonNode root, String... path) {
        JsonNode value = root;
        for (String field : path) value = value.path(field);
        if (!value.isString()) throw new IllegalArgumentException("MEDIA_LAUNCHER_RESULT_INVALID");
        return value.asString();
    }

    private static boolean flag(Map<String, Object> input, String key, boolean fallback) {
        Object value = input.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Boolean bool)) throw new IllegalArgumentException("INVALID_" + key.toUpperCase());
        return bool;
    }
}
