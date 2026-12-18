/**
 * DEV_ONLY voice-synthesis host boundary (capabilities, synthesize, reopen, add to timeline).
 *
 * Everything the panel offers (voices, locales, limits, licence and attribution notice, the voice-cloning status)
 * comes from the host's capabilities response; nothing is hard-coded. The port is transport-neutral: an adapter
 * resolves with the exact HTTP status and JSON body for 2xx responses and rejects with {@link DevVoiceHostError}
 * for everything else (status 0 means the outcome could not be observed). The synthesized clip is a stock-voice
 * rendering of the typed text; it carries no quality, approval, production-rights or delivery claim.
 */

import type { DevArtifactContentReader, RegisteredArtifact } from "./devArtifactContent";
import { sha256Hex } from "./devArtifactContent";

export interface DevVoiceHostResponse {
  readonly status: number;
  readonly body: unknown;
}

export interface DevVoiceSynthesisRequest {
  readonly requestId: string;
  readonly text: string;
  readonly voice: string;
  readonly locale: string;
  readonly speakingRate: number;
}

/** One exact synthesized version placed as an AUDIO clip. `clipId` is stable per synthesis, so a repeat is a replay. */
export interface DevVoiceTimelineRequest {
  readonly clipId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly sha256: string;
  readonly durationMillis: number;
  readonly sampleRate: number;
}
export interface DevVoiceTimelinePlacement {
  /** A read is evidence about a saved revision only, never a new source-use authorization. */
  readonly observedOnly?: boolean;
  readonly projectId: string;
  readonly timelineId: string;
  readonly revisionId: string;
  readonly clipId: string;
  readonly trackId: string;
}

export interface DevVoiceSynthesisPort {
  getCapabilities(): Promise<DevVoiceHostResponse>;
  synthesize(request: DevVoiceSynthesisRequest): Promise<DevVoiceHostResponse>;
  /** Read a completed request without starting synthesis. Absence disables retry. */
  replaySynthesis?(request: DevVoiceSynthesisRequest): Promise<DevVoiceHostResponse>;
  /** Optional bounded PCM stream. Progress is informational until the exact registered output is verified. */
  streamSynthesize?(request: DevVoiceSynthesisRequest, onProgress: (sampleCount: number) => void): Promise<DevVoiceHostResponse>;
  /** Read a completed stream without starting synthesis. */
  replayStreamSynthesis?(request: DevVoiceSynthesisRequest, onProgress: (sampleCount: number) => void): Promise<DevVoiceHostResponse>;
  /** Read a saved output, optionally pinned to its opaque artifact version. */
  readOutput?(artifactId: string, artifactVersionId?: string): Promise<DevVoiceHostResponse>;
  /** Optional exact-version content read; without it the result cannot be played or saved on this page. */
  readArtifactContent?: DevArtifactContentReader["readArtifactContent"];
  /** Optional host action; without it the panel states that this host has no timeline. */
  addToTimeline?(request: DevVoiceTimelineRequest): Promise<DevVoiceTimelinePlacement>;
  readTimelinePlacement?(request: DevVoiceTimelineRequest, projectId: string,
                         revisionId: string): Promise<DevVoiceTimelinePlacement>;
}

/** Typed host failure. `status` 0 means no response was observed (outcome unknown). */
export class DevVoiceHostError extends Error {
  constructor(
    readonly code: string,
    readonly status: number,
    message: string,
    readonly details?: Readonly<Record<string, unknown>>,
  ) {
    super(message);
    this.name = "DevVoiceHostError";
  }
}

type Json = Record<string, unknown>;
const isRecord = (value: unknown): value is Json => !!value && typeof value === "object" && !Array.isArray(value);
const str = (value: unknown): string | null => typeof value === "string" && value.length > 0 ? value : null;
const finite = (value: unknown): number | null => typeof value === "number" && Number.isFinite(value) ? value : null;
const strings = (value: unknown): string[] | null =>
  Array.isArray(value) && value.every((entry) => typeof entry === "string" && entry.length > 0) ? [...value] as string[] : null;

export interface VoiceCapabilities {
  readonly ready: boolean;
  readonly installState: string;
  readonly modelId: string | null;
  readonly revision: string | null;
  /** Exact manifest identity of the currently installed engine, when the host reports it. */
  readonly manifestSha256: string | null;
  readonly licenseSpdx: string | null;
  readonly noticeRequired: boolean;
  readonly attributionNotice: string | null;
  readonly voices: readonly string[];
  /** Additive host map voice -> language; when present the voice list follows the selected locale. */
  readonly voiceLanguages: Readonly<Record<string, string>> | null;
  readonly defaultVoice: string | null;
  readonly verifiedLanguages: readonly string[];
  readonly voiceCloning: string | null;
  readonly maxTextChars: number;
}

