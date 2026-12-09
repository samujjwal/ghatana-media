// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { MediaActionPort, MediaContextPort, MediaDataPort } from "@audio-video/ui/ports";
import { createVerifiedStudioCanonicalClient } from "../src/verified-canonical-client";
import { JobStatusLookup } from "../src/job-status-lookup";

const data: MediaDataPort = {
  currentProjection: {
    title: "Check job outcome",
    description: "Read the current owner status for one exact job.",
    steps: [{ id: "observe", title: "Observe status", description: "Read the same job.", state: "current" }],
    currentStepId: "observe",
  },
  operationObservation: { state: "READY", progress: { kind: "none" } },
};
const context: MediaContextPort = { locale: "en-US" };
const actionPort: MediaActionPort = { invoke: async () => ({ status: "unavailable", reason: "No job mutation is exposed." }) };

afterEach(cleanup);

function processingJob(overrides: Record<string, unknown> = {}) {
  return {
    jobId: "job-7",
    requestId: "request-7",
    tenantId: "tenant-a",
    principalId: "principal-a",
    artifactId: "artifact-7",
    jobType: "TRANSCODE",
    providerId: "local-ffmpeg-transcode",
    status: "COMPLETED",
    createdAt: "2026-12-07T10:00:00Z",
    startedAt: "2026-12-07T10:00:01Z",
    completedAt: "2026-12-07T10:00:03Z",
    result: {},
    failureCode: null,
    version: 3,
    expectedArtifactVersion: `sha256:${"b".repeat(64)}`,
    requestFingerprint: `sha256:${"a".repeat(64)}`,
    ...overrides,
  };
}

describe("Media Studio canonical job lookup", () => {
  it("reads one exact job with the host-verified tenant/principal and shows only owner readback", async () => {
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(JSON.stringify(processingJob()), {
      status: 200,
      headers: { "content-type": "application/json" },
    }));
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobStatusLookup readClient={readClient} data={data} context={context} actionPort={actionPort} />);

    expect(fetchImpl).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "job-7" } });
    fireEvent.click(screen.getByRole("button", { name: "Load job status" }));
    expect(fetchImpl).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));

    expect(await screen.findByText("Terminal status observed: COMPLETED (version 3)."))
      .toBeTruthy();
    const canonicalStatusRegion = screen.getByRole("region", { name: "Canonical status read" });
    const terminalStatus = within(canonicalStatusRegion).getByRole("status");
    expect(terminalStatus.textContent).toBe("Terminal status observed: COMPLETED (version 3).");
    expect(terminalStatus.getAttribute("aria-live")).toBe("polite");
    expect(terminalStatus.getAttribute("aria-atomic")).toBe("true");
    expect(terminalStatus.getAttribute("data-state")).toBe("observed");
    expect(screen.getByText("request-7")).toBeTruthy();
    const [input, init] = fetchImpl.mock.calls[0]!;
    expect(new URL(String(input)).pathname).toBe("/api/v1/jobs/job-7");
    const headers = new Headers(init?.headers);
    expect(headers.get("authorization")).toBe("Bearer verified-bearer");
    expect(headers.get("x-tenant-id")).toBe("tenant-a");
    expect(headers.get("x-principal-id")).toBe("principal-a");
  });

  it("rejects malformed job identifiers locally and preserves not-visible as an unknown observation", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      error: { code: "NOT_FOUND", message: "Not found." },
    }), { status: 404, headers: { "content-type": "application/json" } }));
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobStatusLookup readClient={readClient} data={data} context={context} actionPort={actionPort} />);

    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "bad/job-id" } });
    expect(screen.getByRole("button", { name: "Load job status" }).hasAttribute("disabled")).toBe(true);
    expect(fetchImpl).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "job-hidden" } });
    fireEvent.click(screen.getByRole("button", { name: "Load job status" }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Canonical job status is unknown. Reconcile the same job before taking another action."))
      .toBeTruthy();
    const canonicalStatusRegion = screen.getByRole("region", { name: "Canonical status read" });
    const unknownStatus = within(canonicalStatusRegion).getByRole("status");
    expect(unknownStatus.textContent)
      .toBe("Canonical job status is unknown. Reconcile the same job before taking another action.");
    expect(unknownStatus.getAttribute("aria-live")).toBe("polite");
    expect(unknownStatus.getAttribute("aria-atomic")).toBe("true");
    expect(unknownStatus.getAttribute("data-state")).toBe("unknown");
    expect(screen.queryByText("request-7")).toBeNull();
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });
});
