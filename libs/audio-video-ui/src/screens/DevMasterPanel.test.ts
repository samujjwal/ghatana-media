// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { DevMasterPanel } from "./DevMasterPanel";
import {
  DevMasterHostError, blankPlacement, blankStem, describeMasterFailure, parseMasterStatus, parseMasterView, parseStemView, toMasterRequest, toStemRequestSpec,
  type DevMasterHostResponse, type DevMasterPort,
} from "./devMaster";

afterEach(cleanup);

const hex = (c: string): string => c.repeat(64);
const statusBody = (over: { masterReady?: boolean } = {}): unknown => ({
  scope: "DEV_ONLY", stemReady: true, masterReady: over.masterReady ?? true,
  limits: { sampleRateHz: 48000, minStemMs: 50, maxStemMs: 30000, maxPlacements: 32, maxMasterFrames: 2880000 },
  generators: { kinds: ["TONE", "CHORD", "DRUM", "FOLEY"], drums: ["KICK", "SNARE", "HAT"], foley: ["FOOTSTEP", "WHOOSH", "IMPACT"] },
  target: { integratedLufs: { min: -30, max: -9, default: -16 }, truePeakDbtp: { min: -6, max: -0.1, default: -1 } },
});
const artifact = (id: string, c: string, type: string): Record<string, unknown> => ({ artifactId: id, artifactVersionId: `av1-${id}`,
  contentType: type, sizeBytes: 5, sha256: hex(c) });
const stemBody = (): unknown => ({
  schema: "media.dev.stem.v1", scope: "DEV_ONLY", stemId: "stem-1", replayed: false, artifact: artifact("stem-1", "a", "audio/wav"),
  lineage: { generatorSpec: { kind: "TONE", durationMs: 1000, channels: 1 }, generatorSpecSha256: hex("9"), measurement: { samplePeakDbfs: -6.0 } },
});
const masterBody = (replayed = false, startFrame = 4800): unknown => ({
  schema: "media.dev.master.v1", scope: "DEV_ONLY", masterId: "report-1", replayed,
  wav: artifact("wav-1", "b", "audio/wav"), flac: artifact("flac-1", "c", "audio/flac"), reportArtifact: artifact("report-1", "d", "application/json"),
  report: {
    schema: "media.dev.master-report.v1", scope: "DEV_ONLY", resolvedDurationFrames: 48000,
    format: { sampleRate: 48000, channels: 2, bitsPerSample: 16, frames: 48000, durationSeconds: 1.0 }, target: { integratedLufs: -16, truePeakDbtp: -1 },
    measurement: { integratedLufs: -16.01, truePeakDbtp: -2.3, samplePeakDbfs: -2.4, clippedSamples: 0, preLimiterGainDb: 7.5,
      limiter: { maxGainReductionDb: 0, limitedFrames: 0 }, mix: { integratedLufs: -23.5 }, targetMet: true },
    rightsDecision: { uploadedStems: 0, originalProceduralStems: 1 },
    outputs: { wav: { ...artifact("wav-1", "b", "audio/wav"), bytes: 5 }, flac: { ...artifact("flac-1", "c", "audio/flac"), bytes: 5, verification: "decoded by FFmpeg and compared sample for sample with the WAV: identical" } },
    stems: [{ index: 0, artifactId: "stem-1", artifactVersionId: "av1-stem-1", origin: "ORIGINAL_PROCEDURAL_SYNTHESIS", channels: 1, frames: 48000, gainDb: 0, pan: 0, startFrame,
      fadeInFrames: 0, fadeOutFrames: 0 }],
  },
});
const ok = (status: number, body: unknown): Promise<DevMasterHostResponse> => Promise.resolve({ status, body });
type FakePort = { [K in keyof DevMasterPort]-?: ReturnType<typeof vi.fn> };
function fakePort(over: Partial<DevMasterPort> = {}, status: unknown = statusBody()): FakePort {
  return { getStatus: vi.fn(() => ok(200, status)), generateStem: vi.fn(() => ok(201, stemBody())), master: vi.fn(() => ok(201, masterBody())),
    readArtifactContent: undefined, ...over } as unknown as FakePort;
}
const asPort = (port: FakePort): DevMasterPort => port as unknown as DevMasterPort;
const ids = (): (() => string) => { let n = 0; return () => `master-req-${++n}`; };

