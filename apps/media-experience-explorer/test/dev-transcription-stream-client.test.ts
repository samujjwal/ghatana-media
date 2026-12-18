import { describe, expect, it, vi } from "vitest";
import { createHash } from "node:crypto";
import { createDevTranscriptionStreamClient, readTranscriptionEvents } from "../src/dev-transcription-stream-client";

const source = { artifactId: "audio-1", artifactVersionId: "av1_audio_1", language: "en" };
const stream = { streamId: "stream-1", connectionToken: "opaque-token" };
const ack = { event: "ack", scope: "DEV_ONLY", sequence: 0 };
const partial = { event: "partial", scope: "DEV_ONLY", sequence: 0, text: "Hello" };
const final = { event: "final", scope: "DEV_ONLY", text: "Hello world", transcriptArtifactId: "transcript-1",
  transcriptVersionId: "av1_transcript_1", captionArtifactId: "caption-1", captionVersionId: "av1_caption_1" };
const ndjson = (events: unknown[]): Response => {
  const bytes = new TextEncoder().encode(events.map((event) => JSON.stringify(event) + "\n").join(""));
  return new Response(new ReadableStream({ start(controller) {
    for (let i = 0; i < bytes.length; i += 5) controller.enqueue(bytes.slice(i, i + 5));
    controller.close();
  } }), { headers: { "Content-Type": "application/x-ndjson; charset=utf-8" } });
};
const digest = (text: string) => createHash("sha256").update(text).digest("hex");
const transcriptText = JSON.stringify({ schema: "media.dev.speech-transcript.v1", language: "en", text: "Hello world" });
const captionText = "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nHello world\n";
const content = (body: string, type: string): Response => new Response(body, { headers: { "Content-Type": type } });
const caption = () => ({
  scope: "DEV_ONLY", schema: "media.dev.caption-version.v1", captionId: "caption-1",
  artifact: { artifactId: "caption-1", artifactVersionId: "av1_caption_1", sha256: digest(captionText), contentType: "text/vtt", sizeBytes: new TextEncoder().encode(captionText).length },
  kind: "LOCAL_STT_WEBVTT_UNREVIEWED", cues: [{ startMillis: 0, endMillis: 1000, text: "Hello world" }],
  lineage: { source: { ...source, sha256: "b".repeat(64), contentType: "audio/wav" },
    transcript: { artifactId: "transcript-1", artifactVersionId: "av1_transcript_1", sha256: digest(transcriptText) },
    transcriptArtifactId: "transcript-1" }, review: { establishesApproval: false },
});
const json = (body: unknown, status = 200): Response => Response.json(body, { status });

