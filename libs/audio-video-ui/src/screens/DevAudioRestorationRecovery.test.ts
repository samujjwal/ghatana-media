// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { DevAudioRestorationPanel } from "./DevAudioRestorationPanel";
import { DevAudioHostError, type DevAudioCompareRequest, type DevAudioHostResponse, type DevAudioRestorationPort } from "./devAudioRestoration";

afterEach(() => {
  cleanup();
  window.sessionStorage.removeItem("media.dev.audio-restoration.request-attempts.v1");
  vi.unstubAllGlobals();
});

const SOURCE_VERSION = "av1_source_asset_01";
const RESTORED_VERSION = "av1_restored_asset_01";
const sha = (value: string): string => value.repeat(64);
const source = { artifactId: "src-1", artifactVersionId: SOURCE_VERSION, sha256: sha("a") };
const restored = { artifactId: "out-1", artifactVersionId: RESTORED_VERSION, sha256: sha("b") };
const nextRestored = { artifactId: "out-2", artifactVersionId: "av2_registered_restore_02", sha256: sha("d") };

const statusBody = {
  scope: "DEV_ONLY",
  engine: { configured: true, ready: true, name: "ffmpeg", version: "ffmpeg 7" },
  transcriptDiff: { ready: false },
  limits: { maxSourceBytes: 8_388_608, deadlineSeconds: 60 },
};
const restorationBody = {
  schema: "media.dev.audio-restoration.v1", kind: "RESTORATION", scope: "DEV_ONLY", outputId: "out-1", replayed: false,
  artifact: { ...restored, contentType: "audio/wav", sizeBytes: 4 },
  lineage: { kind: "LOCAL_AUDIO_RESTORED", source, filterGraph: "adeclip=threshold=10", engine: { version: "ffmpeg 7" } },
};
const nextRestorationBody = {
  ...restorationBody,
  outputId: "out-2",
  artifact: { ...restorationBody.artifact, ...nextRestored },
};
const side = {
  clippedSamples: 0, peakAbs: 1000, rmsDbfs: -27,
  noiseFloor: { rmsDbfs: -40, spectralFlatness: 0.7, frames: 40 },
  snrDb: null, segmentalSnrDb: null,
};
const comparisonBody = {
  schema: "media.dev.audio-comparison.v1", kind: "COMPARISON", scope: "DEV_ONLY", outputId: "cmp-1", replayed: false,
  artifact: { artifactId: "cmp-1", artifactVersionId: "cmp-version-1", contentType: "application/json", sizeBytes: 12, sha256: sha("b") },
  lineage: { source, restored },
  report: {
    source, restored,
    metrics: {
      source: { ...side, clippedSamples: 346, noiseFloor: { rmsDbfs: -38, spectralFlatness: 0.675, frames: 45 } },
      restored: { ...side, noiseFloor: { rmsDbfs: -42.18, spectralFlatness: 0.841, frames: 45 } },
      delta: { snrDb: null, segmentalSnrDb: null, clippedSamples: -346, noiseFloorDbfs: -4.18, noiseFloorSpectralFlatness: 0.166 },
    },
    verdict: { overall: "NOT_MEASURED_AGAINST_REFERENCE", snr: "NOT_MEASURED", segmentalSnr: "NOT_MEASURED", clipping: "REDUCED", noiseFloorLevel: "LOWER" },
    transcript: { status: "NOT_REQUESTED" },
  },
};
const comparisonBodyFor = (restoredRef: typeof restored, outputId: string) => ({
  ...comparisonBody,
  outputId,
  artifact: { ...comparisonBody.artifact, artifactId: outputId, artifactVersionId: `${outputId}-version` },
  lineage: { ...comparisonBody.lineage, restored: restoredRef },
  report: { ...comparisonBody.report, restored: restoredRef },
});
const ok = (status: number, body: unknown): Promise<DevAudioHostResponse> => Promise.resolve({ status, body });

function port(overrides: Partial<DevAudioRestorationPort> = {}): DevAudioRestorationPort {
  return {
    getStatus: vi.fn(() => ok(200, statusBody)),
    restore: vi.fn(() => ok(201, restorationBody)),
    compare: vi.fn(() => ok(201, comparisonBody)),
    ...overrides,
  } as DevAudioRestorationPort;
}