it("edits the exact selected voice version without automatically submitting a mix", async () => {
  const port = fakePort({ master: vi.fn(async () => { throw new DevMasterHostError("RIGHTS_DENIED", 403, "Processing rights denied."); }) });
  const source = { artifactId: "voice-1", artifactVersionId: "av1-voice-1", contentType: "audio/wav", sizeBytes: 92, sha256: hex("a") };
  render(React.createElement(DevMasterPanel, { masters: asPort(port), initialSource: source, newRequestId: ids() }));
  await waitFor(() => expect(document.querySelector("[data-status-line]")?.textContent).toContain("builds stems"));
  expect((screen.getByLabelText("Stem artifact id") as HTMLInputElement).value).toBe(source.artifactId);
  expect((screen.getByLabelText("Opaque artifact version ID") as HTMLInputElement).value).toBe(source.artifactVersionId);
  expect((screen.getByLabelText("Convert mono 24 kHz PCM to 48 kHz before mixing") as HTMLInputElement).checked).toBe(true);
  expect(port.master).not.toHaveBeenCalled();
  fireEvent.change(screen.getByLabelText("Gain (dB, -60 to 12)"), { target: { value: "-3" } });
  fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
  await waitFor(() => expect(port.master).toHaveBeenCalledWith(expect.objectContaining({
    stems: [expect.objectContaining({ artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
      gainDb: -3, sampleRateConversion: "PCM_24K_TO_48K" })],
  })));
  await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("RIGHTS_DENIED"));
});

it("retains muted stem settings and omits only those stems from an explicit master request", async () => {
  const port = fakePort({ master: vi.fn(async () => { throw new DevMasterHostError("RIGHTS_DENIED", 403, "Processing rights denied."); }) });
  const source = { artifactId: "voice-1", artifactVersionId: "av1-voice-1", contentType: "audio/wav", sizeBytes: 92, sha256: hex("a") };
  render(React.createElement(DevMasterPanel, { masters: asPort(port), initialSource: source, newRequestId: ids() }));
  await waitFor(() => expect(document.querySelector("[data-status-line]")?.textContent).toContain("builds stems"));
  fireEvent.change(screen.getByLabelText("Gain (dB, -60 to 12)"), { target: { value: "-3" } });
  fireEvent.click(screen.getByLabelText("Mute stem 1 in next master"));
  fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
  expect(port.master).not.toHaveBeenCalled();
  expect(screen.getByText("Include at least one stem in the next master.")).toBeTruthy();
  fireEvent.click(screen.getByRole("button", { name: "Add an uploaded stem to the mix" }));
  const second = within(document.querySelector("[data-placement-index='1']") as HTMLElement);
  fireEvent.change(second.getByLabelText("Stem artifact id"), { target: { value: "music-1" } });
  fireEvent.change(second.getByLabelText("Opaque artifact version ID"), { target: { value: "av1-music-1" } });
  expect(port.master).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
  await waitFor(() => expect(port.master).toHaveBeenCalledWith(expect.objectContaining({
    stems: [expect.objectContaining({ artifactId: "music-1", artifactVersionId: "av1-music-1" })],
  })));
  await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("RIGHTS_DENIED"));
  fireEvent.click(screen.getByLabelText("Mute stem 1 in next master"));
  const first = within(document.querySelector("[data-placement-index='0']") as HTMLElement);
  expect((first.getByLabelText("Gain (dB, -60 to 12)") as HTMLInputElement).value).toBe("-3");
  expect(port.master).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
  await waitFor(() => expect(port.master).toHaveBeenLastCalledWith(expect.objectContaining({
    stems: [expect.objectContaining({ artifactId: "voice-1", gainDb: -3 }), expect.objectContaining({ artifactId: "music-1" })],
  })));
});
async function mounted(port: FakePort) {
  render(React.createElement(DevMasterPanel, { masters: asPort(port), newRequestId: ids() }));
  await waitFor(() => expect(document.querySelector("[data-status-line]")!.textContent).toContain("builds stems"));
}