/** Model identity reported by the host for one registered stock-voice output. */
export interface VoiceEngineIdentity {
  readonly modelId: string;
  readonly revision: string;
  readonly weightsSha256: string;
  readonly manifestSha256: string;
  readonly licenseSpdx: string;
}

export type VoiceEngineCapabilityIdentity = Pick<VoiceCapabilities,
  "modelId" | "revision" | "manifestSha256" | "licenseSpdx">;

function voiceLanguages(value: unknown): Record<string, string> | null {
  if (!isRecord(value)) return null;
  const map: Record<string, string> = {};
  for (const [voice, language] of Object.entries(value)) if (typeof language === "string" && language) map[voice] = language;
  return Object.keys(map).length > 0 ? map : null;
}

/** The voices that speak the primary language of a locale; all voices when the host reports no language map. */
export function voicesForLocale(capabilities: VoiceCapabilities, locale: string): readonly string[] {
  if (!capabilities.voiceLanguages) return capabilities.voices;
  const primary = locale.split(/[-_]/u, 1)[0]!.toLowerCase();
  return capabilities.voices.filter((voice) => capabilities.voiceLanguages![voice] === primary);
}

/** Parses the text-to-speech section of GET /dev/v1/speech/capabilities; anything malformed is a typed error. */
export function parseVoiceCapabilities(body: unknown): VoiceCapabilities {
  const section = isRecord(body) && body.scope === "DEV_ONLY" && isRecord(body.textToSpeech) ? body.textToSpeech : null;
  if (!section || typeof section.ready !== "boolean") {
    throw new DevVoiceHostError("INVALID_RESPONSE", 200, "The host returned an invalid speech capabilities view.");
  }
  const voices = strings(section.voices) ?? [];
  const languages = strings(section.verifiedLanguages) ?? [];
  const attribution = isRecord(section.attribution) ? section.attribution : null;
  const maxText = finite(section.maxTextChars);
  const modelId = str(section.modelId);
  const revision = str(section.revision);
  const manifestSha256 = str(section.manifestSha256);
  const licenseSpdx = str(section.licenseSpdx);
  if (section.ready && (!modelId || !revision || !manifestSha256 || !/^[0-9a-f]{64}$/u.test(manifestSha256)
    || !licenseSpdx)) {
    throw new DevVoiceHostError("INVALID_RESPONSE", 200,
      "The host reports a ready model without an exact installed model identity.");
  }
  return {
    ready: section.ready,
    installState: str(section.installState) ?? "UNKNOWN",
    modelId,
    revision,
    manifestSha256,
    licenseSpdx,
    noticeRequired: attribution?.noticeRequired === true,
    attributionNotice: attribution ? str(attribution.notice) : null,
    voices,
    voiceLanguages: voiceLanguages(section.voiceLanguages),
    defaultVoice: str(section.defaultVoice),
    verifiedLanguages: languages,
    voiceCloning: str(section.voiceCloning),
    maxTextChars: maxText !== null && maxText > 0 ? maxText : 2000,
  };
}

export interface VoiceSynthesisView {
  readonly outputId: string;
  readonly replayed: boolean;
  readonly artifact: RegisteredArtifact;
  readonly voice: string;
  readonly locale: string | null;
  readonly model: VoiceEngineIdentity;
  readonly sampleRate: number;
  readonly durationMillis: number;
  readonly voiceCloning: string | null;
  readonly requestId: string | null;
  readonly note: string | null;
}

/** Count samples in the registered mono 24 kHz PCM WAV profile. */
export function voicePcmSampleCount(bytes: Uint8Array, sampleRate: number): number | null {
  try {
    if (sampleRate !== 24_000 || bytes.length < 44) return null;
    const data = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const tag = (offset: number): string => String.fromCharCode(...bytes.subarray(offset, offset + 4));
    if (tag(0) !== "RIFF" || tag(8) !== "WAVE" || data.getUint32(4, true) + 8 !== bytes.length) return null;
    let format = false;
    let samples = 0;
    for (let offset = 12; offset < bytes.length;) {
      if (offset + 8 > bytes.length) return null;
      const name = tag(offset);
      const length = data.getUint32(offset + 4, true);
      const start = offset + 8;
      const next = start + length + (length % 2);
      if (next > bytes.length) return null;
      if (name === "fmt ") {
        if (format || length < 16 || data.getUint16(start, true) !== 1 || data.getUint16(start + 2, true) !== 1
          || data.getUint32(start + 4, true) !== sampleRate || data.getUint32(start + 8, true) !== sampleRate * 2
          || data.getUint16(start + 12, true) !== 2 || data.getUint16(start + 14, true) !== 16) return null;
        format = true;
      } else if (name === "data") {
        if (!format || samples !== 0 || length === 0 || length % 2 !== 0) return null;
        samples = length / 2;
      }
      offset = next;
    }
    return format && samples > 0 ? samples : null;
  } catch { return null; }
}

