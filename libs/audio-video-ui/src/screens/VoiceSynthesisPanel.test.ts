// @vitest-environment jsdom
import React from "react";
import { createHash, webcrypto } from "node:crypto";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { VoiceSynthesisPanel } from "./VoiceSynthesisPanel";
import {
  DevVoiceHostError, describeVoiceFailure, parseVoiceCapabilities, parseVoiceSynthesisView,
  type DevVoiceHostResponse, type DevVoiceSynthesisPort, type DevVoiceSynthesisRequest,
  type DevVoiceTimelinePlacement,
} from "./devVoiceSynthesis";

beforeEach(() => vi.stubGlobal("crypto", webcrypto));
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

const SHA = "b".repeat(64);
const replacementEngine = { modelId: "replacement-host-model", revision: "f3ff357", weightsSha256: "c".repeat(64),
  manifestSha256: SHA, licenseSpdx: "Apache-2.0" };
const capabilitiesBody = (over: Record<string, unknown> = {}): unknown => ({
  scope: "DEV_ONLY",
  speechToText: { ready: false, installState: "NOT_CONFIGURED" },
  textToSpeech: {
    ready: true, installState: "VERIFIED", modelId: "hexgrad/Kokoro-82M", revision: "f3ff357",
    manifestSha256: SHA, licenseSpdx: "Apache-2.0",
    verifiedLanguages: ["en"], voices: ["af_heart", "am_michael"], defaultVoice: "af_heart", voiceCloning: "NOT_SUPPORTED",
    maxTextChars: 2000, attribution: { noticeRequired: true, notice: "Kokoro-82M (c) hexgrad, Apache-2.0 attribution notice." },
    ...over,
  },
});
const synthBody = (over: {
  replayed?: boolean; durationMillis?: number; request?: DevVoiceSynthesisRequest; lineage?: Record<string, unknown>;
} = {}): unknown => ({
  schema: "media.dev.speech-output.v1", scope: "DEV_ONLY", outputId: "art-1", replayed: over.replayed ?? false,
  note: "DEV_ONLY synthesized speech",
  artifact: { artifactId: "art-1", artifactVersionId: "av1_test_voice", contentType: "audio/wav", sizeBytes: 100000, sha256: SHA },
  lineage: { speechSchema: "media.dev.speech-output.v1", scope: "DEV_ONLY", kind: "LOCAL_TTS_AUDIO", requestId: over.request?.requestId ?? "voice-fixed",
    voice: over.request?.voice ?? "am_michael", locale: over.request?.locale ?? "en",
    speakingRate: over.request?.speakingRate ?? 1,
    inputTextSha256: createHash("sha256").update(over.request?.text ?? "", "utf8").digest("hex"),
    model: { modelId: "hexgrad/Kokoro-82M", revision: "f3ff357", weightsSha256: "c".repeat(64),
      manifestSha256: SHA, licenseSpdx: "Apache-2.0" },
    audio: { sampleRate: 24000, channels: 1, bitsPerSample: 16, durationMillis: over.durationMillis ?? 2500, voiceCloning: "NOT_SUPPORTED" },
    ...over.lineage },
});
const ok = (status: number, body: unknown): Promise<DevVoiceHostResponse> => Promise.resolve({ status, body });
type FakePort = { [K in keyof DevVoiceSynthesisPort]-?: ReturnType<typeof vi.fn> };
function fakePort(over: Partial<DevVoiceSynthesisPort> = {}, caps: unknown = capabilitiesBody()): FakePort {
  const engine = (caps as { textToSpeech?: Record<string, unknown> }).textToSpeech ?? {};
  const synthesize = over.synthesize ?? vi.fn((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request, lineage: {
    model: {
      modelId: engine.modelId, revision: engine.revision, weightsSha256: "c".repeat(64),
      manifestSha256: engine.manifestSha256, licenseSpdx: engine.licenseSpdx,
    },
  } })));
  return {
    getCapabilities: vi.fn(() => ok(200, caps)),
    synthesize,
    replaySynthesis: vi.fn((request: DevVoiceSynthesisRequest) => synthesize(request)),
    replayStreamSynthesis: over.streamSynthesize
      ? vi.fn((request: DevVoiceSynthesisRequest, progress: (count: number) => void) => over.streamSynthesize!(request, progress))
      : undefined,
    readArtifactContent: undefined,
    addToTimeline: undefined,
    ...over,
  } as unknown as FakePort;
}
const asPort = (port: FakePort): DevVoiceSynthesisPort => port as unknown as DevVoiceSynthesisPort;
const ids = (): (() => string) => { let n = 0; return () => `voice-req-${++n}`; };
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accept) => { resolve = accept; });
  return { promise, resolve };
}

function voiceWav(samples = 24): Uint8Array {
  const bytes = new Uint8Array(44 + samples * 2);
  const data = new DataView(bytes.buffer);
  const tag = (offset: number, value: string) => bytes.set(new TextEncoder().encode(value), offset);
  tag(0, "RIFF"); data.setUint32(4, bytes.length - 8, true); tag(8, "WAVE"); tag(12, "fmt ");
  data.setUint32(16, 16, true); data.setUint16(20, 1, true); data.setUint16(22, 1, true);
  data.setUint32(24, 24_000, true); data.setUint32(28, 48_000, true); data.setUint16(32, 2, true); data.setUint16(34, 16, true);
  tag(36, "data"); data.setUint32(40, samples * 2, true);
  return bytes;
}

async function mounted(port: FakePort, locked = false) {
  render(React.createElement(VoiceSynthesisPanel, { voice: asPort(port), locked, newRequestId: ids() }));
  await waitFor(() => expect(screen.getByLabelText("Voice")).toBeTruthy());
  await waitFor(() => expect((screen.getByLabelText("Voice") as HTMLSelectElement).options.length).toBeGreaterThan(0));
}
const type = (text: string) => fireEvent.change(screen.getByLabelText("Text to speak"), { target: { value: text } });
const options = (label: string) => Array.from((screen.getByLabelText(label) as HTMLSelectElement).options).map((o) => o.value);