it("reopens the exact requested master without a new mix and withdraws a mismatched result", async () => {
  const port = fakePort({ readMaster: vi.fn(() => ok(200, masterBody(true))) });
  await mounted(port);
  const report = screen.getByLabelText("Master report ID");
  fireEvent.change(report, { target: { value: "report-1" } });
  fireEvent.click(screen.getByRole("button", { name: "Reopen master" }));
  await screen.findByText("Report artifact and version ID");
  expect(port.readMaster).toHaveBeenCalledWith("report-1");
  fireEvent.change(report, { target: { value: "report-2" } });
  fireEvent.click(screen.getByRole("button", { name: "Reopen master" }));
  await waitFor(() => expect(screen.queryByText("Report artifact and version ID")).toBeNull());
  expect(port.readMaster).toHaveBeenLastCalledWith("report-2");
  expect(port.master).not.toHaveBeenCalled();
});

it("withholds playback for a reopened master with inconsistent sample clock or sibling byte lengths", async () => {
  const inconsistent = masterBody(true) as { report: { outputs: { wav: { bytes: number } }; format: { sampleRate: number } } };
  inconsistent.report.format.sampleRate = 44_100;
  expect(() => parseMasterView({ status: 200, body: inconsistent })).toThrow("invalid master");
  inconsistent.report.format.sampleRate = 48_000;
  inconsistent.report.outputs.wav.bytes += 1;

  const readArtifactContent = vi.fn();
  const port = fakePort({ readMaster: vi.fn(() => ok(200, inconsistent)), readArtifactContent });
  await mounted(port);
  fireEvent.change(screen.getByLabelText("Master report ID"), { target: { value: "report-1" } });
  fireEvent.click(screen.getByRole("button", { name: "Reopen master" }));
  await screen.findByText(/The host returned an invalid master/u);
  expect(screen.queryByRole("button", { name: /Load the WAV master/u })).toBeNull();
  expect(readArtifactContent).not.toHaveBeenCalled();
});

it("withholds outputs when the report binds a different WAV version", () => {
  const response = masterBody() as { report: { outputs: { wav: { artifactVersionId: string } } } };
  response.report.outputs.wav.artifactVersionId = "other-version";
  expect(() => parseMasterView({ status: 200, body: response })).toThrow("invalid master");
});

it("requires the selected conversion and its source provenance in the master report", () => {
  const body = masterBody() as { report: { stems: Array<Record<string, unknown>> } };
  const stem = body.report.stems[0]!;
  const expected = toMasterRequest({
    placements: [{ ...blankPlacement("stem-1", "av1-stem-1"), startFrame: "4800", resample24kTo48k: true }],
    durationFrames: "", targetLufs: "-16", truePeakDbtp: "-1",
  }).request;
  expect(() => parseMasterView({ status: 201, body }, expected)).toThrow("reported stem");
  Object.assign(stem, { sampleRateConversion: "PCM_24K_TO_48K", sourceSampleRateHz: 24_000,
    sourcePcmSha256: hex("a"), resampler: "PcmWav/windowed-sinc" });
  expect(parseMasterView({ status: 201, body }, expected).stems[0]?.sampleRateConversion).toBe("PCM_24K_TO_48K");
  stem.sourcePcmSha256 = "bad";
  expect(() => parseMasterView({ status: 201, body }, expected)).toThrow("invalid master");
});

it.each([
  { target: { integratedLufs: -19, truePeakDbtp: -1 }, durationFrames: 48_000 },
  { target: { integratedLufs: -16, truePeakDbtp: -2 }, durationFrames: 48_000 },
  { target: { integratedLufs: -16, truePeakDbtp: -1 }, durationFrames: 96_000 },
])("withholds a mix reported with a different target or explicit sample duration", (profile) => {
  const stems = [{ artifactId: "stem-1", artifactVersionId: "av1-stem-1", gainDb: 0, pan: 0,
    startFrame: 4_800, fadeInFrames: 0, fadeOutFrames: 0 }];
  const response = { status: 201, body: masterBody() };
  expect(parseMasterView(response, { stems, target: { integratedLufs: -16, truePeakDbtp: -1 }, durationFrames: 48_000 }))
    .toMatchObject({ masterId: "report-1", frames: 48_000 });
  expect(() => parseMasterView(response, { stems, ...profile })).toThrow(
    expect.objectContaining({ code: "MASTER_OUTCOME_UNKNOWN" }),
  );
});