export function parseVoiceSynthesisView(response: DevVoiceHostResponse, expectedOutputId?: string): VoiceSynthesisView {
  const bad = (): never => { throw new DevVoiceHostError("INVALID_RESPONSE", response.status, "The host returned an invalid synthesis view."); };
  const body = response.body;
  if (!isRecord(body) || body.schema !== "media.dev.speech-output.v1" || body.scope !== "DEV_ONLY"
    || !isRecord(body.artifact) || !isRecord(body.lineage)) return bad();
  const artifact = body.artifact;
  const lineage = body.lineage;
  const audio = isRecord(lineage.audio) ? lineage.audio : null;
  const artifactId = str(artifact.artifactId);
  const version = str(artifact.artifactVersionId);
  const sha = str(artifact.sha256);
  const contentType = str(artifact.contentType);
  const voice = str(lineage.voice);
  const locale = str(lineage.locale);
  const requestId = str(lineage.requestId);
  const rawModel = isRecord(lineage.model) ? lineage.model : null;
  const modelId = rawModel ? str(rawModel.modelId) : null;
  const revision = rawModel ? str(rawModel.revision) : null;
  const weightsSha256 = rawModel ? str(rawModel.weightsSha256) : null;
  const manifestSha256 = rawModel ? str(rawModel.manifestSha256) : null;
  const licenseSpdx = rawModel ? str(rawModel.licenseSpdx) : null;
  const sizeBytes = finite(artifact.sizeBytes);
  const durationMillis = audio ? finite(audio.durationMillis) : null;
  const sampleRate = audio ? finite(audio.sampleRate) : null;
  if (!artifactId || !version || !sha || !contentType || !voice || !locale || locale.trim().length === 0
    || !requestId || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(requestId)
    || !modelId || !revision || !weightsSha256 || !/^[0-9a-f]{64}$/u.test(weightsSha256)
    || !manifestSha256 || !/^[0-9a-f]{64}$/u.test(manifestSha256) || !licenseSpdx
    || sizeBytes === null || !Number.isSafeInteger(sizeBytes) || sizeBytes <= 0
    || durationMillis === null || durationMillis <= 0
    || sampleRate !== 24_000 || !audio || audio.channels !== 1 || audio.bitsPerSample !== 16
    || audio.voiceCloning !== "NOT_SUPPORTED" || lineage.speechSchema !== "media.dev.speech-output.v1"
    || lineage.scope !== "DEV_ONLY" || lineage.kind !== "LOCAL_TTS_AUDIO"
    || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(version) || /^(?:sha256:)?[0-9a-f]{64}$/u.test(version)
    || !/^[0-9a-f]{64}$/u.test(sha) || contentType !== "audio/wav" || body.outputId !== artifactId
    || (expectedOutputId !== undefined && expectedOutputId !== artifactId)) return bad();
  return {
    outputId: artifactId,
    replayed: body.replayed === true,
    artifact: { artifactId, artifactVersionId: version, contentType, sizeBytes, sha256: sha },
    voice,
    locale,
    model: { modelId, revision, weightsSha256, manifestSha256, licenseSpdx },
    sampleRate,
    durationMillis,
    voiceCloning: audio ? str(audio.voiceCloning) : null,
    requestId,
    note: str(body.note),
  };
}

/** Verifies the exact submitted synthesis before exposing the returned artifact to the panel. */
export async function verifyVoiceSynthesisResponse(
  response: DevVoiceHostResponse,
  request: DevVoiceSynthesisRequest,
  expectedEngine: VoiceEngineCapabilityIdentity,
): Promise<VoiceSynthesisView> {
  try {
    const view = parseVoiceSynthesisView(response);
    const body = response.body;
    const registered = isRecord(body) && ((response.status === 201 && body.replayed === false)
      || (response.status === 200 && body.replayed === true));
    const lineage = isRecord(body) && isRecord(body.lineage) ? body.lineage : null;
    const expectedEngineIsExact = Boolean(expectedEngine.modelId && expectedEngine.revision
      && expectedEngine.manifestSha256 && /^[0-9a-f]{64}$/u.test(expectedEngine.manifestSha256)
      && expectedEngine.licenseSpdx);
    const engineMatches = expectedEngineIsExact && view.model.modelId === expectedEngine.modelId
      && view.model.revision === expectedEngine.revision
      && view.model.manifestSha256 === expectedEngine.manifestSha256
      && view.model.licenseSpdx === expectedEngine.licenseSpdx;
    if (registered && lineage && engineMatches && view.requestId === request.requestId && view.voice === request.voice
      && view.locale === request.locale && lineage.speakingRate === request.speakingRate
      && lineage.inputTextSha256 === await sha256Hex(new TextEncoder().encode(request.text))) {
      return view;
    }
  } catch {
    // A malformed receipt or failed verification gives no reliable account of the dispatched mutation.
  }
  throw new DevVoiceHostError("OUTCOME_UNKNOWN", response.status, "The host did not confirm the exact synthesis request.");
}