describe("VoiceSynthesisPanel", () => {
  it.each(["valid", "corrupt"] as const)("renders the host player only for verified WAV bytes: %s", async (scenario) => {
    const bytes = voiceWav();
    const sha256 = createHash("sha256").update(bytes).digest("hex");
    const returned = bytes.slice();
    if (scenario === "corrupt") returned[44] = 1;
    const originalUrl = globalThis.URL;
    vi.stubGlobal("URL", class extends originalUrl {
      static createObjectURL() { return "blob:verified-player"; }
      static revokeObjectURL() { /* test URL */ }
    });
    const player = vi.fn(() => React.createElement("p", null, "Host voice player"));
    const port = fakePort({
      synthesize: async (request) => {
        const body = synthBody({ request, durationMillis: 1 }) as { artifact: Record<string, unknown> };
        return { status: 201, body: { ...body, artifact: { ...body.artifact, sizeBytes: bytes.length, sha256 } } };
      },
      readArtifactContent: async () => ({ status: 200, contentType: "audio/wav", bytes: returned }),
    });
    render(React.createElement(VoiceSynthesisPanel, { voice: asPort(port), renderWavPlayer: player }));
    await waitFor(() => expect((screen.getByLabelText("Voice") as HTMLSelectElement).options.length).toBeGreaterThan(0));
    type("A stock voice.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    expect(player).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: /Preview WAV/u }));
    if (scenario === "valid") {
      await screen.findByText("Host voice player");
      expect(player).toHaveBeenCalledWith("blob:verified-player", expect.objectContaining({
        artifactId: "art-1", artifactVersionId: "av1_test_voice", sha256,
      }));
    } else {
      expect((await screen.findByRole("alert")).textContent).toContain("CONTENT_DIGEST_MISMATCH");
      expect(player).not.toHaveBeenCalled();
    }
  });

  it("reports stream progress and exposes the result only after its receipt resolves", async () => {
    const result = deferred<DevVoiceHostResponse>();
    const streamSynthesize = vi.fn((_: DevVoiceSynthesisRequest, progress: (samples: number) => void) => {
      progress(480);
      return result.promise;
    });
    const port = fakePort({ streamSynthesize });
    await mounted(port);
    fireEvent.change(screen.getByLabelText("Text to speak"), { target: { value: "Hello world." } });
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await waitFor(() => expect(screen.getByText(/Receiving PCM: 480 samples/u)).toBeTruthy());
    expect(screen.queryByRole("heading", { name: "Synthesized clip" })).toBeNull();
    expect(port.synthesize).not.toHaveBeenCalled();
    const request = streamSynthesize.mock.calls[0]![0];
    await act(async () => result.resolve({ status: 201, body: synthBody({ request }) }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
  });
  it("opens the rights inspector for the exact result without granting rights", async () => {
    const inspect = vi.fn();
    const port = fakePort();
    const view = render(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(port), onInspectSourceRights: inspect,
    }));
    await waitFor(() => expect(options("Voice").length).toBeGreaterThan(0));
    type("A stock voice.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    const button = screen.getByRole("button", { name: "Inspect source rights" });
    expect(inspect).not.toHaveBeenCalled();
    fireEvent.click(button);
    expect(inspect).toHaveBeenCalledOnce();
    expect(inspect).toHaveBeenCalledWith(expect.objectContaining({
      artifactId: "art-1", artifactVersionId: "av1_test_voice",
    }));
    view.rerender(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(port), onInspectSourceRights: inspect, locked: true,
    }));
    expect(screen.queryByRole("button", { name: "Inspect source rights" })).toBeNull();
    expect(inspect).toHaveBeenCalledOnce();
  });

  it.each(["valid", "corrupt", "edited"] as const)("hands off only the current verified clip to the mixer: %s", async (scenario) => {
    const bytes = voiceWav();
    const sha256 = createHash("sha256").update(bytes).digest("hex");
    let finish!: (value: { status: number; contentType: string; bytes: Uint8Array }) => void;
    const read = vi.fn(() => new Promise<{ status: number; contentType: string; bytes: Uint8Array }>((resolve) => { finish = resolve; }));
    const port = fakePort({
      synthesize: async (request) => {
        const body = synthBody({ request, durationMillis: 1 }) as { artifact: Record<string, unknown> };
        return { status: 201, body: { ...body, artifact: { ...body.artifact, sizeBytes: bytes.length, sha256 } } };
      },
      readArtifactContent: read,
    });
    const open = vi.fn();
    render(React.createElement(VoiceSynthesisPanel, { voice: asPort(port), onOpenInMixer: open }));
    await waitFor(() => expect((screen.getByLabelText("Voice") as HTMLSelectElement).options.length).toBeGreaterThan(0));
    type("A stock voice.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    fireEvent.click(screen.getByRole("button", { name: "Open verified clip in mixer" }));
    await waitFor(() => expect(read).toHaveBeenCalledOnce());
    expect(read).toHaveBeenCalledWith(expect.objectContaining({ artifactId: "art-1", artifactVersionId: "av1_test_voice", sha256 }));
    if (scenario === "edited") type("Changed.");
    const returned = scenario === "corrupt" ? bytes.slice() : bytes;
    if (scenario === "corrupt") returned[44] = 1;
    await act(async () => finish({ status: 200, contentType: "audio/wav", bytes: returned }));
    if (scenario === "valid") {
      await waitFor(() => expect(open).toHaveBeenCalledWith(expect.objectContaining({
        artifactId: "art-1", artifactVersionId: "av1_test_voice", sha256,
      })));
      expect(screen.getByText(/No mix was submitted/u)).toBeTruthy();
    } else {
      expect(open).not.toHaveBeenCalled();
      if (scenario === "corrupt") expect((await screen.findByRole("alert")).textContent).toContain("CONTENT_DIGEST_MISMATCH");
    }
  });

  it.each(["voice", "locale", "text", "rate", "phrase", "output"] as const)(
    "withdraws the previous clip and placement controls when %s changes", async (field) => {
      const port = fakePort({ readOutput: vi.fn() }, capabilitiesBody({ verifiedLanguages: ["en", "es"] }));
      await mounted(port);
      type("First phrase. Second phrase.");
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      await screen.findByRole("heading", { name: "Synthesized clip" });
      const fields = {
        voice: ["Voice", "am_michael"], locale: ["Locale", "es"], text: ["Text to speak", "Changed text."],
        rate: ["Speaking rate (0.5 to 2.0)", "1.2"], phrase: ["Phrase to preview", "1"], output: ["Synthesis artifact ID", "other-output"],
      } as const;
      const [label, value] = fields[field];
      fireEvent.change(screen.getByLabelText(label), { target: { value } });
      expect(screen.queryByRole("heading", { name: "Synthesized clip" })).toBeNull();
      expect(screen.queryByRole("button", { name: "Add to timeline" })).toBeNull();
      expect(screen.getByText(/Inputs changed. Synthesize again/u)).toBeTruthy();
      expect(port.synthesize).toHaveBeenCalledTimes(1);
    },
  );

  it("stops verified playback and releases its URL when the request changes", async () => {
    const bytes = voiceWav();
    const sha256 = createHash("sha256").update(bytes).digest("hex");
    const revoke = vi.fn();
    const originalUrl = globalThis.URL;
    vi.stubGlobal("URL", class extends originalUrl {
      static createObjectURL() { return "blob:verified-voice"; }
      static revokeObjectURL = revoke;
    });
    const pause = vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => undefined);
    const load = vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => undefined);
    const port = fakePort({
      synthesize: async (request) => {
        const body = synthBody({ request, durationMillis: 1 }) as { artifact: Record<string, unknown> };
        return { status: 201, body: { ...body, artifact: { ...body.artifact, sizeBytes: bytes.length, sha256 } } };
      },
      readArtifactContent: async () => ({ status: 200, contentType: "audio/wav", bytes }),
    });
    await mounted(port);
    type("Original text.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    fireEvent.click(screen.getByRole("button", { name: /Preview WAV/u }));
    await waitFor(() => expect(document.querySelector("audio[data-verified-preview]")).toBeTruthy());
    type("Revised text.");
    expect(document.querySelector("audio[data-verified-preview]")).toBeNull();
    expect(pause).toHaveBeenCalled();
    expect(load).toHaveBeenCalled();
    expect(revoke).toHaveBeenCalledWith("blob:verified-voice");
    pause.mockRestore(); load.mockRestore();
  });

  it.each(["invalid format", "wrong duration"] as const)("refuses a hash-matching WAV with %s", async (fault) => {
    const bytes = voiceWav();
    if (fault === "invalid format") new DataView(bytes.buffer).setUint16(22, 2, true);
    const sha256 = createHash("sha256").update(bytes).digest("hex");
    const read = vi.fn(async () => ({ status: 200, contentType: "audio/wav", bytes }));
    const port = fakePort({
      synthesize: async (request) => {
        const body = synthBody({ request, durationMillis: fault === "wrong duration" ? 2 : 1 }) as { artifact: Record<string, unknown> };
        return { status: 201, body: { ...body, artifact: { ...body.artifact, sizeBytes: bytes.length, sha256 } } };
      },
      readArtifactContent: read,
    });
    await mounted(port);
    type("Text.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    fireEvent.click(screen.getByRole("button", { name: /Preview WAV/u }));
    await waitFor(() => expect(document.querySelector('[data-failure="INVALID_VOICE_AUDIO"]')).toBeTruthy());
    expect(document.querySelector("audio[data-verified-preview]")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: /Download WAV/u }));
    await waitFor(() => expect(read).toHaveBeenCalledTimes(2));
    expect(document.querySelector('[data-content-state="failed"]')).toBeTruthy();
  });

  it("withholds an invalid placement receipt and checks saved IDs before contacting the host", async () => {
    const place = vi.fn(async (request: { clipId: string }) => ({ projectId: "", timelineId: "timeline-main",
      revisionId: "revision-1", trackId: "audio-voice", clipId: request.clipId }));
    const readPlacement = vi.fn();
    const port = fakePort({ addToTimeline: place, readTimelinePlacement: readPlacement });
    await mounted(port);
    type("Source text.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await screen.findByRole("heading", { name: "Synthesized clip" });
    fireEvent.click(screen.getByRole("button", { name: "Add to timeline" }));
    await waitFor(() => expect(document.querySelector("[data-timeline-status]")?.textContent).toContain("Placement is unconfirmed"));
    expect(document.querySelector("[data-timeline-status]")?.textContent).not.toContain("Added clip");
    fireEvent.click(screen.getByText("Check a saved timeline placement"));
    fireEvent.change(screen.getByLabelText("Project ID"), { target: { value: "../other" } });
    fireEvent.change(screen.getByLabelText("Revision ID"), { target: { value: "revision-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Check saved revision" }));
    await waitFor(() => expect(document.querySelector("[data-timeline-status]")?.textContent).toContain("No read or edit was requested"));
    expect(readPlacement).not.toHaveBeenCalled();
    expect(place).toHaveBeenCalledOnce();
  });

  it("lists only the voices and locales the host reports and shows the licence and attribution notice", async () => {
    const port = fakePort({}, capabilitiesBody({ voices: ["af_heart", "am_michael"], verifiedLanguages: ["en", "xx"] }));
    await mounted(port);
    expect(options("Voice")).toEqual(["af_heart", "am_michael"]);
    expect(options("Locale")).toEqual(["en", "xx"]);
    const licence = document.querySelector("[data-voice-licence]")!;
    expect(licence.textContent).toContain("Apache-2.0");
    expect(licence.textContent).toContain("Kokoro-82M (c) hexgrad, Apache-2.0 attribution notice.");
    expect(licence.textContent).toContain(`Installed model manifest SHA-256: ${SHA}`);
    expect(licence.querySelector("code.voice-hash")?.textContent).toBe(SHA);
    expect(licence.textContent).toContain("license is not a consent record");
    expect(licence.textContent).toContain("not supported");
    expect(port.getCapabilities).toHaveBeenCalledTimes(1);
  });

  it("follows the selected locale when the host reports a voice-language map", async () => {
    const port = fakePort({}, capabilitiesBody({ voices: ["af_heart", "am_michael", "ef_dora", "em_alex"], verifiedLanguages: ["en", "es"],
      voiceLanguages: { af_heart: "en", am_michael: "en", ef_dora: "es", em_alex: "es" } }));
    await mounted(port);
    expect(options("Locale")).toEqual(["en", "es"]);
    expect(options("Voice")).toEqual(["af_heart", "am_michael"]);
    fireEvent.change(screen.getByLabelText("Locale"), { target: { value: "es" } });
    expect(options("Voice")).toEqual(["ef_dora", "em_alex"]);
    expect((screen.getByLabelText("Voice") as HTMLSelectElement).value).toBe("ef_dora");
    type("Hola.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(port.synthesize).toHaveBeenCalled());
    expect(port.synthesize).toHaveBeenCalledWith(expect.objectContaining({ voice: "ef_dora", locale: "es" }));
    expect(describeVoiceFailure(new DevVoiceHostError("VOICE_LOCALE_MISMATCH", 422, "x")).text).toContain("does not speak");
  });

  it("offers a different voice set when the host reports different voices (nothing is hard-coded)", async () => {
    await mounted(fakePort({}, capabilitiesBody({ voices: ["zz_test"], defaultVoice: "zz_test", verifiedLanguages: ["ne"] })));
    expect(options("Voice")).toEqual(["zz_test"]);
    expect(options("Locale")).toEqual(["ne"]);
    expect(document.body.textContent).not.toContain("af_heart");
  });

  it("fails closed and disables the form when the model is not ready or capabilities are unreadable", async () => {
    render(React.createElement(VoiceSynthesisPanel, { voice: asPort(fakePort({}, capabilitiesBody({ ready: false, installState: "REJECTED", voices: [], verifiedLanguages: [] }))) }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent).toContain("not available"));
    const unavailableStatus = document.querySelector("[data-capabilities-status]")!;
    expect(unavailableStatus.textContent).toContain("not available");
    for (const control of [
      screen.getByLabelText("Voice"),
      screen.getByLabelText("Locale"),
      screen.getByLabelText("Text to speak"),
      screen.getByLabelText(/Speaking rate/u),
      screen.getByRole("button", { name: "Synthesize" }),
    ]) {
      expect((control as HTMLButtonElement).disabled).toBe(true);
      expect(control.getAttribute("aria-describedby")?.split(/\s+/u)).toContain(unavailableStatus.id);
    }
    expect(screen.getByLabelText("Text to speak").getAttribute("aria-describedby")?.split(/\s+/u))
      .toContain(document.querySelector(".voice-count")!.id);
    cleanup();
    const broken = fakePort({ getCapabilities: vi.fn(() => Promise.reject(new DevVoiceHostError("HTTP_ERROR", 503, "down"))) });
    render(React.createElement(VoiceSynthesisPanel, { voice: asPort(broken) }));
    await waitFor(() => expect(screen.getByText(/HTTP_ERROR/u)).toBeTruthy());
    expect(screen.getByRole("button", { name: "Retry reading capabilities" })).toBeTruthy();
    const capabilityFailure = document.querySelector("[data-capabilities-status]")!;
    expect(screen.getByRole("button", { name: "Synthesize" }).getAttribute("aria-describedby")?.split(/\s+/u))
      .toContain(capabilityFailure.id);
  });

  it("fails closed when a ready host omits the installed model manifest identity", async () => {
    const port = fakePort({}, capabilitiesBody({ manifestSha256: undefined }));
    render(React.createElement(VoiceSynthesisPanel, { voice: asPort(port) }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("exact installed model identity"));
    expect(screen.getByRole("button", { name: "Synthesize" }).hasAttribute("disabled")).toBe(true);
    expect(port.synthesize).not.toHaveBeenCalled();
  });

  it("validates input before any request and moves focus to the text field", async () => {
    const port = fakePort();
    await mounted(port);
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    expect(screen.getByRole("alert").textContent).toContain("Enter the text to speak.");
    expect(document.activeElement).toBe(screen.getByLabelText("Text to speak"));
    expect(screen.getByLabelText("Text to speak").getAttribute("aria-invalid")).toBe("true");
    expect(document.getElementById(screen.getByLabelText("Text to speak").getAttribute("aria-errormessage")!)?.textContent)
      .toBe("Enter the text to speak.");
    expect(screen.getByLabelText(/Speaking rate/u).getAttribute("aria-invalid")).toBeNull();
    expect(port.synthesize).not.toHaveBeenCalled();
    type("hello");
    fireEvent.change(screen.getByLabelText(/Speaking rate/u), { target: { value: "9" } });
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    expect(screen.getByRole("alert").textContent).toContain("Speaking rate");
    expect(document.activeElement).toBe(screen.getByLabelText(/Speaking rate/u));
    expect(screen.getByLabelText("Text to speak").getAttribute("aria-invalid")).toBeNull();
    expect(screen.getByLabelText(/Speaking rate/u).getAttribute("aria-invalid")).toBe("true");
    expect(document.getElementById(screen.getByLabelText(/Speaking rate/u).getAttribute("aria-errormessage")!)?.textContent)
      .toBe("Speaking rate must be a number from 0.5 to 2.0.");
    expect(port.synthesize).not.toHaveBeenCalled();
  });

  it("synthesizes the selected voice and locale, shows the typed result and verified playback controls", async () => {
    const read = vi.fn(async () => ({ status: 200, contentType: "audio/wav", bytes: new Uint8Array([1, 2, 3]) }));
    const port = fakePort({ readArtifactContent: read });
    await mounted(port);
    fireEvent.change(screen.getByLabelText("Voice"), { target: { value: "am_michael" } });
    type("The quick brown fox.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    // This fake-host DEV_ONLY response checks the local focus transition, not real synthesis or playback qualification.
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole("heading", { name: "Synthesized clip" })));
    expect(port.synthesize).toHaveBeenCalledWith({ requestId: "voice-req-1", text: "The quick brown fox.", voice: "am_michael", locale: "en", speakingRate: 1 });
    expect(document.querySelector("[data-result-voice]")!.textContent).toBe("am_michael");
    expect(document.querySelector("[data-result-duration]")!.textContent).toBe("2.50 s");
    expect(document.querySelector("[data-synthesis-result]")!.textContent).toContain(`Model manifest${SHA}`);
    expect(Array.from(document.querySelectorAll("[data-synthesis-result] code.voice-hash"), (node) => node.textContent))
      .toEqual([SHA, "c".repeat(64)]);
    expect(screen.getByRole("button", { name: /Preview WAV/u })).toBeTruthy();
    expect(screen.getByRole("button", { name: /Download WAV/u })).toBeTruthy();
    // Preview verifies the SHA-256 first: wrong bytes are refused and never played.
    fireEvent.click(screen.getByRole("button", { name: /Preview WAV/u }));
    await waitFor(() => expect(document.querySelector('[data-content-state="failed"]')).toBeTruthy());
    expect(document.querySelector("[data-verified-preview]")).toBeNull();
  });

  it("previews the exact selected phrase through the authenticated stock-synthesis port and exposes missing person-source authority", async () => {
    const port = fakePort();
    await mounted(port);
    type("First sentence. Second sentence!\nThird sentence?");
    const authority = document.querySelector("[data-voice-authority]")!;
    expect(authority.textContent).toContain("current consent/revocation observation");
    expect(authority.textContent).toContain("voice-stem processing are unavailable");

    const phrase = screen.getByLabelText("Phrase to preview");
    expect(Array.from((phrase as HTMLSelectElement).options, (option) => option.textContent)).toEqual([
      "Phrase 1: First sentence.", "Phrase 2: Second sentence!", "Phrase 3: Third sentence?",
    ]);
    fireEvent.change(phrase, { target: { value: "1" } });
    fireEvent.click(screen.getByRole("button", { name: "Preview selected phrase" }));

    await waitFor(() => expect(port.synthesize).toHaveBeenCalledTimes(1));
    expect(port.synthesize).toHaveBeenCalledWith({
      requestId: "voice-req-1", text: "Second sentence!", voice: "af_heart", locale: "en", speakingRate: 1,
    });
    await waitFor(() => expect(screen.getByRole("heading", { name: "Synthesized phrase preview" })).toBeTruthy());
    expect(screen.getByText("Phrase preview registered.")).toBeTruthy();
    expect(document.querySelector("[data-synthesis-result]")!.textContent).toContain("Created.");
  });

  it("clears the previous result while a different synthesis request is pending", async () => {
    let finishSecond!: (response: DevVoiceHostResponse) => void;
    const synthesize = vi.fn()
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })))
      .mockImplementationOnce(() => new Promise<DevVoiceHostResponse>((resolve) => { finishSecond = resolve; }));
    const port = fakePort({ synthesize });
    await mounted(port);

    type("First clip.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());

    type("Second clip.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(2));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    expect(screen.getByText(/Synthesizing with the local model/u)).toBeTruthy();

    finishSecond({ status: 201, body: synthBody({ request: synthesize.mock.calls[1]![0] }) });
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
  });

  it("ignores late capabilities from the previous host after a port change", async () => {
    const oldCapabilities = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({ getCapabilities: vi.fn(() => oldCapabilities.promise) });
    const newHost = fakePort({}, capabilitiesBody({
      modelId: "replacement-host-model", voices: ["ne_voice"], defaultVoice: "ne_voice", verifiedLanguages: ["ne"],
    }));
    const requestId = ids();
    const view = render(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(oldHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(oldHost.getCapabilities).toHaveBeenCalledTimes(1));

    view.rerender(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(newHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(options("Voice")).toEqual(["ne_voice"]));
    expect(document.querySelector("[data-capabilities-status]")!.textContent).toContain("replacement-host-model");

    oldCapabilities.resolve({ status: 200, body: capabilitiesBody({
      modelId: "stale-old-host-model", voices: ["old_voice"], defaultVoice: "old_voice", verifiedLanguages: ["en"],
    }) });
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    expect(options("Voice")).toEqual(["ne_voice"]);
  });

  it("does not dispatch after a host switch while the old input digest is pending", async () => {
    const oldDigest = deferred<ArrayBuffer>();
    const digest = vi.spyOn(globalThis.crypto.subtle, "digest").mockImplementationOnce(() => oldDigest.promise);
    const oldHost = fakePort();
    const newSynthesis = deferred<DevVoiceHostResponse>();
    const newHost = fakePort({ synthesize: vi.fn(() => newSynthesis.promise) }, capabilitiesBody({
      modelId: "replacement-host-model", voices: ["ne_voice"], defaultVoice: "ne_voice", verifiedLanguages: ["ne"],
    }));
    const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(oldHost) }));
    try {
      await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));
      const oldInput = "Old host request awaiting its digest.";
      type(oldInput);
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      await waitFor(() => expect(digest).toHaveBeenCalledTimes(1));
      expect(oldHost.synthesize).not.toHaveBeenCalled();

      view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(newHost) }));
      await waitFor(() => expect(options("Voice")).toEqual(["ne_voice"]));
      expect(document.querySelector("[data-capabilities-status]")!.textContent).toContain("replacement-host-model");
      expect((screen.getByLabelText("Text to speak") as HTMLTextAreaElement).value).toBe("");

      type("Current host request.");
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      await waitFor(() => expect(newHost.synthesize).toHaveBeenCalledTimes(1));
      const newRequest = newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest;
      const oldDigestBytes = createHash("sha256").update(oldInput, "utf8").digest();
      await act(async () => {
        oldDigest.resolve(new Uint8Array(oldDigestBytes).buffer);
        await Promise.resolve();
        await Promise.resolve();
      });
      expect(oldHost.synthesize).not.toHaveBeenCalled();
      expect(document.querySelector("[data-capabilities-status]")!.textContent).toContain("replacement-host-model");
      expect((screen.getByRole("button", { name: "Synthesizing…" }) as HTMLButtonElement).disabled).toBe(true);

      newSynthesis.resolve({ status: 201, body: synthBody({ request: newRequest, lineage: { model: replacementEngine } }) });
      await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    } finally {
      digest.mockRestore();
    }
  });

  it("clears previous host result and ignores late synthesis and finally updates", async () => {
    const oldSynthesis = deferred<DevVoiceHostResponse>();
    const newSynthesis = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({ synthesize: vi.fn(() => oldSynthesis.promise) });
    const newHost = fakePort({ synthesize: vi.fn(() => newSynthesis.promise) }, capabilitiesBody({ modelId: "replacement-host-model" }));
    const requestId = ids();
    const view = render(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(oldHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));

    type("Same request on a new host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(oldHost.synthesize).toHaveBeenCalledTimes(1));
    const oldRequest = oldHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest;

    view.rerender(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(newHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    type("Same request on a new host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(newHost.synthesize).toHaveBeenCalledTimes(1));
    const newRequest = newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest;
    expect(newRequest.requestId).not.toBe(oldRequest.requestId);

    oldSynthesis.resolve({ status: 201, body: synthBody({ request: oldRequest }) });
    await waitFor(() => expect(screen.getByText(/Synthesizing with the local model/u)).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();

    newSynthesis.resolve({ status: 201, body: synthBody({ request: newRequest, lineage: { model: replacementEngine } }) });
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
  });

  it("hides an already shown clip and placement immediately when the host changes", async () => {
    const replacementCapabilities = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({
      addToTimeline: vi.fn(async (request: { clipId: string }) => ({
        projectId: "old-project", timelineId: "old-timeline", revisionId: "old-revision",
        clipId: request.clipId, trackId: "old-track",
      })),
      readOutput: vi.fn(() => ok(200, synthBody())),
    });
    const newHost = fakePort({
      getCapabilities: vi.fn(() => replacementCapabilities.promise),
      readOutput: vi.fn(() => ok(200, synthBody())),
    });
    const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(oldHost) }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));

    type("Old host clip.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Add to timeline" }));
    await waitFor(() => expect(document.querySelector('[data-timeline-status="placed"]')).toBeTruthy());
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });

    view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(newHost) }));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    expect((screen.getByLabelText("Text to speak") as HTMLTextAreaElement).value).toBe("");
    expect((screen.getByLabelText("Synthesis artifact ID") as HTMLInputElement).value).toBe("");
    expect(document.querySelector("[data-failure-code]")).toBeNull();
    expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("Reading the admitted voices and locales");

    replacementCapabilities.resolve({ status: 200, body: capabilitiesBody({ modelId: "replacement-host-model" }) });
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
  });

  it("keeps each host's retry request identifier separate across A-to-B-to-A switching", async () => {
    const newHostSynthesis = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({
      synthesize: vi.fn()
        .mockRejectedValueOnce(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "not observed"))
        .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request }))),
    });
    const newHost = fakePort({ synthesize: vi.fn(() => newHostSynthesis.promise) },
      capabilitiesBody({ modelId: "replacement-host-model" }));
    const requestId = ids();
    const view = render(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(oldHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));

    type("Retry on the original host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    const originalRequestId = (oldHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest).requestId;

    view.rerender(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(newHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    type("Retry on the original host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(newHost.synthesize).toHaveBeenCalledTimes(1));
    const newHostRequestId = (newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest).requestId;
    expect(newHostRequestId).not.toBe(originalRequestId);

    newHostSynthesis.resolve({
      status: 201, body: synthBody({ request: newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest,
        lineage: { model: replacementEngine } }),
    });
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());

    view.rerender(React.createElement(VoiceSynthesisPanel, {
      voice: asPort(oldHost), newRequestId: requestId,
    }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("hexgrad/Kokoro-82M"));
    type("Retry on the original host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(oldHost.synthesize).toHaveBeenCalledTimes(2));
    expect((oldHost.synthesize.mock.calls[1]![0] as DevVoiceSynthesisRequest).requestId)
      .toBe(originalRequestId);
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
  });

  it("ignores a reopened result and its finally update after switching hosts", async () => {
    const oldRead = deferred<DevVoiceHostResponse>();
    const newSynthesis = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({ readOutput: vi.fn(() => oldRead.promise) });
    const newHost = fakePort({
      synthesize: vi.fn(() => newSynthesis.promise), readOutput: vi.fn(() => ok(200, synthBody())),
    }, capabilitiesBody({ modelId: "replacement-host-model" }));
    const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(oldHost) }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Reopen synthesis" }));
    await waitFor(() => expect(oldHost.readOutput).toHaveBeenCalledWith("art-1"));

    view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(newHost) }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    expect((screen.getByLabelText("Synthesis artifact ID") as HTMLInputElement).value).toBe("");

    type("Current host synthesis.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(newHost.synthesize).toHaveBeenCalledTimes(1));
    const newRequest = newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest;
    oldRead.resolve({ status: 200, body: synthBody({ request: { ...newRequest, requestId: "old-host-request" } }) });
    await waitFor(() => expect(screen.getByText(/Synthesizing with the local model/u)).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();

    newSynthesis.resolve({ status: 201, body: synthBody({ request: newRequest, lineage: { model: replacementEngine } }) });
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
  });

  it("blocks synthesis during timeline placement and ignores a placement completed after host change", async () => {
    const oldPlacement = deferred<DevVoiceTimelinePlacement>();
    const newSynthesis = deferred<DevVoiceHostResponse>();
    const oldHost = fakePort({ addToTimeline: vi.fn(() => oldPlacement.promise) });
    const newHost = fakePort({
      synthesize: vi.fn(() => newSynthesis.promise),
      addToTimeline: vi.fn(async (request: { clipId: string }) => ({
        projectId: "new-project", timelineId: "new-timeline", revisionId: "new-revision",
        clipId: request.clipId, trackId: "new-track",
      })),
    }, capabilitiesBody({ modelId: "replacement-host-model" }));
    const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(oldHost) }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));

    type("Original host clip.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Add to timeline" }));
    await waitFor(() => expect(oldHost.addToTimeline).toHaveBeenCalledTimes(1));
    const synthesisForm = document.querySelector("form[aria-describedby]")!;
    expect((screen.getByRole("button", { name: "Synthesize" }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.submit(synthesisForm);
    expect(oldHost.synthesize).toHaveBeenCalledTimes(1);

    view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(newHost) }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();

    type("Replacement host clip.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(newHost.synthesize).toHaveBeenCalledTimes(1));
    const newRequest = newHost.synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest;
    oldPlacement.resolve({ projectId: "old-project", timelineId: "old-timeline", revisionId: "old-revision",
      clipId: "old-clip", trackId: "old-track" });
    await waitFor(() => expect(screen.getByText(/Synthesizing with the local model/u)).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();

    newSynthesis.resolve({ status: 201, body: synthBody({ request: newRequest, lineage: { model: replacementEngine } }) });
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    expect(document.querySelector("[data-timeline-status]")!.textContent)
      .toContain("Requests placement of this exact version as an audio clip");
    expect(document.querySelector("[data-timeline-status]")!.textContent)
      .toContain("host checks current exact-version source-use authority");
    expect(document.querySelector("[data-timeline-status]")!.textContent).not.toContain("old-project");
  });

  it("clears failure and form validation state when the host changes", async () => {
    const oldHost = fakePort({
      synthesize: vi.fn(() => Promise.reject(new DevVoiceHostError("RIGHTS_DECISION_REVOKED", 403, "revoked"))),
      readOutput: vi.fn(() => ok(200, synthBody())),
    });
    const newHost = fakePort({ readOutput: vi.fn(() => ok(200, synthBody())) },
      capabilitiesBody({ modelId: "replacement-host-model" }));
    const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(oldHost) }));
    await waitFor(() => expect(options("Voice")).toEqual(["af_heart", "am_michael"]));
    type("Denied on old host.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="RIGHTS_DECISION_REVOKED"]')).toBeTruthy());

    fireEvent.change(screen.getByLabelText(/Speaking rate/u), { target: { value: "9" } });
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    expect(document.querySelector(".voice-errors")!.textContent).toContain("Speaking rate must be a number");
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });

    view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(newHost) }));
    await waitFor(() => expect(document.querySelector("[data-capabilities-status]")!.textContent)
      .toContain("replacement-host-model"));
    expect(document.querySelector("[data-failure-code]")).toBeNull();
    expect(document.querySelector("[aria-invalid='true']")).toBeNull();
    expect((screen.getByLabelText("Synthesis artifact ID") as HTMLInputElement).value).toBe("");
  });

  it("reuses the same request identifier for an unchanged retry after an unknown outcome", async () => {
    const synthesize = vi.fn()
      .mockImplementationOnce(() => Promise.reject(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "not observed")))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })));
    const port = fakePort({ synthesize });
    await mounted(port);
    type("Retry me.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    expect(synthesize.mock.calls[0]![0].requestId).toBe(synthesize.mock.calls[1]![0].requestId);
    expect(port.replaySynthesis).toHaveBeenCalledWith(synthesize.mock.calls[0]![0]);
    // Changing the text is a different request.
    type("Another sentence.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(3));
    expect(synthesize.mock.calls[2]![0].requestId).not.toBe(synthesize.mock.calls[0]![0].requestId);
  });

  it("keeps a lost stream acknowledgement read-only after an unavailable replay", async () => {
    const streamSynthesize = vi.fn()
      .mockRejectedValueOnce(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "lost acknowledgement"))
      .mockRejectedValueOnce(new DevVoiceHostError("REQUEST_REPLAY_UNAVAILABLE", 404, "no retained request"))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(200, synthBody({ request, replayed: true })));
    const port = fakePort({ streamSynthesize });
    await mounted(port);
    type("Read the same stream.");
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="REQUEST_REPLAY_UNAVAILABLE"]')).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await screen.findByText("Replayed: the same request identifier returned the existing clip.");
    const calls = streamSynthesize.mock.calls;
    expect(calls[0]).toHaveLength(2);
    expect(calls[1]![0]).toEqual(calls[0]![0]);
    expect(calls[2]![0]).toEqual(calls[0]![0]);
    expect(port.replayStreamSynthesis).toHaveBeenCalledTimes(2);
    expect(port.replayStreamSynthesis).toHaveBeenCalledWith(calls[0]![0], expect.any(Function));
  });

  it("does not redispatch when a stream is revoked after delivering audio", async () => {
    const streamSynthesize = vi.fn()
      .mockImplementationOnce((_request: DevVoiceSynthesisRequest, progress: (count: number) => void) => {
        progress(480);
        return Promise.reject(new DevVoiceHostError("RIGHTS_DECISION_REVOKED", 403, "revoked"));
      })
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(200, synthBody({ request, replayed: true })));
    const port = fakePort({ streamSynthesize });
    await mounted(port);
    type("Revoked during delivery.");
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="RIGHTS_DECISION_REVOKED"]')).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Stream synthesis" }));
    await screen.findByText("Replayed: the same request identifier returned the existing clip.");
    expect(streamSynthesize.mock.calls[1]![0]).toEqual(streamSynthesize.mock.calls[0]![0]);
    expect(port.replayStreamSynthesis).toHaveBeenCalledWith(streamSynthesize.mock.calls[0]![0], expect.any(Function));
  });

  it.each([false, true])("never falls back to dispatch when a legacy host lacks read-only replay (stream=%s)", async (streaming) => {
    const synthesize = vi.fn().mockRejectedValue(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "lost"));
    const streamSynthesize = vi.fn().mockRejectedValue(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "lost"));
    await mounted(fakePort({ synthesize, streamSynthesize, replaySynthesis: undefined, replayStreamSynthesis: undefined }));
    type("Do not start another synthesis.");
    const button = () => screen.getByRole("button", { name: streaming ? "Stream synthesis" : "Synthesize" });
    fireEvent.click(button());
    await waitFor(() => expect(document.querySelector('[data-failure-code="OUTCOME_UNKNOWN"]')).toBeTruthy());
    fireEvent.click(button());
    await waitFor(() => expect(document.querySelector('[data-failure-code="SYNTHESIS_REPLAY_NOT_SUPPORTED"]')).toBeTruthy());
    fireEvent.click(button());
    await waitFor(() => expect(document.querySelector('[data-failure-code="SYNTHESIS_REPLAY_NOT_SUPPORTED"]')).toBeTruthy());
    expect(synthesize).toHaveBeenCalledTimes(streaming ? 0 : 1);
    expect(streamSynthesize).toHaveBeenCalledTimes(streaming ? 1 : 0);
  });

  it.each([
    ["OUTCOME_UNKNOWN", 0], ["SPEECH_OUTPUT_REGISTRATION_FAILED", 502], ["REQUEST_IN_PROGRESS", 409],
  ] as const)("retains the request identifier after %s when another input is dispatched", async (code, status) => {
    const synthesize = vi.fn()
      .mockRejectedValueOnce(new DevVoiceHostError(code, status, "not observed"))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })));
    const port = fakePort({ synthesize });
    await mounted(port);

    type("Original uncertain input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    expect(screen.getByRole("alert").textContent).not.toContain("Nothing was registered");
    const originalRequestId = (synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest).requestId;

    type("A different input dispatched in between.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    const differentRequestId = (synthesize.mock.calls[1]![0] as DevVoiceSynthesisRequest).requestId;
    expect(differentRequestId).not.toBe(originalRequestId);

    type("Original uncertain input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(3));
    expect((synthesize.mock.calls[2]![0] as DevVoiceSynthesisRequest).requestId).toBe(originalRequestId);
  });

  it.each(["SPEECH_OUTCOME_UNKNOWN", "REQUEST_OUTCOME_UNKNOWN"])("does not redispatch a durably fenced %s after input changes", async (code) => {
    const synthesize = vi.fn()
      .mockRejectedValueOnce(new DevVoiceHostError(code, 503, "ended"))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })));
    await mounted(fakePort({ synthesize }));
    type("Fenced input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    type("Different input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    type("Fenced input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-tone="unknown"]')).toBeTruthy());
    expect(synthesize).toHaveBeenCalledTimes(2);
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
  });

  it("allocates a fresh identifier when returning to an earlier successful input", async () => {
    const synthesize = vi.fn((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })));
    const port = fakePort({ synthesize });
    await mounted(port);

    type("First successful input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    const firstId = (synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest).requestId;

    type("Second successful input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());

    type("First successful input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(3));
    const returnedId = (synthesize.mock.calls[2]![0] as DevVoiceSynthesisRequest).requestId;
    expect(returnedId).not.toBe(firstId);
  });

  it("blocks duplicate submissions while the text fingerprint digest is pending", async () => {
    const digestPending = deferred<ArrayBuffer>();
    const digest = vi.spyOn(globalThis.crypto.subtle, "digest").mockImplementationOnce(() => digestPending.promise);
    const port = fakePort();
    try {
      await mounted(port);
      const input = "Wait for the text fingerprint.";
      type(input);
      const form = document.querySelector("form[aria-describedby]")!;
      act(() => {
        fireEvent.submit(form);
        fireEvent.submit(form);
      });

      await waitFor(() => expect(digest).toHaveBeenCalledTimes(1));
      expect(port.synthesize).not.toHaveBeenCalled();
      const digestBytes = createHash("sha256").update(input, "utf8").digest();
      digestPending.resolve(new Uint8Array(digestBytes).buffer);
      await waitFor(() => expect(port.synthesize).toHaveBeenCalledTimes(1));
    } finally {
      digest.mockRestore();
    }
  });

  it("reports a fingerprint failure as unavailable before any synthesis request is sent", async () => {
    const digest = vi.spyOn(globalThis.crypto.subtle, "digest")
      .mockRejectedValueOnce(new Error("SHA-256 operation failed"));
    const port = fakePort();
    try {
      await mounted(port);
      type("Cannot verify before dispatch.");
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      await waitFor(() => expect(document.querySelector('[data-failure-code="CONTENT_VERIFICATION_UNAVAILABLE"]'))
        .toBeTruthy());
      const failure = document.querySelector('[data-failure-code="CONTENT_VERIFICATION_UNAVAILABLE"]')!;
      expect(failure.getAttribute("data-failure-tone")).toBe("unavailable");
      expect(failure.textContent).toContain("No synthesis request was sent.");
      expect(port.synthesize).not.toHaveBeenCalled();
    } finally {
      digest.mockRestore();
    }
  });

  it("treats status-zero INVALID_CONFIGURATION as a no-request preflight failure", async () => {
    const synthesize = vi.fn()
      .mockImplementationOnce(() => Promise.reject(new DevVoiceHostError("INVALID_CONFIGURATION", 0, "Bearer token is missing.")))
      .mockImplementation((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request })));
    const port = fakePort({ synthesize });
    await mounted(port);

    type("Preflight rejected input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="INVALID_CONFIGURATION"]')).toBeTruthy());
    const failure = document.querySelector('[data-failure-code="INVALID_CONFIGURATION"]')!;
    expect(failure.getAttribute("data-failure-tone")).toBe("unavailable");
    expect(failure.textContent).toContain("No synthesis request was sent.");
    expect(failure.getAttribute("data-failure-tone")).not.toBe("unknown");
    const rejectedRequestId = (synthesize.mock.calls[0]![0] as DevVoiceSynthesisRequest).requestId;

    type("A different input succeeds.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());

    type("Preflight rejected input.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(synthesize).toHaveBeenCalledTimes(3));
    expect((synthesize.mock.calls[2]![0] as DevVoiceSynthesisRequest).requestId).not.toBe(rejectedRequestId);
  });

  it.each([
    ["LOCALE_NOT_ADMITTED", 422, "denied", /not verified/u],
    ["VOICE_NOT_ADMITTED", 422, "denied", /not part of the verified model/u],
    ["VOICE_CLONING_NOT_SUPPORTED", 422, "unsupported", /not supported/u],
    ["RIGHTS_DECISION_REVOKED", 403, "denied", /revoked/u],
    ["RIGHTS_AUTHORITY_UNAVAILABLE", 422, "unavailable", /No rights and consent authority/u],
  ])("shows %s as a typed refusal and no result", async (code, status, tone, message) => {
    const port = fakePort({ synthesize: vi.fn(() => Promise.reject(new DevVoiceHostError(code, status, code))) });
    await mounted(port);
    type("Refuse me.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector(`[data-failure-code="${code}"]`)).toBeTruthy());
    const alert = document.querySelector(`[data-failure-code="${code}"]`)!;
    expect(alert.getAttribute("role")).toBe("alert");
    expect(alert.getAttribute("data-failure-tone")).toBe(tone);
    expect(alert.textContent).toMatch(message);
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
  });

  it("rejects a malformed or non-audio synthesis response instead of showing a result", async () => {
    const port = fakePort({ synthesize: vi.fn(() => ok(201, { scope: "DEV_ONLY", artifact: {}, lineage: {} })) });
    await mounted(port);
    type("Bad body.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="OUTCOME_UNKNOWN"]')).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
  });

  it.each([
    { requestId: "substituted-request" },
    { voice: "am_michael" },
    { locale: "es" },
    { speakingRate: 1.5 },
    { inputTextSha256: "f".repeat(64) },
    { model: { modelId: "hexgrad/Kokoro-82M", revision: "f3ff357", weightsSha256: "c".repeat(64),
      manifestSha256: "f".repeat(64), licenseSpdx: "Apache-2.0" } },
  ])("holds a mismatched synthesis receipt as unknown and retries the exact request (%j)", async (lineage) => {
    const synthesize = vi.fn()
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(201, synthBody({ request, lineage })))
      .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(200, synthBody({ request, replayed: true })));
    const port = fakePort({ synthesize });
    await mounted(port);
    type("  Café retained verbatim.  ");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector('[data-failure-code="OUTCOME_UNKNOWN"]')).toBeTruthy());
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    expect(synthesize.mock.calls[1]![0]).toEqual(synthesize.mock.calls[0]![0]);
  });

  it.each([[202, false], [200, false], [201, true]] as const)(
    "withholds synthesis audio for HTTP %i with replayed=%s and retries the same request",
    async (status, replayed) => {
      const synthesize = vi.fn()
        .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(status, synthBody({ request, replayed })))
        .mockImplementationOnce((request: DevVoiceSynthesisRequest) => ok(200, synthBody({ request, replayed: true })));
      await mounted(fakePort({ synthesize }));
      type("Keep the same synthesis request.");
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));

      await waitFor(() => expect(document.querySelector('[data-failure-code="OUTCOME_UNKNOWN"]')).toBeTruthy());
      expect(document.querySelector("[data-synthesis-result]")).toBeNull();
      expect(screen.queryByRole("button", { name: /Preview WAV/u })).toBeNull();

      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      await screen.findByText("Replayed: the same request identifier returned the existing clip.");
      expect(synthesize.mock.calls[1]![0]).toEqual(synthesize.mock.calls[0]![0]);
    },
  );

  it("adds the exact synthesized version to the timeline with a stable clip id, and reports a host without a timeline", async () => {
    const addToTimeline = vi.fn(async (request: { clipId: string }) => ({
      projectId: "proj-1", timelineId: "timeline-main", revisionId: "rev-2", clipId: request.clipId, trackId: "audio-voice",
    }));
    const port = fakePort({ addToTimeline });
    await mounted(port);
    type("Timeline me.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Add to timeline" }));
    await waitFor(() => expect(document.querySelector('[data-timeline-status="placed"]')).toBeTruthy());
    expect(addToTimeline).toHaveBeenCalledWith({
      clipId: "voice-voice-req-1", artifactId: "art-1", artifactVersionId: "av1_test_voice", sha256: SHA,
      durationMillis: 2500, sampleRate: 24000,
    });
    expect(document.querySelector("[data-timeline-status]")!.textContent).toContain("proj-1");
    cleanup();
    const noTimeline = fakePort();
    await mounted(noTimeline);
    type("No timeline.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    expect(screen.getByRole("button", { name: "Add to timeline" }).hasAttribute("disabled")).toBe(true);
    expect(document.querySelector("[data-timeline-status]")!.textContent).toContain("no project timeline");
  });

  it("checks the reopened version against a named saved revision without a new placement", async () => {
    const addToTimeline = vi.fn();
    const readTimelinePlacement = vi.fn(async (request: { clipId: string }, projectId: string, revisionId: string) =>
      ({ projectId, revisionId, timelineId: "timeline-main", trackId: "audio-voice", clipId: request.clipId }));
    await mounted(fakePort({ readOutput: vi.fn(() => ok(200, synthBody())), addToTimeline, readTimelinePlacement }));
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });
    fireEvent.submit(screen.getByRole("form", { name: "Reopen a saved synthesis" }));
    fireEvent.click(await screen.findByText("Check a saved timeline placement"));
    fireEvent.change(screen.getByLabelText("Project ID"), { target: { value: "project-1" } });
    fireEvent.change(screen.getByLabelText("Revision ID"), { target: { value: "revision-3" } });
    fireEvent.click(screen.getByRole("button", { name: "Check saved revision" }));
    await waitFor(() => expect(readTimelinePlacement).toHaveBeenCalledWith(expect.objectContaining({
      clipId: "voice-voice-fixed", artifactId: "art-1", artifactVersionId: "av1_test_voice",
    }), "project-1", "revision-3"));
    await waitFor(() => expect(document.querySelector("[data-timeline-status]")?.textContent)
      .toContain("No new edit or permission was requested"));
    expect(addToTimeline).not.toHaveBeenCalled();
  });

  it("announces a missing source version when timeline placement fails", async () => {
    const message = "The exact source version was not found.";
    const addToTimeline = vi.fn(async () => {
      throw new DevVoiceHostError("SOURCE_VERSION_NOT_FOUND", 404, message);
    });
    await mounted(fakePort({ addToTimeline }));
    type("Place the exact source version.");
    fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());

    fireEvent.click(screen.getByRole("button", { name: "Add to timeline" }));
    await waitFor(() => expect(document.querySelector('[data-timeline-status="failed"]')).toBeTruthy());
    const status = document.querySelector('[data-timeline-status="failed"]')!;
    expect(status.getAttribute("role")).toBe("status");
    expect(status.getAttribute("aria-live")).toBe("polite");
    expect(status.textContent).toContain("SOURCE_VERSION_NOT_FOUND");
    expect(status.textContent).toContain(message);
    expect(status.textContent).toContain("No timeline placement was confirmed.");
  });

  it("is operable by keyboard order and exposes named controls, live regions and a labelled region", async () => {
    await mounted(fakePort());
    const region = screen.getByRole("region", { name: "Voice synthesis" });
    for (const name of ["Voice", "Locale", "Text to speak", "Phrase to preview", /Speaking rate/u]) {
      const control = within(region).getByLabelText(name);
      expect(control.getAttribute("id")).toBeTruthy();
      expect((control as HTMLElement).tabIndex).toBeGreaterThanOrEqual(0);
    }
    expect(region.querySelectorAll('[aria-live="polite"]').length).toBeGreaterThanOrEqual(2);
    // Submission works from the keyboard-reachable form (Enter submits a native form).
    expect(screen.getByRole("button", { name: "Synthesize" }).getAttribute("type")).toBe("submit");
    expect(screen.getByRole("button", { name: "Preview selected phrase" }).getAttribute("type")).toBe("button");
    // No control relies on a click handler on a non-interactive element.
    expect(region.querySelectorAll("[onclick]").length).toBe(0);
  });

  it("keeps label and ARIA references unique across concurrent panels", () => {
    const html = renderToStaticMarkup(React.createElement(React.Fragment, null,
      React.createElement(VoiceSynthesisPanel, { voice: asPort(fakePort()) }),
      React.createElement(VoiceSynthesisPanel, { voice: asPort(fakePort()) }),
    ));
    const ids = [...html.matchAll(/\sid="([^"]+)"/gu)].map((match) => match[1]!);
    const uniqueIds = new Set(ids);
    expect(uniqueIds.size).toBe(ids.length);

    const labelTargets = [...html.matchAll(/<label[^>]*\sfor="([^"]+)"/gu)].map((match) => match[1]!);
    expect(labelTargets).toHaveLength(10);
    expect(new Set(labelTargets).size).toBe(labelTargets.length);
    for (const target of labelTargets) expect(uniqueIds.has(target)).toBe(true);

    const ariaTargets = [...html.matchAll(/\saria-(?:labelledby|describedby)="([^"]+)"/gu)]
      .flatMap((match) => match[1]!.split(/\s+/u));
    expect(ariaTargets.length).toBeGreaterThan(0);
    for (const target of ariaTargets) expect(uniqueIds.has(target)).toBe(true);
  });

  it("reopens only the requested opaque voice version", async () => {
    const read = vi.fn(() => ok(200, synthBody()));
    await mounted(fakePort({ readOutput: read }));
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });
    const version = screen.getByLabelText("Artifact version ID (optional)");
    fireEvent.change(version, { target: { value: "invalid version" } });
    const reopen = screen.getByRole("button", { name: "Reopen synthesis" });
    expect((reopen as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(version, { target: { value: "av1_other" } });
    fireEvent.click(reopen);
    await waitFor(() => expect(screen.getByText(/different voice artifact version/u)).toBeTruthy());
    expect(read).toHaveBeenLastCalledWith("art-1", "av1_other");
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    fireEvent.change(version, { target: { value: "av1_test_voice" } });
    fireEvent.click(reopen);
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    expect(read).toHaveBeenLastCalledWith("art-1", "av1_test_voice");
  });

  it("drops a late saved clip across lock and unlock and requires an explicit new read", async () => {
    const first = deferred<DevVoiceHostResponse>();
    const read = vi.fn().mockImplementationOnce(() => first.promise).mockImplementation(() => ok(200, synthBody()));
    const port = asPort(fakePort({ readOutput: read }));
    const panel = (locked: boolean) => React.createElement(VoiceSynthesisPanel, { voice: port, locked });
    const view = render(panel(false));
    await waitFor(() => expect(options("Voice")).toHaveLength(2));
    fireEvent.change(screen.getByLabelText("Synthesis artifact ID"), { target: { value: "art-1" } });
    const reopen = screen.getByRole("button", { name: "Reopen synthesis" });
    fireEvent.click(reopen);
    view.rerender(panel(true));
    view.rerender(panel(false));
    await act(async () => first.resolve({ status: 200, body: synthBody() }));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    expect(read).toHaveBeenCalledTimes(1);
    fireEvent.click(reopen);
    await waitFor(() => expect(document.querySelector("[data-synthesis-result]")).toBeTruthy());
    view.rerender(panel(true));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    view.rerender(panel(false));
    expect(document.querySelector("[data-synthesis-result]")).toBeNull();
    expect(read).toHaveBeenCalledTimes(2);
  });

  it("does not start synthesis if the host locks while fingerprinting the text", async () => {
    const pending = deferred<ArrayBuffer>();
    const digest = vi.spyOn(globalThis.crypto.subtle, "digest").mockImplementationOnce(() => pending.promise);
    const port = fakePort();
    try {
      const view = render(React.createElement(VoiceSynthesisPanel, { voice: asPort(port) }));
      await waitFor(() => expect(options("Voice")).toHaveLength(2));
      type("Wait for permission.");
      fireEvent.click(screen.getByRole("button", { name: "Synthesize" }));
      expect(digest).toHaveBeenCalledTimes(1);
      view.rerender(React.createElement(VoiceSynthesisPanel, { voice: asPort(port), locked: true }));
      await act(async () => pending.resolve(new ArrayBuffer(32)));
      expect(port.synthesize).not.toHaveBeenCalled();
    } finally {
      digest.mockRestore();
    }
  });

  it("locks every control while the host is locked", async () => {
    await mounted(fakePort(), true);
    for (const name of ["Voice", "Locale", "Text to speak", "Phrase to preview"]) expect((screen.getByLabelText(name) as HTMLElement).hasAttribute("disabled")).toBe(true);
    expect((screen.getByLabelText(/Speaking rate/u) as HTMLElement).hasAttribute("disabled")).toBe(true);
    expect(screen.getByRole("button", { name: "Synthesize" }).hasAttribute("disabled")).toBe(true);
    expect(screen.getByRole("button", { name: "Preview selected phrase" }).hasAttribute("disabled")).toBe(true);
  });
});

