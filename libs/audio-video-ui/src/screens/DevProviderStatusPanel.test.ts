// @vitest-environment jsdom
import React from "react";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { DevProviderStatusPanel } from "./DevProviderStatusPanel";
import {
  DevProviderCatalogHostError, describeDevProviderFailure, describeDevProviderReason, diffDevProviderStates,
  parseDevProviderCatalog, parseDevProviderEntry, shortDigest, type DevProviderCatalogPort,
} from "./devProviderCatalog";

afterEach(() => { cleanup(); vi.useRealTimers(); });

let observedAt: string;
beforeEach(() => { observedAt = new Date().toISOString(); });

const row = (over: Record<string, unknown> = {}): Record<string, unknown> => ({
  providerId: "whisper", kind: "SPEECH_TO_TEXT", state: "READY", reason: "VERIFIED_AND_PROBED",
  modelId: "openai/whisper-large-v3-turbo", revision: "5359861c739e955e79d9a303bcbc70fb988958b1",
  license: { spdx: "MIT", noticeRequired: true, notice: "Whisper weights (c) OpenAI, MIT." },
  digests: { weightsSha256: "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69" },
  verifiedLanguages: ["en"], voices: [],
  device: { kind: "UNREPORTED", reported: false, name: "" },
  productionEligible: false, fallback: "NONE", lastCheckedAt: observedAt, probeMillis: 12, ...over,
});
const catalog = (providers: unknown[] = [row()]): unknown => ({
  schema: "media.dev.provider-catalog.v1", scope: "DEV_ONLY", checkedAt: observedAt, cacheTtlSeconds: 5,
  productionEligible: false, fallbackPolicy: "NONE: Media never substitutes a different model", providers,
});
const port = (get: DevProviderCatalogPort["get"]): DevProviderCatalogPort => ({ get });

