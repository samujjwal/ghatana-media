import { DevVoiceHostError, voicePcmSampleCount } from "@audio-video/ui/screens";

const MAX_PCM_BYTES = 8 * 1024 * 1024;
const MAX_LINE_CHARS = 44_000;
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;

export interface VoiceStreamResult {
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly sha256: string;
  readonly replayed: boolean;
  readonly sampleCount: number;
  readonly pcm: Uint8Array;
}

const unknown = (): DevVoiceHostError => new DevVoiceHostError("OUTCOME_UNKNOWN", 0,
  "The voice stream could not be verified. Retry the same request to reconcile its registered output.");

/** Read the bounded NDJSON protocol. Audio stays private until its registered WAV is verified. */
export async function readVoiceStream(response: Response, onProgress: (samples: number) => void): Promise<VoiceStreamResult> {
  if (response.status !== 200 || !response.body
    || !response.headers.get("Content-Type")?.toLowerCase().startsWith("application/x-ndjson")) throw unknown();
  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  const chunks: Uint8Array[] = [];
  let pending = "", count = 0, sequence = 0, total = 0;
  let final: Omit<VoiceStreamResult, "pcm"> | null = null;
  const consume = (line: string): void => {
    if (!line || line.length > MAX_LINE_CHARS || final) throw unknown();
    const event: Record<string, unknown> = JSON.parse(line) as Record<string, unknown>;
    if (!event || typeof event !== "object") throw unknown();
    if (event.event === "error") {
      if (typeof event.code !== "string" || !/^[A-Z][A-Z0-9_]{0,63}$/u.test(event.code)
        || typeof event.status !== "number" || !Number.isInteger(event.status)) throw unknown();
      throw new DevVoiceHostError(event.code, event.status, "The host stopped the voice stream. No audio was exposed.");
    }
    if (event.scope !== "DEV_ONLY") throw unknown();
    if (event.event === "audio") {
      if (event.sequence !== sequence++ || event.sampleStart !== count || event.sampleRate !== 24_000
        || event.encoding !== "PCM_S16LE_MONO" || typeof event.data !== "string"
        || event.data.length > 43_692) throw unknown();
      const binary = atob(event.data);
      if (!binary.length || binary.length % 2 || binary.length > 32_768 || btoa(binary) !== event.data
        || total + binary.length > MAX_PCM_BYTES) throw unknown();
      const bytes = Uint8Array.from(binary, (character) => character.charCodeAt(0));
      chunks.push(bytes);
      total += bytes.length;
      count += bytes.length / 2;
      onProgress(count);
    } else if (event.event === "final") {
      if (!count || event.sampleCount !== count || event.sampleRate !== 24_000
        || typeof event.artifactId !== "string" || !ID.test(event.artifactId)
        || typeof event.artifactVersionId !== "string" || !ID.test(event.artifactVersionId)
        || typeof event.sha256 !== "string" || !SHA256.test(event.sha256)
        || typeof event.replayed !== "boolean") throw unknown();
      final = { artifactId: event.artifactId, artifactVersionId: event.artifactVersionId,
        sha256: event.sha256, replayed: event.replayed, sampleCount: count };
    } else throw unknown();
  };
  try {
    for (;;) {
      const part = await reader.read();
      pending += decoder.decode(part.value, { stream: !part.done });
      // Consume complete lines before bounding the remaining partial line.
      let newline: number;
      while ((newline = pending.indexOf("\n")) !== -1) {
        consume(pending.slice(0, newline));
        pending = pending.slice(newline + 1);
      }
      if (pending.length > MAX_LINE_CHARS) throw unknown();
      if (part.done) break;
    }
    const receipt = ((): Omit<VoiceStreamResult, "pcm"> | null => final)();
    if (pending || !receipt) throw unknown();
    const pcm = new Uint8Array(total);
    let offset = 0;
    for (const chunk of chunks) { pcm.set(chunk, offset); offset += chunk.length; }
    return { ...receipt, pcm };
  } catch (error) {
    await reader.cancel().catch(() => {});
    if (error instanceof DevVoiceHostError) throw error;
    throw unknown();
  } finally {
    reader.releaseLock();
  }
}

/** Match the stream's samples against the independently read and digest-verified registered WAV. */
export function requireVoiceStreamWav(stream: VoiceStreamResult, wav: Uint8Array): void {
  if (voicePcmSampleCount(wav, 24_000) !== stream.sampleCount) throw unknown();
  const view = new DataView(wav.buffer, wav.byteOffset, wav.byteLength);
  for (let offset = 12; offset + 8 <= wav.length;) {
    const tag = String.fromCharCode(...wav.subarray(offset, offset + 4));
    const size = view.getUint32(offset + 4, true);
    const start = offset + 8;
    if (tag === "data") {
      if (size !== stream.pcm.length || stream.pcm.some((byte, index) => byte !== wav[start + index])) throw unknown();
      return;
    }
    offset = start + size + (size % 2);
  }
  throw unknown();
}