describe("master authoring model", () => {
  it("builds the host stem spec and reports a non-number with its JSON path", () => {
    expect(toStemRequestSpec(blankStem())).toEqual({ spec: { kind: "TONE", durationMs: 1000, channels: 1, amplitudeDb: -6, frequencyHz: 440 }, problems: [] });
    expect(toStemRequestSpec({ ...blankStem(), kind: "CHORD", frequenciesHz: "220, x" }).problems).toEqual([{ path: "$.spec.frequenciesHz[1]", message: "Enter a number." }]);
    expect(toStemRequestSpec({ ...blankStem(), kind: "DRUM", seed: "1.5" }).problems[0]).toEqual({ path: "$.spec.seed", message: "Enter a whole number." });
  });

  it("builds the master request and names the offending placement field", () => {
    const placement = { artifactId: "stem-1", artifactVersionId: "v", label: "", gainDb: "-3", pan: "0.5", startFrame: "4800", fadeInFrames: "0", fadeOutFrames: "96" };
    const built = toMasterRequest({ placements: [placement], durationFrames: "", targetLufs: "-16", truePeakDbtp: "-1" });
    expect(built.problems).toEqual([]);
    expect(built.request).toMatchObject({ stems: [{ artifactId: "stem-1", gainDb: -3, pan: 0.5, startFrame: 4800, fadeOutFrames: 96 }], target: { integratedLufs: -16, truePeakDbtp: -1 } });
    expect(built.request).not.toHaveProperty("durationFrames");
    expect(toMasterRequest({ placements: [{ ...placement, startFrame: "soon" }], durationFrames: "", targetLufs: "-16", truePeakDbtp: "-1" }).problems)
      .toEqual([{ path: "$.stems[0].startFrame", message: "Enter a whole number." }]);
  });

  it("parses views strictly and types every host failure", () => {
    expect(parseMasterStatus({ status: 200, body: statusBody() }).maxMasterFrames).toBe(2880000);
    expect(() => parseMasterStatus({ status: 200, body: { scope: "x" } })).toThrow(DevMasterHostError);
    expect(parseStemView({ status: 201, body: stemBody() }).kind).toBe("TONE");
    expect(parseMasterView({ status: 201, body: masterBody() }).measurement.integratedLufs).toBeCloseTo(-16.01);
    const tampered = masterBody() as { wav: { sha256: string } };
    tampered.wav.sha256 = "zz";
    expect(() => parseMasterView({ status: 201, body: tampered })).toThrow(DevMasterHostError);
    expect(describeMasterFailure(new DevMasterHostError("MASTER_PARAMETERS_INVALID", 422, "bad", { path: "$.stems[0].pan" }))).toMatchObject({ tone: "invalid", path: "$.stems[0].pan" });
    expect(describeMasterFailure(new DevMasterHostError("RIGHTS_NOT_ADMITTED", 403, "x", { path: "$.stems[0].artifactId", verdict: "REVOKED" })).text).toContain("REVOKED");
    const abstained = describeMasterFailure(new DevMasterHostError("MASTER_LOUDNESS_TARGET_UNREACHABLE", 422, "x", { reason: "SILENT_INPUT" }));
    expect(abstained.tone).toBe("abstained");
    expect(abstained.text).toContain("silent");
    expect(describeMasterFailure(new DevMasterHostError("X", 0, "no response")).tone).toBe("unknown");
  });
});