describe("source-bound transcription stream", () => {
  it("preserves bounded estimated word timings for a partial revision", async () => {
    const progress = vi.fn();
    const words = [{ text: "Hello", startMillis: 0, endMillis: 400 }, { text: "world", startMillis: 400, endMillis: 900 }];
    await readTranscriptionEvents(ndjson([ack, { ...partial, text: "Hello world", wordTimingBasis: "WHISPER_WORD_SPLIT_SEGMENTS", words }, final]), progress);
    expect(progress).toHaveBeenCalledWith({ event: "partial", sequence: 0, text: "Hello world", wordTimingBasis: "WHISPER_WORD_SPLIT_SEGMENTS", words });
  });
  it.each([
    { wordTimingBasis: "WHISPER_WORD_SPLIT_SEGMENTS", words: [{ text: "a", startMillis: -1, endMillis: 1 }] },
    { wordTimingBasis: "WHISPER_WORD_SPLIT_SEGMENTS", words: [{ text: "a", startMillis: 0, endMillis: 5001 }] },
    { wordTimingBasis: "WHISPER_WORD_SPLIT_SEGMENTS", words: [{ text: "a", startMillis: 0, endMillis: 500 }, { text: "b", startMillis: 400, endMillis: 600 }] },
    { wordTimingBasis: "UNAVAILABLE", words: [] },
    { wordTimingBasis: "INVENTED", words: [] },
  ])("rejects invalid word timing metadata", async (metadata) => {
    await expect(readTranscriptionEvents(ndjson([ack, { ...partial, ...metadata }, final]), () => {})).rejects.toThrow();
  });
  it("reads split UTF-8 frames and exposes progress before the final readback", async () => {
    const progress = vi.fn();
    const result = await readTranscriptionEvents(ndjson([ack, { ...partial, text: "नमस्ते" }, final]), progress);
    expect(result.captionArtifactId).toBe("caption-1");
    expect(progress).toHaveBeenCalledWith({ event: "partial", sequence: 0, text: "नमस्ते" });
    expect(progress).toHaveBeenCalledTimes(2);
  });
  it.each([
    [ack], [ack, { ...ack, sequence: 2 }, final], [partial, final],
    [ack, { ...partial, sequence: 1 }, final], [ack, final, ack],
    [ack, { ...final, captionVersionId: "a".repeat(64) }], [ack, { ...final, scope: "PRODUCTION" }],
  ])("rejects incomplete or inconsistent streams", async (...events) => {
    await expect(readTranscriptionEvents(ndjson(events), () => {})).rejects.toThrow();
  });
  it("propagates a rights refusal", async () => {
    await expect(readTranscriptionEvents(ndjson([ack, { event: "error", code: "RIGHTS_DECISION_STALE" }]), () => {}))
      .rejects.toThrow("RIGHTS_DECISION_STALE");
  });
  it("opens the exact source, resumes the same stream, and verifies caption lineage before final", async () => {
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(json({ scope: "DEV_ONLY", ...stream, sourceRef: "artifact:audio-1@av1_audio_1", clockDomainRef: "pcm-16000" }, 201))
      .mockResolvedValueOnce(ndjson([ack, partial, final]))
      .mockResolvedValueOnce(json(caption()))
      .mockResolvedValueOnce(content(transcriptText, "application/json"))
      .mockResolvedValueOnce(content(captionText, "text/vtt"));
    const client = createDevTranscriptionStreamClient({ origin: "http://localhost", bearerToken: () => "token", fetch: fetcher });
    const opened = await client.open(source);
    const events = vi.fn();
    await expect(client.run(source, opened, events)).resolves.toMatchObject({ captionArtifactId: "caption-1" });
    expect(JSON.parse(String(fetcher.mock.calls[1]?.[1]?.body))).toEqual({ ...source, ...stream });
    expect(fetcher.mock.calls[2]?.[0]).toBe("http://localhost/dev/v1/captions/caption-1");
    expect(events.mock.calls.at(-1)?.[0]).toMatchObject({ event: "final" });
  });
  it("withholds final output when the registered caption belongs to another source", async () => {
    const view = caption(); view.lineage.source.artifactId = "other";
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(ndjson([ack, final])).mockResolvedValueOnce(json(view));
    const client = createDevTranscriptionStreamClient({ origin: "http://localhost", bearerToken: () => "token", fetch: fetcher });
    const events = vi.fn();
    await expect(client.run(source, stream, events)).rejects.toThrow();
    expect(events.mock.calls.some(([event]) => event.event === "final")).toBe(false);
  });
  it("withholds final output when registered transcript bytes disagree with the stream", async () => {
    const view = caption();
    const changed = JSON.stringify({ schema: "media.dev.speech-transcript.v1", language: "en", text: "Different text" });
    view.lineage.transcript.sha256 = digest(changed);
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(ndjson([ack, final])).mockResolvedValueOnce(json(view))
      .mockResolvedValueOnce(content(changed, "application/json")).mockResolvedValueOnce(content(captionText, "text/vtt"));
    const events = vi.fn();
    const client = createDevTranscriptionStreamClient({ origin: "http://localhost", bearerToken: () => "token", fetch: fetcher });
    await expect(client.run(source, stream, events)).rejects.toThrow();
    expect(events.mock.calls.some(([event]) => event.event === "final")).toBe(false);
  });
  it("rejects invalid language tags before opening a server session", async () => {
    const fetcher = vi.fn<typeof fetch>();
    const client = createDevTranscriptionStreamClient({ origin: "http://localhost", bearerToken: () => "token", fetch: fetcher });
    await expect(client.open({ ...source, language: "ne-NP" })).rejects.toThrow();
    expect(fetcher).not.toHaveBeenCalled();
  });
  it("rejects an open response bound to a different source", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(json({
      scope: "DEV_ONLY", ...stream, sourceRef: "artifact:other@av1_audio_1", clockDomainRef: "pcm-16000",
    }));
    const client = createDevTranscriptionStreamClient({ origin: "http://localhost", bearerToken: () => "token", fetch: fetcher });
    await expect(client.open(source)).rejects.toThrow();
  });
});
