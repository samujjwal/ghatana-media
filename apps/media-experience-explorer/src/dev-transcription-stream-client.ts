import { isOpaqueId, isOpaqueArtifactVersionId, parseCaptionVersion, readVerifiedContent } from "@audio-video/ui/screens";
import { createDevCaptionClient } from "./dev-caption-client";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";

export interface TranscriptionSource {
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly language: string;
}

export interface TranscriptionStream {
  readonly streamId: string;
  readonly connectionToken: string;
}

export interface TranscriptionWordTiming {
  readonly text: string;
  readonly startMillis: number;
  readonly endMillis: number;
}

export type TranscriptionEvent =
  | { readonly event: "ack"; readonly sequence: number }
  | { readonly event: "partial"; readonly sequence: number; readonly text: string;
      readonly wordTimingBasis?: "WHISPER_WORD_SPLIT_SEGMENTS" | "UNAVAILABLE";
      readonly words?: readonly TranscriptionWordTiming[] }
  | { readonly event: "final"; readonly text: string; readonly transcriptArtifactId: string;
      readonly transcriptVersionId: string; readonly captionArtifactId: string; readonly captionVersionId: string };

const PATH = "/dev/v1/speech/transcriptions/stream";
const invalid = (): Error => new Error("The host returned an invalid transcription stream. Reconcile the same stream before retrying.");
const object = (value: unknown): Record<string, unknown> => {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw invalid();
  return value as Record<string, unknown>;
};
const validText = (value: unknown): value is string => typeof value === "string" && value.length <= 65_536;
const validId = (value: unknown): value is string => typeof value === "string" && isOpaqueId(value);
const validVersion = (value: unknown): value is string => typeof value === "string" && isOpaqueArtifactVersionId(value);

function wordTimings(parsed: Record<string, unknown>, sequence: number): {
  wordTimingBasis?: "WHISPER_WORD_SPLIT_SEGMENTS" | "UNAVAILABLE"; words?: readonly TranscriptionWordTiming[];
} {
  const basis = parsed.wordTimingBasis;
  if (basis === undefined && parsed.words === undefined) return {};
  if (basis === "UNAVAILABLE" && parsed.words === undefined) return { wordTimingBasis: basis };
  if (basis !== "WHISPER_WORD_SPLIT_SEGMENTS" || !Array.isArray(parsed.words)
      || parsed.words.length === 0 || parsed.words.length > 1024) throw invalid();
  let previousEnd = 0;
  const words = parsed.words.map((entry: unknown) => {
    const { text, startMillis, endMillis } = object(entry);
    if (typeof text !== "string" || !text.trim() || text.length > 256
      || typeof startMillis !== "number" || !Number.isSafeInteger(startMillis) || startMillis < previousEnd
      || typeof endMillis !== "number" || !Number.isSafeInteger(endMillis) || endMillis <= startMillis
      || endMillis > (sequence + 1) * 5000) throw invalid();
    previousEnd = endMillis;
    return { text, startMillis, endMillis };
  });
  return { wordTimingBasis: basis, words };
}