describe("parseDevProviderCatalog", () => {
  it("accepts only coherent runtime readiness and defaults older hosts to unknown", () => {
    expect(parseDevProviderCatalog(catalog()).hostReadiness).toEqual({ state: "UNAVAILABLE" });
    const hostReadiness = { state: "OBSERVED", startupReady: true, coreExecutionReady: true, fullProductReady: false };
    expect(parseDevProviderCatalog({ ...(catalog() as object), hostReadiness }).hostReadiness).toEqual(hostReadiness);
    expect(() => parseDevProviderCatalog({ ...(catalog() as object),
      hostReadiness: { ...hostReadiness, coreExecutionReady: false } })).toThrow(/host readiness/u);
    expect(() => parseDevProviderCatalog({ ...(catalog() as object),
      hostReadiness: { state: "OBSERVED" } })).toThrow(/host readiness/u);
  });
  it("validates host provider selection separately from DEV probes", () => {
    const provider = { providerId: "local-whisper", ready: true, usable: true,
      productionEligible: false, boundary: "LOCAL", capabilities: ["SPEECH_TO_TEXT"] };
    const host = { state: "OBSERVED", startupReady: true, coreExecutionReady: true, fullProductReady: false };
    const parse = (providers: unknown[]) => parseDevProviderCatalog({ ...(catalog() as object),
      hostReadiness: { ...host, processingProviders: { state: "OBSERVED", providers } } });
    expect(parse([provider]).hostReadiness).toMatchObject({ processingProviders: { state: "OBSERVED", providers: [provider] } });
    expect(parse([]).hostReadiness).toMatchObject({ processingProviders: { state: "OBSERVED", providers: [] } });
    expect(() => parse([provider, provider])).toThrow(/host processing provider/u);
    expect(() => parse([{ ...provider, ready: false }])).toThrow(/host processing provider/u);
    expect(() => parse([{ ...provider, capabilities: ["OBJECT_DETECTION"] }])).toThrow(/host processing provider/u);
    expect(() => parse([{ ...provider, providerId: "private/path" }])).toThrow(/host processing provider/u);
  });
  it("requires exact unexpired language evidence for a qualified speech observation", () => {
    const until = new Date(Date.parse(observedAt) + 30_000).toISOString();
    const qualified = row({ verifiedLanguages: ["en-US", "ne"], runtime: {
      qualityQualification: "QUALIFIED", qualifiedLanguageTags: ["en-US"],
      autoLanguageQualified: false, qualityQualificationValidUntil: until,
    } });
    expect(parseDevProviderCatalog(catalog([qualified])).providers[0]).toMatchObject({
      qualifiedLanguageTags: ["en-US"], autoLanguageQualified: false, qualityQualificationValidUntil: until,
    });
    expect(() => parseDevProviderEntry(row({ runtime: { qualityQualification: "QUALIFIED" } }))).toThrow(/qualification/u);
    expect(() => parseDevProviderEntry(row({ runtime: {
      qualityQualification: "QUALIFIED", qualifiedLanguageTags: ["ne"], qualityQualificationValidUntil: until,
    } }))).toThrow(/qualification/u);
    expect(() => parseDevProviderCatalog(catalog([row({ runtime: {
      qualityQualification: "QUALIFIED", qualifiedLanguageTags: ["en"],
      qualityQualificationValidUntil: observedAt,
    } })]))).toThrow(/expired/u);
  });

  it("keeps production eligibility false and retains the outage diagnosis despite an inconsistent DEV flag", () => {
    const view = parseDevProviderCatalog(catalog([row(), row({ providerId: "kokoro", state: "UNAVAILABLE", reason: "WORKER_NOT_RUNNING", productionEligible: true })]));
    expect(view.providers.map((p) => p.state)).toEqual(["READY", "UNAVAILABLE"]);
    expect(view.providers[1]!.productionEligible).toBe(false);
    expect(view.providers[1]).toMatchObject({ state: "UNAVAILABLE", reason: "WORKER_NOT_RUNNING" });
    expect(view.providers[0]!.licenseSpdx).toBe("MIT");
    expect(view.providers[0]!.deviceReported).toBe(false);
  });

  it("refuses an unknown state, a wrong schema, duplicates and oversize fields instead of guessing READY", () => {
    expect(() => parseDevProviderEntry(row({ state: "HEALTHY" }))).toThrow(/state/u);
    expect(() => parseDevProviderEntry(row({ state: "ready" }))).toThrow();
    expect(() => parseDevProviderCatalog({ ...(catalog() as object), schema: "other" })).toThrow(/DEV_ONLY/u);
    expect(() => parseDevProviderCatalog({ ...(catalog() as object), scope: "PRODUCTION" })).toThrow();
    expect(() => parseDevProviderCatalog(catalog([row(), row()]))).toThrow(/duplicate/u);
    expect(() => parseDevProviderEntry(row({ reason: "x".repeat(500) }))).toThrow();
    expect(() => parseDevProviderCatalog(null)).toThrow();
  });

  it("diffs states between views and ignores new providers", () => {
    const a = parseDevProviderCatalog(catalog([row(), row({ providerId: "kokoro" })]));
    const b = parseDevProviderCatalog(catalog([row({ state: "WITHDRAWN" }), row({ providerId: "kokoro" }), row({ providerId: "qwen" })]));
    expect(diffDevProviderStates(a, b)).toEqual([{ providerId: "whisper", from: "READY", to: "WITHDRAWN" }]);
    expect(diffDevProviderStates(null, b)).toEqual([]);
  });

  it("explains known reasons and tolerates unknown ones", () => {
    expect(describeDevProviderReason("SIDECAR_UNREACHABLE")).toMatch(/port is closed/u);
    expect(describeDevProviderReason("BROKER_PREFLIGHT_ONLY")).toMatch(/did not observe worker execution/u);
    expect(describeDevProviderReason("SIDECAR_MODEL_IDENTITY_MISMATCH")).toMatch(/different model identity/u);
    expect(describeDevProviderReason("SOMETHING_NEW")).toBe("See the reason code.");
    expect(shortDigest("a".repeat(64))).toBe(`${"a".repeat(12)}…`);
    expect(describeDevProviderFailure(new DevProviderCatalogHostError("INVALID_RESPONSE", 200, "x")).text).toMatch(/nothing is shown as ready/u);
  });

  it("reads the bounded configured detection target without inferring qualification", () => {
    const detector = row({ providerId: "grounding-dino", kind: "OBJECT_DETECTION", state: "DEGRADED",
      reason: "BROKER_PREFLIGHT_ONLY", runtime: { targetClass: "dog", qualityQualification: "NOT_QUALIFIED" } });
    expect(parseDevProviderEntry(detector)).toMatchObject({ targetClass: "dog", qualityQualification: "NOT_QUALIFIED",
      productionEligible: false });
    expect(parseDevProviderEntry(row()).targetClass).toBeNull();
    expect(() => parseDevProviderEntry(row({ runtime: { targetClass: "x".repeat(65) } }))).toThrow(/targetClass/u);
    expect(() => parseDevProviderEntry(row({ runtime: { targetClass: 42 } }))).toThrow(/targetClass/u);
  });

  it("keeps artifact admission, quality and model load separate from runtime readiness", () => {
    const observed = parseDevProviderEntry(row({ runtime: {
      artifactAdmission: "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY",
      qualityQualification: "NOT_QUALIFIED", modelLoaded: false,
    } }));
    expect(observed).toMatchObject({ state: "READY", qualityQualification: "NOT_QUALIFIED", modelLoaded: false,
      artifactAdmission: "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY", productionEligible: false });
    expect(parseDevProviderEntry(row())).toMatchObject({ qualityQualification: null, modelLoaded: null });
    expect(() => parseDevProviderEntry(row({ runtime: { qualityQualification: 123 } }))).toThrow();
  });

  it("shows stock policy compatibility separately from qualification and scoped permission", async () => {
    const kokoro = row({ providerId: "kokoro", voices: ["af_heart", "ef_dora"], runtime: {
      qualityQualification: "NOT_QUALIFIED",
      stockSynthesisPolicy: "DEV_SCOPED_AUTHORIZATION_REQUIRED",
      stockSynthesisPolicyCompatibleVoices: ["af_heart"],
    } });
    const parsed = parseDevProviderEntry(kokoro);
    expect(parsed.stockSynthesisPolicyCompatibleVoices).toEqual(["af_heart"]);
    expect(parsed.qualityQualification).toBe("NOT_QUALIFIED");
    render(React.createElement(DevProviderStatusPanel, { catalog: port(async () => ({
      status: 200, body: catalog([kokoro]),
    })), live: false }));
    await screen.findByText("READY");
    expect(screen.getByText(/Compatible voices: af_heart.*Current actor and workspace authorization is still required/u)).toBeTruthy();
    expect(() => parseDevProviderEntry(row({ voices: ["af_heart"], runtime: {
      stockSynthesisPolicy: "DEV_SCOPED_AUTHORIZATION_REQUIRED",
      stockSynthesisPolicyCompatibleVoices: ["ef_dora"],
    } }))).toThrow(/inventory/u);
    expect(() => parseDevProviderEntry(row({ voices: ["af_heart"], runtime: {
      stockSynthesisPolicy: "UNAVAILABLE", stockSynthesisPolicyCompatibleVoices: ["af_heart"],
    } }))).toThrow(/inventory/u);
    expect(() => parseDevProviderEntry(row({ runtime: { stockSynthesisPolicy: "QUALIFIED" } }))).toThrow(/policy/u);
  });
});