async function showSuccessfulRun(audio: DevAudioRestorationPort, digest?: (bytes: Uint8Array) => Promise<string>): Promise<void> {
  let requestId = 0;
  render(React.createElement(DevAudioRestorationPanel, { audio, newRequestId: () => `recovery-${++requestId}`, ...(digest ? { digest } : {}) }));
  await waitFor(() => expect(document.querySelector("[data-audio-engine-status]")?.textContent).toContain("ready"));
  fireEvent.change(screen.getByLabelText("Source artifact id"), { target: { value: source.artifactId } });
  fireEvent.change(screen.getByLabelText("Source opaque version ID"), { target: { value: source.artifactVersionId } });
  fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
  await waitFor(() => expect(document.querySelector("[data-audio-measurement]")).toBeTruthy());
}

const failures = [
  ["unauthenticated", () => new DevAudioHostError("UNAUTHENTICATED", 401, "session expired"), false],
  ["rights denied", () => new DevAudioHostError("RIGHTS_DECISION_REVOKED", 403, "revoked"), false],
  ["artifact forbidden", () => new DevAudioHostError("ARTIFACT_PERMISSION_REQUIRED", 403, "forbidden"), false],
  ["unknown", () => new DevAudioHostError("AUDIO_RESTORATION_OUTCOME_UNKNOWN", 503, "unknown"), true],
  ["thrown", () => new Error("transport failed"), true],
] as const;

