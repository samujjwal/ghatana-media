// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createVerifiedStudioCanonicalClient } from "../src/verified-canonical-client";
import { JobListLookup } from "../src/job-list-lookup";
import { JobStatusLookup } from "../src/job-status-lookup";
import type { MediaActionPort, MediaContextPort, MediaDataPort } from "@audio-video/ui/ports";

afterEach(cleanup);

const jobStatusData: MediaDataPort = {
  currentProjection: {
    title: "Check job outcome",
    description: "Read the current owner status for one exact job.",
    steps: [{ id: "observe", title: "Observe status", description: "Read the same job.", state: "current" }],
    currentStepId: "observe",
  },
  operationObservation: { state: "READY", progress: { kind: "none" } },
};
const jobStatusContext: MediaContextPort = { locale: "en-US" };
const jobStatusActionPort: MediaActionPort = {
  invoke: async () => ({ status: "unavailable", reason: "No job mutation is exposed." }),
};

describe("Media Studio authenticated job-list read", () => {
  it("politely announces a pending snapshot read until the request settles", async () => {
    let resolveResponse!: (response: Response) => void;
    const pendingResponse = new Promise<Response>((resolve) => { resolveResponse = resolve; });
    const fetchImpl = vi.fn((_input: RequestInfo | URL, _init?: RequestInit) => pendingResponse);
    const client = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobListLookup readClient={client} onInspectJob={vi.fn()} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));

    const pendingAnnouncement = screen.getByRole("status");
    expect(pendingAnnouncement.textContent).toBe("Reading the current caller-scoped job snapshot…");
    expect(pendingAnnouncement.getAttribute("aria-live")).toBe("polite");
    expect(screen.getByRole("button", { name: "Refreshing recent jobs…" }).hasAttribute("disabled")).toBe(true);

    resolveResponse(new Response(JSON.stringify({
      jobs: [], observedAt: "2026-12-10T10:00:01Z", readVersion: "snapshot-pending-test",
    }), { status: 200, headers: { "content-type": "application/json" } }));
    expect(await screen.findByText(/Caller-scoped job snapshot observed at/)).toBeTruthy();
  });

  it("uses a refreshed bearer through the same client object for the next read", async () => {
    let activeToken = "access-before-refresh";
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(JSON.stringify({
      jobs: [], observedAt: "2026-12-10T10:00:01Z", readVersion: "snapshot-renewal-test",
    }), { status: 200, headers: { "content-type": "application/json" } }));
    const client = createVerifiedStudioCanonicalClient("https://media.test", () => activeToken, {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobListLookup readClient={client} onInspectJob={vi.fn()} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(1));
    activeToken = "access-after-refresh";
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(2));

    expect(fetchImpl.mock.calls.map(([, init]) => new Headers(init?.headers).get("authorization")))
      .toEqual(["Bearer access-before-refresh", "Bearer access-after-refresh"]);
  });

  it("reads one bounded tenant/principal snapshot and preserves raw runtime statuses", async () => {
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(JSON.stringify({
      jobs: [{ jobId: "job-7", requestId: "request-7", tenantId: "tenant-a", principalId: "principal-a",
        status: "OUTCOME_UNKNOWN", createdAt: "2026-12-09T10:00:00Z", version: 3 }],
      observedAt: "2026-12-09T10:00:01Z", readVersion: "snapshot-9",
    }), { status: 200, headers: { "content-type": "application/json" } }));
    const client = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobListLookup readClient={client} onInspectJob={vi.fn()} />);

    expect(fetchImpl).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("OUTCOME_UNKNOWN")).toBeTruthy();
    expect(screen.getByText("snapshot-9")).toBeTruthy();
    expect(screen.getByText(/does not prove provider or output finality/)).toBeTruthy();

    const [input, init] = fetchImpl.mock.calls[0]!;
    expect(new URL(String(input)).pathname).toBe("/api/v1/jobs");
    expect(new URL(String(input)).search).toBe("?limit=50");
    const headers = new Headers(init?.headers);
    expect(headers.get("authorization")).toBe("Bearer verified-bearer");
    expect(headers.get("x-tenant-id")).toBe("tenant-a");
    expect(headers.get("x-principal-id")).toBe("principal-a");
  });

  it("keeps denial and unknown results separate and clears stale rows", async () => {
    const fetchImpl = vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({
        jobs: [{ jobId: "job-7", requestId: "request-7", tenantId: "tenant-a", principalId: "principal-a",
          status: "RUNNING", createdAt: "2026-12-09T10:00:00Z", version: 1 }],
        observedAt: "2026-12-09T10:00:01Z", readVersion: "snapshot-9",
      }), { status: 200, headers: { "content-type": "application/json" } }))
      .mockResolvedValueOnce(new Response("{}", { status: 403 }))
      .mockResolvedValueOnce(new Response("{}", { status: 503 }));
    const client = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobListLookup readClient={client} onInspectJob={vi.fn()} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("RUNNING")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("Current job-list access was denied. No prior rows are shown.")).toBeTruthy();
    expect(screen.queryByText("RUNNING")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    await waitFor(() => expect(screen.getByRole("status").textContent)
      .toBe("The job-list observation is unavailable or invalid (HTTP 503). No prior rows are shown."));
    expect(screen.queryByText("RUNNING")).toBeNull();
  });

  it("aborts the old caller read and hides its rows on sign-out and caller switch", async () => {
    let fetchCount = 0;
    let pendingSignal: AbortSignal | undefined;
    const fetchA = vi.fn((_input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
      fetchCount += 1;
      if (fetchCount === 1) {
        return Promise.resolve(new Response(JSON.stringify({
          jobs: [{ jobId: "job-tenant-a", requestId: "request-a", tenantId: "tenant-a", principalId: "principal-a",
            status: "RUNNING", createdAt: "2026-12-09T10:00:00Z", version: 1 }],
          observedAt: "2026-12-09T10:00:01Z", readVersion: "snapshot-a",
        }), { status: 200, headers: { "content-type": "application/json" } }));
      }
      pendingSignal = init?.signal as AbortSignal | undefined;
      return new Promise((_resolve, reject) => pendingSignal?.addEventListener("abort",
        () => reject(new DOMException("Aborted", "AbortError")), { once: true }));
    });
    const clientA = createVerifiedStudioCanonicalClient("https://media.test", "token-a", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchA);
    const fetchB = vi.fn(async () => new Response(JSON.stringify({
      jobs: [{ jobId: "job-tenant-b", requestId: "request-b", tenantId: "tenant-b", principalId: "principal-b",
        status: "COMPLETED", createdAt: "2026-12-09T11:00:00Z", version: 2 }],
      observedAt: "2026-12-09T11:00:01Z", readVersion: "snapshot-b",
    }), { status: 200, headers: { "content-type": "application/json" } }));
    const clientB = createVerifiedStudioCanonicalClient("https://media.test", "token-b", {
      tenantId: "tenant-b", principalId: "principal-b",
    }, fetchB);
    const view = render(<JobListLookup readClient={clientA} onInspectJob={vi.fn()} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("job-tenant-a")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    await waitFor(() => expect(pendingSignal).toBeDefined());

    view.rerender(<JobListLookup readClient={null} onInspectJob={vi.fn()} />);
    expect(pendingSignal?.aborted).toBe(true);
    expect(screen.queryByText("job-tenant-a")).toBeNull();
    expect(screen.getByText("Sign in and load the host-verified identity before reading jobs. No request was sent."))
      .toBeTruthy();

    view.rerender(<JobListLookup readClient={clientB} onInspectJob={vi.fn()} />);
    expect(screen.queryByText("job-tenant-a")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("job-tenant-b")).toBeTruthy();
    expect(screen.queryByText("job-tenant-a")).toBeNull();
  });

  it("opens the exact observed job in status lookup without reading until requested", async () => {
    const fetchImpl = vi.fn(async (input: RequestInfo | URL, _init?: RequestInit) => {
      const url = new URL(String(input));
      if (url.pathname === "/api/v1/jobs" && url.search === "?limit=50") {
        return new Response(JSON.stringify({
          jobs: [{ jobId: "job-7", requestId: "request-7", tenantId: "tenant-a", principalId: "principal-a",
            status: "RUNNING", createdAt: "2026-12-09T10:00:00Z", version: 2 }],
          observedAt: "2026-12-09T10:00:01Z", readVersion: "snapshot-9",
        }), { status: 200, headers: { "content-type": "application/json" } });
      }
      return new Response(JSON.stringify({
        jobId: "job-7", requestId: "request-7", tenantId: "tenant-a", principalId: "principal-a",
        artifactId: "artifact-7", jobType: "TRANSCODE", providerId: "local-ffmpeg-transcode",
        status: "COMPLETED", createdAt: "2026-12-09T10:00:00Z", startedAt: "2026-12-09T10:00:01Z",
        completedAt: "2026-12-09T10:00:03Z", result: {}, failureCode: null, version: 3,
        expectedArtifactVersion: `sha256:${"b".repeat(64)}`, requestFingerprint: `sha256:${"a".repeat(64)}`,
      }), { status: 200, headers: { "content-type": "application/json" } });
    });
    const client = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    function AuthenticatedJobHost(): React.ReactElement {
      const [requestedJobId, setRequestedJobId] = React.useState<string | null>(null);
      return <>
        <JobListLookup readClient={client} onInspectJob={setRequestedJobId} />
        <JobStatusLookup key={requestedJobId ?? "manual"} initialJobId={requestedJobId}
          readClient={client} tenantId="tenant-a" principalId="principal-a"
          data={jobStatusData} context={jobStatusContext} actionPort={jobStatusActionPort} />
      </>;
    }
    render(<AuthenticatedJobHost />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("RUNNING")).toBeTruthy();
    expect(fetchImpl).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole("button", { name: "Check status for job-7" }));

    const lookup = await screen.findByRole("region", { name: "Canonical job status lookup" });
    expect((screen.getByLabelText("Exact Media job ID") as HTMLInputElement).value).toBe("job-7");
    expect(document.activeElement).toBe(lookup);
    expect(fetchImpl).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Terminal status observed: COMPLETED (version 3).", { exact: true })).toBeTruthy();
    expect(fetchImpl).toHaveBeenCalledTimes(2);
    const [jobInput, jobInit] = fetchImpl.mock.calls[1]!;
    expect(new URL(String(jobInput)).pathname).toBe("/api/v1/jobs/job-7");
    const headers = new Headers(jobInit?.headers);
    expect(headers.get("authorization")).toBe("Bearer verified-bearer");
    expect(headers.get("x-tenant-id")).toBe("tenant-a");
    expect(headers.get("x-principal-id")).toBe("principal-a");
  });
});