describe("devVoiceSynthesis parsing", () => {
  it("requires a DEV_ONLY text-to-speech section", () => {
    expect(() => parseVoiceCapabilities({ scope: "DEV_ONLY" })).toThrow(DevVoiceHostError);
    expect(() => parseVoiceCapabilities({ scope: "PROD", textToSpeech: { ready: true } })).toThrow(DevVoiceHostError);
    expect(parseVoiceCapabilities(capabilitiesBody()).voices).toEqual(["af_heart", "am_michael"]);
    expect(parseVoiceCapabilities(capabilitiesBody()).manifestSha256).toBe(SHA);
  });

  it("accepts only a self-consistent LOCAL_TTS_AUDIO view with positive duration", () => {
    expect(parseVoiceSynthesisView({ status: 201, body: synthBody() }).durationMillis).toBe(2500);
    expect(parseVoiceSynthesisView({ status: 201, body: synthBody() }).model).toEqual({
      modelId: "hexgrad/Kokoro-82M", revision: "f3ff357", weightsSha256: "c".repeat(64),
      manifestSha256: SHA, licenseSpdx: "Apache-2.0",
    });
    expect(() => parseVoiceSynthesisView({ status: 201, body: synthBody({ durationMillis: 0 }) })).toThrow(DevVoiceHostError);
    const mismatched = synthBody() as { artifact: { artifactVersionId: string } };
    mismatched.artifact.artifactVersionId = `sha256:${"c".repeat(64)}`;
    expect(() => parseVoiceSynthesisView({ status: 201, body: mismatched })).toThrow(DevVoiceHostError);
  });

  it.each([
    ["non-mono audio", { sampleRate: 24000, channels: 2, bitsPerSample: 16, durationMillis: 2500, voiceCloning: "NOT_SUPPORTED" }],
    ["non-16-bit audio", { sampleRate: 24000, channels: 1, bitsPerSample: 24, durationMillis: 2500, voiceCloning: "NOT_SUPPORTED" }],
    ["a non-contract sample rate", { sampleRate: 16000, channels: 1, bitsPerSample: 16, durationMillis: 2500, voiceCloning: "NOT_SUPPORTED" }],
    ["a cloning-capable output", { sampleRate: 24000, channels: 1, bitsPerSample: 16, durationMillis: 2500, voiceCloning: "SUPPORTED" }],
  ])("rejects %s receipt metadata", (_description, audio) => {
    expect(() => parseVoiceSynthesisView({ status: 201, body: synthBody({ lineage: { audio } }) }))
      .toThrow(DevVoiceHostError);
  });

  it("requires matching response and lineage schema scope", () => {
    const topLevel = synthBody() as { schema: string };
    topLevel.schema = "media.dev.speech-output.v2";
    expect(() => parseVoiceSynthesisView({ status: 201, body: topLevel })).toThrow(DevVoiceHostError);
    expect(() => parseVoiceSynthesisView({ status: 201, body: synthBody({
      lineage: { speechSchema: "media.dev.speech-output.v2" },
    }) })).toThrow(DevVoiceHostError);
    expect(() => parseVoiceSynthesisView({ status: 201, body: synthBody({ lineage: { scope: "PROD" } }) }))
      .toThrow(DevVoiceHostError);
  });

  it("requires valid request and locale lineage on reopened outputs", () => {
    const missingRequestId = synthBody() as { lineage: Record<string, unknown> };
    delete missingRequestId.lineage.requestId;
    expect(() => parseVoiceSynthesisView({ status: 200, body: missingRequestId }, "art-1"))
      .toThrow(DevVoiceHostError);

    expect(() => parseVoiceSynthesisView({ status: 200, body: synthBody({
      lineage: { requestId: "invalid request id" },
    }) }, "art-1")).toThrow(DevVoiceHostError);

    const missingLocale = synthBody() as { lineage: Record<string, unknown> };
    delete missingLocale.lineage.locale;
    expect(() => parseVoiceSynthesisView({ status: 200, body: missingLocale }, "art-1"))
      .toThrow(DevVoiceHostError);
    expect(() => parseVoiceSynthesisView({ status: 200, body: synthBody({
      lineage: { locale: "   " },
    }) }, "art-1")).toThrow(DevVoiceHostError);
  });

  it.each([undefined, 0, -1, 1.5, "100000"])("rejects invalid registered output size %s", (sizeBytes) => {
    const body = synthBody() as { artifact: Record<string, unknown> };
    if (sizeBytes === undefined) delete body.artifact.sizeBytes;
    else body.artifact.sizeBytes = sizeBytes;
    expect(() => parseVoiceSynthesisView({ status: 200, body }, "art-1")).toThrow(DevVoiceHostError);
  });

  it("describes an unobserved outcome as unknown, never as success", () => {
    expect(describeVoiceFailure(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "x")).tone).toBe("unknown");
    expect(describeVoiceFailure(new DevVoiceHostError("HTTP_ERROR", 503, "x")).tone).toBe("unknown");
    expect(describeVoiceFailure(new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "x")).text).toContain("same request identifier");
    const fenced = describeVoiceFailure(new DevVoiceHostError("REQUEST_OUTCOME_UNKNOWN", 503, "x"));
    expect(fenced.tone).toBe("unknown");
    expect(fenced.text).toContain("cannot start synthesis again");
  });
});