describe("DevAudioRestorationPanel recovery", () => {
  it.each(failures)("handles the previous comparison when a restore retry is %s", async (_label, makeError, retainPrevious) => {
    const restore = vi.fn()
      .mockImplementationOnce(() => ok(201, restorationBody))
      .mockImplementationOnce(() => { throw makeError(); });
    const audio = port({ restore });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Remove mains hum"), { target: { value: "50" } });
    fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
    await waitFor(() => expect(document.querySelector("[data-failure-code]")).toBeTruthy());

    if (retainPrevious) {
      expect(document.querySelector("[data-restored-version]")?.textContent).toBe(RESTORED_VERSION);
      expect(document.querySelector("[data-audio-measurement]")).toBeTruthy();
      expect(document.querySelector("[data-audio-progress]")?.textContent).toContain("previous restoration and comparison remain available");
    } else {
      expect(document.querySelector("[data-audio-result]")).toBeNull();
      expect(document.querySelector("[data-audio-progress]")?.textContent).toContain("No source-derived result is shown");
    }
  });

  it.each(failures)("handles the previous comparison when reopen is %s", async (_label, makeError, retainPrevious) => {
    const readOutput = vi.fn(() => { throw makeError(); });
    const audio = port({ readOutput });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Comparison artifact ID"), { target: { value: "cmp-previous" } });
    fireEvent.click(screen.getByRole("button", { name: "Reopen comparison" }));
    await waitFor(() => expect(document.querySelector("[data-failure-code]")).toBeTruthy());

    if (retainPrevious) {
      expect(document.querySelector("[data-restored-version]")?.textContent).toBe(RESTORED_VERSION);
      expect(document.querySelector("[data-audio-measurement]")).toBeTruthy();
      expect(document.querySelector("[data-audio-progress]")?.textContent).toContain("previous restoration and comparison remain available");
    } else {
      expect(document.querySelector("[data-audio-result]")).toBeNull();
      expect(document.querySelector("[data-audio-progress]")?.textContent).toContain("No source-derived result is shown");
    }
  });

  it("clears source-derived results when reopening an explicitly missing comparison", async () => {
    const readOutput = vi.fn(() => Promise.reject(
      new DevAudioHostError("AUDIO_OUTPUT_NOT_FOUND", 404, "not found"),
    ));
    const audio = port({ readOutput });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Comparison artifact ID"), { target: { value: "missing-comparison" } });
    fireEvent.click(screen.getByRole("button", { name: "Reopen comparison" }));
    await waitFor(() => expect(document.querySelector("[data-failure-code='AUDIO_OUTPUT_NOT_FOUND']")).toBeTruthy());

    expect(document.querySelector("[data-audio-result]")).toBeNull();
    expect(document.querySelector("[data-comparison-pending]")).toBeNull();
    expect(document.querySelector("[data-restored-version]")).toBeNull();
  });

  it("keeps the prior comparison beside a confirmed pending restoration and retries the same comparison request", async () => {
    let objectUrl = 0;
    vi.stubGlobal("URL", Object.assign(URL, {
      createObjectURL: vi.fn(() => `blob:recovery-${++objectUrl}`),
      revokeObjectURL: vi.fn(),
    }));
    const bytesByVersion: Record<string, Uint8Array> = {
      [SOURCE_VERSION]: new Uint8Array([1, 0, 0, 0]),
      [RESTORED_VERSION]: new Uint8Array([2, 0, 0, 0]),
      [nextRestored.artifactVersionId]: new Uint8Array([4, 0, 0, 0]),
    };
    const readArtifactContent = vi.fn(async ({ artifactVersionId }: { artifactVersionId: string }) => ({
      status: 200, contentType: "audio/wav", bytes: bytesByVersion[artifactVersionId]!,
    }));
    const digest = async (bytes: Uint8Array): Promise<string> => bytes[0] === 1 ? source.sha256
      : bytes[0] === 2 ? restored.sha256 : nextRestored.sha256;
    const restore = vi.fn()
      .mockImplementationOnce(() => ok(201, restorationBody))
      .mockImplementationOnce(() => ok(201, nextRestorationBody));
    const compare = vi.fn((_request: DevAudioCompareRequest) => ok(201, comparisonBody))
      .mockImplementationOnce(() => ok(201, comparisonBody))
      .mockImplementationOnce(() => Promise.reject(new DevAudioHostError("AUDIO_RESTORATION_OUTCOME_UNKNOWN", 503, "unknown")))
      .mockImplementationOnce(() => ok(201, comparisonBodyFor(nextRestored, "cmp-2")));
    const audio = port({ restore, compare, readArtifactContent });
    await showSuccessfulRun(audio, digest);

    fireEvent.change(screen.getByLabelText("Remove mains hum"), { target: { value: "50" } });
    fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
    await waitFor(() => expect(document.querySelector("[data-comparison-pending]")).toBeTruthy());

    expect(document.querySelector("[data-restored-version]")?.textContent).toBe(RESTORED_VERSION);
    expect(document.querySelector("[data-audio-result]")?.textContent).toContain("cmp-1");
    expect(document.querySelector("[data-pending-restored-id]")?.textContent).toBe("out-2");
    expect(document.querySelector("[data-pending-restored-version]")?.textContent).toBe("av2_registered_restore_02");
    expect(document.querySelector("[data-audio-progress]")?.textContent).toContain("previous comparison remains available");

    const players = Array.from(document.querySelectorAll<HTMLElement>("[data-audio-ab]"));
    expect(players).toHaveLength(2);
    for (const player of players) {
      const loadButton = player.querySelector<HTMLButtonElement>("button");
      expect(loadButton?.textContent).toContain("Load both clips");
      fireEvent.click(loadButton!);
    }
    await waitFor(() => expect(players.filter((player) => player.querySelector("audio"))).toHaveLength(2));
    const pendingPlayer = document.querySelector<HTMLElement>("[data-comparison-pending] [data-audio-ab]")!;
    expect(pendingPlayer.querySelector("[data-ab-status]")?.textContent).toContain(source.sha256);
    expect(pendingPlayer.querySelector("[data-ab-status]")?.textContent).toContain(nextRestored.sha256);
    expect(readArtifactContent).toHaveBeenCalledWith(expect.objectContaining({
      artifactId: source.artifactId, artifactVersionId: SOURCE_VERSION, sha256: source.sha256, maxBytes: expect.any(Number),
    }));
    expect(readArtifactContent).toHaveBeenCalledWith(expect.objectContaining({
      artifactId: nextRestored.artifactId, artifactVersionId: nextRestored.artifactVersionId,
      sha256: nextRestored.sha256, maxBytes: expect.any(Number),
    }));

    const ids = Array.from(document.querySelectorAll<HTMLElement>("[id]"), (element) => element.id);
    expect(new Set(ids).size).toBe(ids.length);
    const labels = Array.from(document.querySelectorAll<HTMLLabelElement>("label[for]"));
    expect(labels.every((label) => document.getElementById(label.htmlFor) !== null)).toBe(true);
    const radioNames = Array.from(document.querySelectorAll<HTMLInputElement>("[data-audio-ab] input[type=radio]"), (input) => input.name);
    expect(new Set(radioNames).size).toBe(2);

    const originalCompareRequest = compare.mock.calls[1]![0];
    expect(originalCompareRequest.requestId).toBe("recovery-4");
    expect(originalCompareRequest.restored).toEqual({ artifactId: "out-2", artifactVersionId: "av2_registered_restore_02" });
    fireEvent.click(screen.getByRole("button", { name: "Retry comparison" }));
    await waitFor(() => expect(compare).toHaveBeenCalledTimes(3));
    expect(compare.mock.calls[2]![0]).toEqual(originalCompareRequest);
    await waitFor(() => expect(document.querySelector("[data-audio-result] [data-restored-version]")?.textContent)
      .toBe("av2_registered_restore_02"));
    expect(document.querySelector("[data-comparison-pending]")).toBeNull();
    expect(document.querySelector("[data-audio-result]")?.textContent).toContain("cmp-2");
  });

  it("uses a new comparison request when the restored artifact changes but its version ID is reused", async () => {
    const sameVersionOtherArtifact = { ...restored, artifactId: "out-2", sha256: sha("d") };
    const otherRestorationBody = {
      ...restorationBody,
      outputId: sameVersionOtherArtifact.artifactId,
      artifact: { ...restorationBody.artifact, ...sameVersionOtherArtifact },
    };
    const restore = vi.fn()
      .mockImplementationOnce(() => ok(201, restorationBody))
      .mockImplementationOnce(() => ok(201, otherRestorationBody));
    const compare = vi.fn()
      .mockImplementationOnce(() => ok(201, comparisonBodyFor(restored, "cmp-1")))
      .mockImplementationOnce(() => ok(201, comparisonBodyFor(sameVersionOtherArtifact, "cmp-2")));
    const audio = port({ restore, compare });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Remove mains hum"), { target: { value: "50" } });
    fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
    await waitFor(() => expect(document.querySelector("[data-audio-result]")?.textContent).toContain("cmp-2"));

    const first = compare.mock.calls[0]![0];
    const second = compare.mock.calls[1]![0];
    expect(first.restored).toEqual({ artifactId: restored.artifactId, artifactVersionId: RESTORED_VERSION });
    expect(second.restored).toEqual({ artifactId: sameVersionOtherArtifact.artifactId, artifactVersionId: RESTORED_VERSION });
    expect(second.requestId).not.toBe(first.requestId);
  });

  it.each([
    ["401", () => new DevAudioHostError("UNAUTHENTICATED", 401, "session expired")],
    ["403", () => new DevAudioHostError("FORBIDDEN", 403, "current access denied")],
  ] as const)("clears old and pending source details when comparison returns %s", async (_status, makeError) => {
    const restore = vi.fn()
      .mockImplementationOnce(() => ok(201, restorationBody))
      .mockImplementationOnce(() => ok(201, nextRestorationBody));
    const compare = vi.fn((_request: DevAudioCompareRequest) => ok(201, comparisonBody))
      .mockImplementationOnce(() => ok(201, comparisonBody))
      .mockImplementationOnce(() => Promise.reject(makeError()));
    const audio = port({ restore, compare });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Remove mains hum"), { target: { value: "50" } });
    fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
    await waitFor(() => expect(document.querySelector("[data-failure-code]")).toBeTruthy());

    expect(document.querySelector("[data-audio-result]")).toBeNull();
    expect(document.querySelector("[data-comparison-pending]")).toBeNull();
    expect(document.querySelector("[data-restored-version]")).toBeNull();
    expect(document.querySelector("[data-failure-code]")?.textContent).toContain(_status === "401" ? "UNAUTHENTICATED" : "FORBIDDEN");
  });

  it("clears a pending comparison when a saved comparison is reopened successfully", async () => {
    const restore = vi.fn()
      .mockImplementationOnce(() => ok(201, restorationBody))
      .mockImplementationOnce(() => ok(201, nextRestorationBody));
    const compare = vi.fn((_request: DevAudioCompareRequest) => ok(201, comparisonBody))
      .mockImplementationOnce(() => ok(201, comparisonBody))
      .mockImplementationOnce(() => Promise.reject(new DevAudioHostError("AUDIO_RESTORATION_OUTCOME_UNKNOWN", 503, "unknown")));
    const readOutput = vi.fn((id: string) => ok(200, id === "cmp-1" ? comparisonBody : restorationBody));
    const audio = port({ restore, compare, readOutput });
    await showSuccessfulRun(audio);

    fireEvent.change(screen.getByLabelText("Remove mains hum"), { target: { value: "50" } });
    fireEvent.click(screen.getByRole("button", { name: "Restore and measure" }));
    await waitFor(() => expect(document.querySelector("[data-comparison-pending]")).toBeTruthy());

    fireEvent.change(screen.getByLabelText("Comparison artifact ID"), { target: { value: "cmp-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Reopen comparison" }));
    await waitFor(() => expect(document.querySelector("[data-comparison-pending]")).toBeNull());
    expect(document.querySelector("[data-audio-result] [data-restored-version]")?.textContent).toBe(RESTORED_VERSION);
    expect(readOutput.mock.calls).toEqual([["cmp-1"], ["out-1"]]);
  });
});