describe("DevMasterPanel", () => {
  it("reads limits from the host and fails closed when mastering is unavailable", async () => {
    await mounted(fakePort());
    expect(document.querySelector("[data-status-line]")!.textContent).toContain("50 to 30000 ms");
    cleanup();
    render(React.createElement(DevMasterPanel, { masters: asPort(fakePort({}, statusBody({ masterReady: false }))) }));
    await waitFor(() => expect(document.querySelector("[data-status-line]")!.textContent).toContain("Mastering is not available"));
    expect(screen.getByRole("button", { name: "Mix and master" }).hasAttribute("disabled")).toBe(true);
  });

  it("builds a stem, adds it to the mix, masters and shows the measured loudness report with focus on the result", async () => {
    const port = fakePort();
    await mounted(port);
    fireEvent.click(screen.getByRole("button", { name: "Build stem" }));
    await waitFor(() => expect(document.querySelector("[data-stem-table]")).toBeTruthy());
    expect((port.generateStem.mock.calls[0]![0] as { requestId: string }).requestId).toBe("master-req-1");
    fireEvent.click(screen.getByRole("button", { name: "Add TONE stem-1 to the mix" }));
    fireEvent.change(screen.getByLabelText("Start (samples at 48 kHz)"), { target: { value: "4800" } });
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(document.querySelector("[data-master-result]")).toBeTruthy());
    const sent = port.master.mock.calls[0]![0] as { requestId: string; stems: { startFrame: number }[]; target: unknown };
    expect(sent.requestId).toBe("master-req-2");
    expect(sent.stems[0]!.startFrame).toBe(4800);
    expect(sent.target).toEqual({ integratedLufs: -16, truePeakDbtp: -1 });
    expect(document.querySelector("[data-measure='integrated-lufs']")!.textContent).toBe("-16.01 LUFS");
    expect(document.querySelector("[data-measure='true-peak']")!.textContent).toBe("-2.30 dBTP");
    expect(document.querySelector("[data-measure='clipped']")!.textContent).toBe("0");
    expect(document.querySelector("[data-target-met]")!.textContent).toContain("target and the ceiling are met");
    expect(document.querySelectorAll("[data-lineage-table] tbody tr")).toHaveLength(1);
    expect(document.activeElement).toBe(screen.getByRole("heading", { name: "Master result" }));
    // the same request again reuses the identifier; a changed target gets a fresh one
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(port.master).toHaveBeenCalledTimes(2));
    expect((port.master.mock.calls[1]![0] as { requestId: string }).requestId).toBe("master-req-2");
    fireEvent.change(screen.getByLabelText("Integrated loudness target (LUFS, -30 to -9)"), { target: { value: "-18" } });
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(port.master).toHaveBeenCalledTimes(3));
    expect((port.master.mock.calls[2]![0] as { requestId: string }).requestId).toBe("master-req-3");
  });

  it("shows a typed refusal with its path, moves focus to the field and keeps the outcome-unknown retry identifier", async () => {
    const port = fakePort({ master: vi.fn()
      .mockRejectedValueOnce(new DevMasterHostError("MASTER_PARAMETERS_INVALID", 422, "pan must be within [-1.0, 1.0]", { path: "$.stems[0].pan" }))
      .mockRejectedValueOnce(new DevMasterHostError("OUTCOME_UNKNOWN", 0, "no response"))
      .mockImplementation(() => ok(201, masterBody(false, 0))) });
    await mounted(port);
    fireEvent.click(screen.getByRole("button", { name: "Build stem" }));
    await waitFor(() => expect(document.querySelector("[data-stem-table]")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Add TONE stem-1 to the mix" }));
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    const failure = await waitFor(() => { const node = document.querySelector("[data-failure-code]"); expect(node).toBeTruthy(); return node!; });
    expect(failure.getAttribute("data-failure-path")).toBe("$.stems[0].pan");
    await waitFor(() => expect(document.activeElement).toBe(screen.getByLabelText("Pan (-1 left to 1 right)")));
    expect(document.querySelector("[data-master-result]")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(document.querySelector("[data-failure-tone='unknown']")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(document.querySelector("[data-master-result]")).toBeTruthy());
    const ids = port.master.mock.calls.map((call) => (call[0] as { requestId: string }).requestId);
    expect(ids).toEqual(["master-req-2", "master-req-2", "master-req-2"]);
  });

  it("withholds the master when the returned stem version differs", async () => {
    const body = masterBody(false, 0) as { report: { stems: { artifactVersionId: string }[] } };
    body.report.stems[0]!.artifactVersionId = "av1-unrelated-stem";
    const port = fakePort({ master: vi.fn(() => ok(201, body)), readArtifactContent: vi.fn() });
    await mounted(port);
    fireEvent.click(screen.getByRole("button", { name: "Build stem" }));
    await waitFor(() => expect(document.querySelector("[data-stem-table]")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "Add TONE stem-1 to the mix" }));
    fireEvent.click(screen.getByRole("button", { name: "Mix and master" }));
    await waitFor(() => expect(document.querySelector("[data-failure-code='MASTER_OUTCOME_UNKNOWN']")).toBeTruthy());
    expect(document.querySelector("[data-master-result]")).toBeNull();
    expect(port.readArtifactContent).not.toHaveBeenCalled();
  });

  it("refuses a non-number locally with its path and sends nothing", async () => {
    const port = fakePort();
    await mounted(port);
    fireEvent.change(screen.getByLabelText("Duration (milliseconds)"), { target: { value: "long" } });
    fireEvent.click(screen.getByRole("button", { name: "Build stem" }));
    expect(document.querySelector("[data-problems]") ?? document.querySelector("[role=alert]")).toBeTruthy();
    expect(port.generateStem).not.toHaveBeenCalled();
  });
});