export type VoiceFailureTone = "denied" | "unsupported" | "unknown" | "unavailable" | "invalid";
export interface VoiceFailure {
  readonly code: string;
  readonly tone: VoiceFailureTone;
  readonly text: string;
}

/** Plain-language, typed description of a refusal. A refusal never implies that audio was produced. */
export function describeVoiceFailure(error: unknown): VoiceFailure {
  const host = error instanceof DevVoiceHostError ? error
    : new DevVoiceHostError("INVALID_RESPONSE", 0, error instanceof Error ? error.message : "Unexpected failure.");
  const code = host.code;
  if (code === "SYNTHESIS_REPLAY_NOT_SUPPORTED" || code === "REQUEST_REPLAY_UNAVAILABLE") {
    return { code, tone: "unknown", text: "The existing request could not be read back. No new synthesis was started. "
      + "Check the host's retained request before submitting a new request." };
  }
  const list = (key: string): string => {
    const value = host.details?.[key];
    return Array.isArray(value) ? value.join(", ") : "";
  };
  if (code === "SPEECH_OUTCOME_UNKNOWN" || code === "REQUEST_OUTCOME_UNKNOWN") {
    return { code, tone: "unknown", text: "The host cannot confirm this request. No verified audio was received. "
      + "The request cannot start synthesis again; ask the host operator to reconcile its outcome." };
  }
  if (code === "SPEECH_OUTPUT_REGISTRATION_FAILED" || code === "REQUEST_IN_PROGRESS") {
    return { code, tone: "unknown", text: "The host has not confirmed the registered audio for this request. "
      + "Press Synthesize again to check the same request identifier." };
  }
  if (host.status === 0 || code === "OUTCOME_UNKNOWN") {
    return { code, tone: "unknown", text: "The outcome is unknown: no verified audio was received and nothing is claimed. "
      + "Press Synthesize again to check the same request identifier without creating a second request." };
  }
  switch (code) {
    case "LOCALE_NOT_ADMITTED":
      return { code, tone: "denied", text: `This locale is not verified for the installed model${list("verifiedLanguages") ? ` (verified: ${list("verifiedLanguages")})` : ""}. No verified audio was received.` };
    case "VOICE_NOT_ADMITTED":
      return { code, tone: "denied", text: "This voice is not part of the verified model installation. No verified audio was received." };
    case "VOICE_LOCALE_MISMATCH":
      return { code, tone: "denied", text: "This stock voice does not speak the chosen locale. Pick a voice for that language. No verified audio was received." };
    case "VOICE_CLONING_NOT_SUPPORTED":
      return { code, tone: "unsupported", text: "Voice cloning and likeness synthesis are not supported by this model. No verified audio was received." };
    case "RIGHTS_AUTHORITY_UNAVAILABLE":
      return { code, tone: "unavailable", text: "No rights and consent authority is available for this request. No verified audio was received." };
    case "RENDER_CAPACITY_EXHAUSTED":
      return { code, tone: "unavailable", text: "The host is at capacity. Retry the same request after a short delay." };
    case "SPEECH_RUNTIME_UNAVAILABLE":
      return { code, tone: "unavailable", text: "The local text-to-speech model is not currently admitted on this host. No verified audio was received." };
    case "ARTIFACT_PERMISSION_REQUIRED":
      return { code, tone: "denied", text: "This identity lacks the artifact permissions needed to synthesize speech." };
    default:
      if (code.startsWith("RIGHTS_DECISION_")) {
        return { code, tone: "denied", text: `The current voice authorization was refused (${code.slice("RIGHTS_DECISION_".length).toLowerCase()}). No verified audio was received.` };
      }
      if (host.status >= 500) {
        return { code, tone: "unknown", text: "The host could not confirm the outcome. No verified audio was received. "
          + "Retry to read back the same request without starting another synthesis." };
      }
      return { code, tone: "invalid", text: host.message || "The request failed. No verified audio was received." };
  }
}

/** Display name of a language tag, falling back to the tag itself (never invents a language). */
export function languageLabel(tag: string): string {
  try {
    const name = new Intl.DisplayNames(["en"], { type: "language" }).of(tag);
    return name && name !== tag ? `${tag} · ${name}` : tag;
  } catch {
    return tag;
  }
}