/** Read bounded NDJSON incrementally. A terminal event is accepted only after its exact caption is read back. */
export async function readTranscriptionEvents(response: Response, onEvent: (event: TranscriptionEvent) => void): Promise<Extract<TranscriptionEvent, {event: "final"}>> {
  if (!response.ok || !response.body || !response.headers.get("content-type")?.toLowerCase().startsWith("application/x-ndjson")) throw invalid();
  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let pending = "";
  let lastSequence: number | null = null;
  let lastPartial = -1;
  let eventCount = 0;
  let final: Extract<TranscriptionEvent, {event: "final"}> | null = null;
  const accept = (line: string): void => {
    if (!line.trim()) return;
    if (final || line.length > 300_000 || ++eventCount > 10_000) throw invalid();
    let parsed: Record<string, unknown>;
    try { parsed = object(JSON.parse(line)); } catch { throw invalid(); }
    if (parsed.event === "error") throw new Error(typeof parsed.code === "string" ? parsed.code : "STREAM_OUTCOME_UNCONFIRMED");
    if (parsed.scope !== "DEV_ONLY") throw invalid();
    if (parsed.event === "ack" || parsed.event === "partial") {
      const sequence = parsed.sequence;
      if (typeof sequence !== "number" || !Number.isSafeInteger(sequence) || sequence < 0 || sequence > 10_000) throw invalid();
      if (parsed.event === "ack") {
        if (lastSequence !== null && sequence !== lastSequence + 1) throw invalid();
        lastSequence = sequence;
        onEvent({ event: "ack", sequence });
      } else {
        if (sequence !== lastSequence || sequence <= lastPartial || !validText(parsed.text)) throw invalid();
        lastPartial = sequence;
        onEvent({ event: "partial", sequence, text: parsed.text, ...wordTimings(parsed, sequence) });
      }
    } else if (parsed.event === "final") {
      if (!validText(parsed.text) || !validId(parsed.transcriptArtifactId) || !validVersion(parsed.transcriptVersionId)
        || !validId(parsed.captionArtifactId) || !validVersion(parsed.captionVersionId)) throw invalid();
      final = { event: "final", text: parsed.text, transcriptArtifactId: parsed.transcriptArtifactId,
        transcriptVersionId: parsed.transcriptVersionId, captionArtifactId: parsed.captionArtifactId,
        captionVersionId: parsed.captionVersionId };
    } else throw invalid();
  };
  try {
    for (;;) {
      const { value, done } = await reader.read();
      pending += done ? decoder.decode() : decoder.decode(value, { stream: true });
      let newline: number;
      while ((newline = pending.indexOf("\n")) >= 0) {
        accept(pending.slice(0, newline));
        pending = pending.slice(newline + 1);
      }
      if (pending.length > 300_000) throw invalid();
      if (done) break;
    }
    if (pending.trim() || !final) throw invalid();
    return final;
  } finally {
    await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

export function createDevTranscriptionStreamClient(options: {
  readonly origin: string;
  readonly bearerToken: () => string | Promise<string>;
  readonly fetch?: typeof fetch;
}) {
  const fetcher = options.fetch ?? fetch;
  async function post(path: string, body: unknown, signal?: AbortSignal): Promise<Response> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new Error("A raw DEV_ONLY bearer token is required.");
    const response = await fetcher.call(globalThis, `${options.origin}${path}`, {
      method: "POST", credentials: "omit", redirect: "error", cache: "no-store", signal,
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json",
        Accept: path.endsWith("/open") ? "application/json" : "application/x-ndjson" },
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      let code = `HTTP ${response.status}`;
      try { const error = object(object(await response.json()).error); if (typeof error.code === "string") code = error.code; } catch { /* status remains authoritative */ }
      throw new Error(code);
    }
    return response;
  }
  return {
    async open(source: TranscriptionSource, signal?: AbortSignal): Promise<TranscriptionStream> {
      if (!validId(source.artifactId) || !validVersion(source.artifactVersionId) || !/^[a-z]{2,3}$/u.test(source.language)) throw new Error("Enter an exact source version and a two- or three-letter language code.");
      const response = await post(`${PATH}/open`, source, signal);
      const body = object(await response.json());
      if (body.scope !== "DEV_ONLY" || !validId(body.streamId) || typeof body.connectionToken !== "string"
        || !body.connectionToken || body.connectionToken.length > 512
        || body.sourceRef !== `artifact:${source.artifactId}@${source.artifactVersionId}`
        || body.clockDomainRef !== "pcm-16000") throw invalid();
      return { streamId: body.streamId, connectionToken: body.connectionToken };
    },
    async run(source: TranscriptionSource, stream: TranscriptionStream, onEvent: (event: TranscriptionEvent) => void, signal?: AbortSignal) {
      const response = await post(PATH, { ...source, ...stream }, signal);
      const result = await readTranscriptionEvents(response, onEvent);
      const readFetch: typeof fetch = signal ? (input, init) => fetcher(input, { ...init, signal }) : fetcher;
      const readOptions = { ...options, fetch: readFetch };
      const captions = createDevCaptionClient(readOptions);
      const content = { readArtifactContent: createDevArtifactContentClient(readOptions) };
      const caption = parseCaptionVersion((await captions.getCaption(result.captionArtifactId)).body);
      if (caption.captionId !== result.captionArtifactId || caption.artifactVersionId !== result.captionVersionId
        || caption.sourceAudio?.artifactId !== source.artifactId || caption.sourceAudio.artifactVersionId !== source.artifactVersionId
        || caption.transcript?.artifactId !== result.transcriptArtifactId || caption.transcript.artifactVersionId !== result.transcriptVersionId) throw invalid();
      const [transcriptBytes] = await Promise.all([
        readVerifiedContent(content, { ...caption.transcript, contentType: "application/json", sizeBytes: null }, { maxBytes: 1024 * 1024 }),
        readVerifiedContent(content, { ...caption, artifactId: caption.captionId }, { maxBytes: 1024 * 1024 }),
      ]);
      let document: Record<string, unknown>;
      try { document = object(JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(transcriptBytes.bytes))); }
      catch { throw invalid(); }
      if (document.schema !== "media.dev.speech-transcript.v1" || document.text !== result.text || document.language !== source.language) throw invalid();
      onEvent(result);
      return result;
    },
  };
}