describe("DevProviderStatusPanel", () => {
  it("shows host selection without treating DEV readiness as production eligibility", async () => {
    const body = { ...(catalog() as object), hostReadiness: { state: "OBSERVED", startupReady: true,
      coreExecutionReady: true, fullProductReady: false, processingProviders: { state: "OBSERVED", providers: [
        { providerId: "local-whisper", ready: true, usable: false, productionEligible: true,
          boundary: "LOCAL", capabilities: ["SPEECH_TO_TEXT"] },
      ] } } };
    const get = vi.fn<DevProviderCatalogPort["get"]>().mockResolvedValueOnce({ status: 200, body })
      .mockRejectedValueOnce(new Error("host unavailable"));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    const providers = await screen.findByRole("region", { name: "Host processing providers" });
    expect(providers.textContent).toContain("Host usable: No");
    expect(providers.textContent).toContain("Production eligibility declared: Yes");
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
    await screen.findByRole("alert");
    expect(screen.queryByRole("region", { name: "Host processing providers" })).toBeNull();
  });
  it("shows the configured detection target and marks it unknown when the observation fails", async () => {
    const detector = row({ providerId: "grounding-dino", kind: "OBJECT_DETECTION", state: "DEGRADED",
      reason: "BROKER_PREFLIGHT_ONLY", runtime: { targetClass: "dog", qualityQualification: "NOT_QUALIFIED" } });
    const get = vi.fn<DevProviderCatalogPort["get"]>().mockResolvedValueOnce({ status: 200, body: catalog([detector]) })
      .mockRejectedValueOnce(new Error("host unavailable"));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await screen.findByText("Configured detection target");
    expect(screen.getByText("dog")).toBeTruthy();
    expect(screen.getByText(/did not observe worker execution/u)).toBeTruthy();
    expect(screen.getAllByText(/Grounding DINO object detection/u).length).toBeGreaterThan(0);
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
    await screen.findByRole("alert");
    const target = screen.getByText("Configured detection target").nextElementSibling;
    expect(target?.textContent).toBe("Unknown · refresh required");
  });
  it("shows the canonical runtime decision separately and hides it after an outage", async () => {
    const get = vi.fn<DevProviderCatalogPort["get"]>().mockResolvedValueOnce({ status: 200, body: {
      ...(catalog() as object), hostReadiness: { state: "OBSERVED", startupReady: true,
        coreExecutionReady: true, fullProductReady: false },
    } }).mockRejectedValueOnce(new Error("host unavailable"));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    const host = await screen.findByRole("region", { name: "Runtime host readiness" });
    expect(within(host).getAllByText("Ready")).toHaveLength(2);
    expect(within(host).getByText("Not ready")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
    await within(host).findByText(/current runtime decision unavailable/u);
    expect(within(host).queryByText("Ready")).toBeNull();
  });

  it("clears the previous host observation and ignores its late response after reconnect", async () => {
    let finishRefresh!: (response: Awaited<ReturnType<DevProviderCatalogPort["get"]>>) => void;
    const previous = port(vi.fn()
      .mockResolvedValueOnce({ status: 200, body: catalog() })
      .mockImplementationOnce(() => new Promise(resolve => { finishRefresh = resolve; })));
    const current = port(vi.fn().mockResolvedValue({ status: 200, body: catalog([
      row({ providerId: "kokoro", state: "UNAVAILABLE", reason: "WORKER_NOT_RUNNING" }),
    ]) }));
    const view = render(React.createElement(DevProviderStatusPanel, { catalog: previous, live: false }));
    await screen.findByText("READY");
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));

    view.rerender(React.createElement(DevProviderStatusPanel, { catalog: current, live: false }));
    expect(screen.queryByText("READY")).toBeNull();
    await screen.findByText("UNAVAILABLE");
    await act(async () => { finishRefresh({ status: 200, body: catalog() }); });

    expect(current.get).toHaveBeenCalledTimes(1);
    expect(screen.queryByText("READY")).toBeNull();
    expect(screen.getByText("UNAVAILABLE")).toBeTruthy();
  });

  it("shows state as text with reason, licence and device, and never shows production eligibility as yes", async () => {
    const get = vi.fn(() => Promise.resolve({ status: 200, body: catalog([
      row({ device: { kind: "GPU", reported: true, name: "Quadro RTX 5000" } }),
      row({ providerId: "kokoro", kind: "TEXT_TO_SPEECH", state: "UNAVAILABLE", reason: "WORKER_NOT_RUNNING", voices: ["af_heart"], license: { spdx: "Apache-2.0", noticeRequired: true, notice: "Kokoro (c) hexgrad" } }),
      row({ providerId: "florence", state: "NOT_ADMITTED", reason: "MODEL_DIGEST_MISMATCH" }),
      row({ providerId: "qwen", state: "WITHDRAWN", reason: "MODEL_FILES_CHANGED" }),
      row({ providerId: "ffmpeg", state: "DEGRADED", reason: "PROBE_SLOW" }),
    ]) }));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    const table = await screen.findByRole("table", { name: "Local provider readiness" });
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows.map((r) => r.getAttribute("data-state"))).toEqual(["READY", "UNAVAILABLE", "NOT_ADMITTED", "WITHDRAWN", "DEGRADED"]);
    const whisper = rows[0]!;
    expect(within(whisper).getByText("READY")).toBeTruthy();
    expect(whisper.textContent).toContain("MIT");
    expect(whisper.textContent).toContain("GPU · Quadro RTX 5000");
    expect(rows[1]!.textContent).toContain("WORKER_NOT_RUNNING");
    expect(rows[1]!.textContent).toContain("not reported");
    expect(screen.getAllByText("No").length).toBeGreaterThanOrEqual(5);
    expect(screen.queryByText("Yes")).toBeNull();
    expect(screen.getByRole("note").textContent).toMatch(/never substitutes a different model/u);
  });

  it("shows the observed qualification independently of the provider state", async () => {
    const body = catalog([row({ runtime: { artifactAdmission: "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY",
      qualityQualification: "NOT_QUALIFIED" } })]);
    render(React.createElement(DevProviderStatusPanel, { catalog: port(() => Promise.resolve({ status: 200, body })), live: false }));
    await screen.findByText("READY");
    expect(screen.getByText("NOT_QUALIFIED")).toBeTruthy();
    expect(screen.getByText("DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY")).toBeTruthy();
  });

  it("is keyboard accessible: labelled region, labelled controls, disclosure per provider", async () => {
    render(React.createElement(DevProviderStatusPanel, { catalog: port(() => Promise.resolve({ status: 200, body: catalog() })), live: false }));
    await screen.findByRole("table");
    expect(screen.getByRole("region", { name: /Local providers/u })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Refresh now" })).toBeTruthy();
    const live = screen.getByLabelText("Live refresh") as HTMLInputElement;
    expect(live.checked).toBe(false);
    expect(document.querySelectorAll("details").length).toBe(1);
    expect(document.querySelector("[style]")).toBeNull();
  });

  it("refreshes live on the interval, announces state changes and stops when live is turned off", async () => {
    vi.useFakeTimers();
    let state = "READY";
    const get = vi.fn(() => Promise.resolve({ status: 200, body: catalog([row({ state, reason: state === "READY" ? "VERIFIED_AND_PROBED" : "WORKER_NOT_RUNNING" })]) }));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), refreshIntervalMs: 1000 }));
    await act(async () => { await Promise.resolve(); });
    expect(get).toHaveBeenCalledTimes(1);
    state = "UNAVAILABLE";
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(get).toHaveBeenCalledTimes(2);
    expect(screen.getByTestId("provider-announcement").textContent).toBe("Whisper speech-to-text changed from READY to UNAVAILABLE.");
    expect(document.querySelector("tr[data-provider-id=whisper]")!.getAttribute("data-state")).toBe("UNAVAILABLE");
    fireEvent.click(screen.getByLabelText("Live refresh"));
    await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    expect(get).toHaveBeenCalledTimes(2);
  });

  it("marks manual observations stale at the host cache deadline, even without a failed refresh", async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date("2026-11-14T12:00:02Z"));
    observedAt = "2026-11-14T12:00:00Z";
    const get = vi.fn(() => Promise.resolve({ status: 200, body: catalog() }));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await act(async () => { await Promise.resolve(); });
    const panel = screen.getByRole("region", { name: /Local providers/u });
    expect(panel.getAttribute("data-stale")).toBe("false");

    await act(async () => { await vi.advanceTimersByTimeAsync(2_999); });
    expect(panel.getAttribute("data-stale")).toBe("false");
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(panel.getAttribute("data-stale")).toBe("true");
    expect(screen.getByText(/last observation.*is stale/u)).toBeTruthy();
    expect(screen.queryByText("READY")).toBeNull();
    expect(screen.getByText("UNKNOWN")).toBeTruthy();
    expect(get).toHaveBeenCalledTimes(1);

    const checkedAt = new Date().toISOString();
    get.mockResolvedValueOnce({ status: 200, body: {
      ...(catalog([row({ lastCheckedAt: checkedAt })]) as object), checkedAt,
    } });
    await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Refresh now" })); });
    expect(panel.getAttribute("data-stale")).toBe("false");
  });

  it.each(["expiry", "failed refresh"])("hides current qualification after %s", async (cause) => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date("2026-11-14T12:00:00Z"));
    observedAt = new Date().toISOString();
    const get = vi.fn().mockResolvedValueOnce({ status: 200, body: catalog([row({ runtime: {
      qualityQualification: "QUALIFIED", qualifiedLanguageTags: ["en"], autoLanguageQualified: true,
      qualityQualificationValidUntil: "2026-11-14T12:00:20Z", modelLoaded: true,
    } })]) }).mockRejectedValue(new DevProviderCatalogHostError("TRANSPORT_ERROR", 0, "no answer"));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await act(async () => { await Promise.resolve(); });
    expect(screen.getByText("QUALIFIED")).toBeTruthy();
    expect(screen.getByText("Qualified")).toBeTruthy();
    if (cause === "expiry") {
      await act(async () => { await vi.advanceTimersByTimeAsync(5_000); });
    } else {
      await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Refresh now" })); });
    }
    expect(screen.queryByText("QUALIFIED")).toBeNull();
    expect(screen.queryByText("Qualified")).toBeNull();
    expect(screen.queryByText("Loaded")).toBeNull();
    expect(screen.getAllByText("Unknown · refresh required")).toHaveLength(4);
    expect(document.querySelector("tr[data-provider-id=whisper]")?.getAttribute("data-state")).toBe("UNKNOWN");
  });

  it("never treats an absent, uncacheable or future freshness observation as current", async () => {
    expect(() => parseDevProviderCatalog({ ...(catalog() as object), cacheTtlSeconds: undefined })).toThrow(/TTL/u);
    const uncacheable = { ...(catalog() as object), cacheTtlSeconds: 0 };
    observedAt = new Date(Date.now() + 60_000).toISOString();
    for (const body of [uncacheable, catalog()]) {
      const get = vi.fn().mockResolvedValueOnce({ status: 200, body });
      render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
      await screen.findByText("UNKNOWN");
      expect(screen.queryByText("READY")).toBeNull();
      observedAt = new Date().toISOString();
      get.mockResolvedValueOnce({ status: 200, body: catalog() });
      fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
      await screen.findByText("READY");
      cleanup();
    }
  });

  it("does not announce recovery from a READY row belonging to an older snapshot", async () => {
    const unavailable = catalog([row({ state: "UNAVAILABLE", reason: "WORKER_NOT_RUNNING" })]);
    const inconsistent = { ...(catalog() as object), checkedAt: "2026-11-14T12:01:00Z" };
    const get = vi.fn()
      .mockResolvedValueOnce({ status: 200, body: unavailable })
      .mockResolvedValueOnce({ status: 200, body: inconsistent });
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await screen.findByText("UNAVAILABLE");
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));

    expect((await screen.findByRole("alert")).textContent).toMatch(/stale/u);
    expect(screen.getByText("UNKNOWN")).toBeTruthy();
    expect(screen.queryByText("READY")).toBeNull();
    expect(screen.getByTestId("provider-announcement").textContent).not.toMatch(/changed.*to READY/u);
  });

  it("keeps the last view but marks it stale when a refresh fails, and shows an unreadable catalog as not ready", async () => {
    let fail = false;
    const get = vi.fn(() => fail
      ? Promise.reject(new DevProviderCatalogHostError("TRANSPORT_ERROR", 0, "no answer"))
      : Promise.resolve({ status: 200, body: catalog() }));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await screen.findByRole("table");
    fail = true;
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toMatch(/TRANSPORT_ERROR/u);
    expect(alert.textContent).toMatch(/stale/u);
    expect(document.querySelector(".dev-provider-status")!.getAttribute("data-stale")).toBe("true");

    cleanup();
    render(React.createElement(DevProviderStatusPanel, { catalog: port(() => Promise.resolve({ status: 200, body: catalog([row({ state: "HEALTHY" })]) })), live: false }));
    const bad = await screen.findByRole("alert");
    expect(bad.textContent).toMatch(/INVALID_RESPONSE/u);
    expect(screen.queryByRole("table")).toBeNull();
    await waitFor(() => expect(screen.queryByText("READY")).toBeNull());
  });

  it.each([401, 403])("clears readiness when the host returns HTTP %s", async (status) => {
    const get = vi.fn().mockResolvedValueOnce({ status: 200, body: catalog() })
      .mockRejectedValueOnce(new DevProviderCatalogHostError("ACCESS_DENIED", status, "Provider access expired."));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await screen.findByText("READY");
    fireEvent.click(screen.getByRole("button", { name: "Refresh now" }));
    expect((await screen.findByRole("alert")).textContent).toContain("ACCESS_DENIED");
    expect(screen.queryByRole("table")).toBeNull();
  });

  it("does not start a second request while one is in flight", async () => {
    let release: (() => void) | undefined;
    const get = vi.fn(() => new Promise<{ status: number; body: unknown }>((resolve) => { release = () => resolve({ status: 200, body: catalog() }); }));
    render(React.createElement(DevProviderStatusPanel, { catalog: port(get), live: false }));
    await waitFor(() => expect(get).toHaveBeenCalledTimes(1));
    expect((screen.getByRole("button", { name: "Refresh now" }) as HTMLButtonElement).disabled).toBe(true);
    release!();
    await screen.findByRole("table");
    expect(get).toHaveBeenCalledTimes(1);
  });
});
