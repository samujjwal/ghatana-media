import { describe, expect, it, vi } from "vitest";
import { createHash } from "node:crypto";
import { readVoiceStream, requireVoiceStreamWav } from "../src/dev-voice-synthesis-stream";
import { createDevVoiceSynthesisClient } from "../src/dev-voice-synthesis-client";

const sha = "a".repeat(64);
const audio = { event: "audio", scope: "DEV_ONLY", sequence: 0, sampleStart: 0,
  sampleRate: 24_000, encoding: "PCM_S16LE_MONO", data: btoa("\x01\x02\x03\x04") };
const final = { event: "final", scope: "DEV_ONLY", artifactId: "art-1", artifactVersionId: "av1_test",
  sha256: sha, sampleRate: 24_000, sampleCount: 2, replayed: false };
const response = (events: unknown[]) => {
  const bytes = new TextEncoder().encode(events.map((event) => JSON.stringify(event) + "\n").join(""));
  return new Response(new ReadableStream({ start(controller) {
    for (let i = 0; i < bytes.length; i += 7) controller.enqueue(bytes.slice(i, i + 7));
    controller.close();
  } }), { headers: { "Content-Type": "application/x-ndjson" } });
};
function wav(): Uint8Array {
  const bytes = new Uint8Array(48);
  const view = new DataView(bytes.buffer);
  const tag = (offset: number, text: string) => bytes.set(new TextEncoder().encode(text), offset);
  tag(0, "RIFF"); view.setUint32(4, 40, true); tag(8, "WAVE"); tag(12, "fmt ");
  view.setUint32(16, 16, true); view.setUint16(20, 1, true); view.setUint16(22, 1, true);
  view.setUint32(24, 24_000, true); view.setUint32(28, 48_000, true);
  view.setUint16(32, 2, true); view.setUint16(34, 16, true); tag(36, "data");
  view.setUint32(40, 4, true); bytes.set([1, 2, 3, 4], 44);
  return bytes;
}

describe("registered voice stream", () => {
  it("uses only read-only replay endpoints when retrying a synthesis", async () => {
    const fetcher = vi.fn(async (_url: string) => Response.json({ error: { code: "REQUEST_REPLAY_UNAVAILABLE", message: "No retained request" } }, { status: 404 }));
    const client = createDevVoiceSynthesisClient({ origin: "http://localhost", bearerToken: () => "test", fetch: fetcher as typeof fetch });
    const request = { requestId: "req-1", text: "Hello", voice: "af_heart", locale: "en", speakingRate: 1 };
    await expect(client.replaySynthesis!(request)).rejects.toMatchObject({ code: "REQUEST_REPLAY_UNAVAILABLE" });
    await expect(client.replayStreamSynthesis!(request, () => {})).rejects.toMatchObject({ code: "REQUEST_REPLAY_UNAVAILABLE" });
    expect(fetcher.mock.calls.map((call) => call[0])).toEqual([
      "http://localhost/dev/v1/speech/syntheses/replay", "http://localhost/dev/v1/speech/syntheses/stream/replay",
    ]);
  });
  it("handles split network frames and checks the complete WAV samples", async () => {
    const progress = vi.fn();
    const stream = await readVoiceStream(response([audio, final]), progress);
    expect(progress).toHaveBeenCalledWith(2);
    expect(stream).toMatchObject({ artifactId: "art-1", sampleCount: 2, replayed: false });
    expect(() => requireVoiceStreamWav(stream, wav())).not.toThrow();
    const changed = wav(); changed[47] = 9;
    expect(() => requireVoiceStreamWav(stream, changed)).toThrow();
  });
  it.each([
    [audio], [audio, { ...final, sampleCount: 3 }], [{ ...audio, sequence: 1 }, final],
    [{ ...audio, sampleStart: 1 }, final], [{ ...audio, data: "!!!!" }, final],
    [audio, final, audio], [audio, { ...final, sha256: "bad" }],
    [{ ...audio, data: btoa("x") }, final],
  ])("rejects incomplete or contradictory stream events", async (...events) => {
    await expect(readVoiceStream(response(events), () => {})).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN" });
  });
  it("propagates a host revocation without accepting the partial audio", async () => {
    await expect(readVoiceStream(response([audio, { event: "error", code: "RIGHTS_DECISION_STALE", status: 403 }]), () => {}))
      .rejects.toMatchObject({ code: "RIGHTS_DECISION_STALE", status: 403 });
  });
  it("reconciles the stream against the exact saved WAV before returning a synthesis receipt", async () => {
    const content = new Uint8Array(44 + 48);
    content.set(wav().slice(0, 44));
    const header = new DataView(content.buffer);
    header.setUint32(4, content.length - 8, true);
    header.setUint32(40, 48, true);
    for (let i = 44; i < content.length; i++) content[i] = i;
    const digest = createHash("sha256").update(content).digest("hex");
    const artifact = { artifactId: "art-1", artifactVersionId: "av1_test", contentType: "audio/wav",
      sizeBytes: content.length, sha256: digest };
    const saved = { schema: "media.dev.speech-output.v1", scope: "DEV_ONLY", outputId: "art-1",
      replayed: true, artifact, lineage: { speechSchema: "media.dev.speech-output.v1", scope: "DEV_ONLY",
        kind: "LOCAL_TTS_AUDIO", requestId: "req-1", voice: "af_heart", locale: "en",
        model: { modelId: "kokoro", revision: "r1", weightsSha256: sha, manifestSha256: sha, licenseSpdx: "Apache-2.0" },
        audio: { sampleRate: 24_000, channels: 1, bitsPerSample: 16, durationMillis: 1, voiceCloning: "NOT_SUPPORTED" } } };
    const events = [{ ...audio, data: btoa(String.fromCharCode(...content.slice(44))) },
      { ...final, sha256: digest, sampleCount: 24 }];
    const fetcher = vi.fn(async (url: string) => url.endsWith("/stream") ? response(events)
      : url.includes("/speech/outputs/") ? Response.json(saved)
      : new Response(content, { headers: { "Content-Type": "audio/wav" } }));
    const client = createDevVoiceSynthesisClient({ origin: "http://localhost", bearerToken: () => "test", fetch: fetcher as typeof fetch });
    const request = { requestId: "req-1", text: "Hello", voice: "af_heart", locale: "en", speakingRate: 1 };
    const result = await client.streamSynthesize!(request, () => {});
    expect(result).toMatchObject({ status: 201, body: { replayed: false, artifact } });
    expect(fetcher).toHaveBeenCalledTimes(3);
    expect(fetcher.mock.calls.map(([url]) => url)).toContain(
      "http://localhost/dev/v1/speech/outputs/art-1?versionId=av1_test");
    events[0] = { ...events[0]!, data: btoa("ab".repeat(24)) } as typeof events[0];
    await expect(client.streamSynthesize!(request, () => {})).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN" });
  });
});
