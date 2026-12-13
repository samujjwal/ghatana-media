// @vitest-environment jsdom
import React from "react";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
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
    render(<JobStatusLookup readClient={readClient} tenantId="tenant-a" principalId="principal-a"
      data={data} context={context} actionPort={actionPort} />);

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
    render(<JobStatusLookup readClient={readClient} tenantId="tenant-a" principalId="principal-a"
      data={data} context={context} actionPort={actionPort} />);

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

  it("aborts cancellation preparation and ignores its late read when the selected job changes", async () => {
    let requestSignal: AbortSignal | null | undefined;
    let resolveRead!: (response: Response) => void;
    const pendingRead = new Promise<Response>((resolve) => { resolveRead = resolve; });
    const fetchImpl = vi.fn((_input: RequestInfo | URL, init?: RequestInit) => {
      requestSignal = init?.signal;
      return pendingRead;
    });
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    const props = { readClient, tenantId: "tenant-a", principalId: "principal-a", data, context, actionPort };
    const view = render(<JobStatusLookup {...props} initialJobId="job-7" />);

    fireEvent.click(screen.getByRole("button", { name: "Prepare cancellation request" }));
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledOnce());
    expect(requestSignal?.aborted).toBe(false);

    view.rerender(<JobStatusLookup {...props} initialJobId="job-8" />);
    expect((screen.getByLabelText("Exact Media job ID") as HTMLInputElement).value).toBe("job-8");
    expect(requestSignal?.aborted).toBe(true);

    await act(async () => {
      resolveRead(new Response(JSON.stringify(processingJob({ jobId: "job-7", status: "RUNNING" })), {
        status: 200, headers: { "content-type": "application/json" },
      }));
      await pendingRead;
    });

    expect(screen.queryByText(/Owner status RUNNING .* was observed for job job-7/u)).toBeNull();
    expect(screen.queryByRole("button", { name: "Confirm cancellation request" })).toBeNull();
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it("requires an exact owner read and explicit confirmation, then keeps cancellation nonfinal", async () => {
    const fetchImpl = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (init?.method === "GET") {
        return new Response(JSON.stringify(processingJob({ status: "RUNNING", version: 4 })), {
          status: 200, headers: { "content-type": "application/json" },
        });
      }
      const request = JSON.parse(String(init?.body)) as { requestId: string; expectedJobVersion: number; reason: string };
      return new Response(JSON.stringify({
        operationRef: "media.operation-slice.cancel-job",
        requestId: request.requestId,
        cancellationRequestId: request.requestId,
        state: "CANCEL_REQUESTED",
        replayed: false,
        observedAt: "2026-12-10T10:00:02Z",
        jobId: "job-7",
        currentJobState: "RUNNING",
        currentAttemptStates: ["RUNNING"],
        reconcilePath: "/api/v1/jobs/job-7",
        automaticRetryAllowed: false,
        job: processingJob({ status: "RUNNING", version: 5 }),
      }), { status: 202, headers: { "content-type": "application/json" } });
    });
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobStatusLookup readClient={readClient} tenantId="tenant-a" principalId="principal-a"
      data={data} context={context} actionPort={actionPort} />);

    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "job-7" } });
    fireEvent.click(screen.getByRole("button", { name: "Load job status" }));
    expect(fetchImpl).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Prepare cancellation request" }));
    expect(await screen.findByText("Owner status RUNNING at version 4 was observed for job job-7.")).toBeTruthy();
    expect(fetchImpl).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: "Confirm cancellation request" })).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Confirm cancellation request" }));
    expect(await screen.findByText(/was recorded\. Job status is RUNNING; this does not confirm the work stopped/u)).toBeTruthy();
    expect(screen.queryByText(/Terminal status observed: CANCELLED/u)).toBeNull();
    expect(fetchImpl).toHaveBeenCalledTimes(2);

    const [jobInput, jobInit] = fetchImpl.mock.calls[0]!;
    expect(new URL(String(jobInput)).pathname).toBe("/api/v1/jobs/job-7");
    const [cancelInput, cancelInit] = fetchImpl.mock.calls[1]!;
    expect(new URL(String(cancelInput)).pathname).toBe("/api/v1/jobs/job-7/cancel");
    const cancellationRequest = JSON.parse(String(cancelInit?.body)) as Record<string, unknown>;
    expect(cancellationRequest).toMatchObject({ expectedJobVersion: 4, reason: "USER_REQUEST" });
    expect(cancellationRequest.requestId).toMatch(/^studio-cancel-[A-Za-z0-9-]+$/u);
    const cancelHeaders = new Headers(cancelInit?.headers);
    expect(cancelHeaders.get("idempotency-key")).toBe(cancellationRequest.requestId);
    expect(cancelHeaders.get("authorization")).toBe("Bearer verified-bearer");
    expect(cancelHeaders.get("x-tenant-id")).toBe("tenant-a");
    expect(cancelHeaders.get("x-principal-id")).toBe("principal-a");
    expect(new Headers(jobInit?.headers).get("x-tenant-id")).toBe("tenant-a");
  });

  it("reconciles an ambiguous cancellation with the same request ID and observed version", async () => {
    let cancelCalls = 0;
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if (init?.method === "GET") {
        return new Response(JSON.stringify(processingJob({ status: "RUNNING", version: 6 })), {
          status: 200, headers: { "content-type": "application/json" },
        });
      }
      cancelCalls += 1;
      if (cancelCalls === 1) throw new TypeError("connection lost after request dispatch");
      const request = JSON.parse(String(init?.body)) as { requestId: string };
      return new Response(JSON.stringify({
        operationRef: "media.operation-slice.cancel-job",
        requestId: request.requestId,
        cancellationRequestId: request.requestId,
        state: "CANCEL_REQUESTED",
        replayed: true,
        observedAt: "2026-12-10T10:01:02Z",
        jobId: "job-7",
        currentJobState: "RUNNING",
        currentAttemptStates: ["RUNNING"],
        reconcilePath: "/api/v1/jobs/job-7",
        automaticRetryAllowed: false,
        job: processingJob({ status: "RUNNING", version: 7 }),
      }), { status: 202, headers: { "content-type": "application/json" } });
    });
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobStatusLookup readClient={readClient} tenantId="tenant-a" principalId="principal-a"
      data={data} context={context} actionPort={actionPort} />);

    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "job-7" } });
    fireEvent.click(screen.getByRole("button", { name: "Load job status" }));
    fireEvent.click(screen.getByRole("button", { name: "Prepare cancellation request" }));
    expect(await screen.findByRole("button", { name: "Confirm cancellation request" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Confirm cancellation request" }));
    expect(await screen.findByText(/Cancellation outcome is unknown/u)).toBeTruthy();
    const firstBody = JSON.parse(String(fetchImpl.mock.calls[1]?.[1]?.body)) as Record<string, unknown>;
    const firstKey = new Headers(fetchImpl.mock.calls[1]?.[1]?.headers).get("idempotency-key");

    fireEvent.click(screen.getByRole("button", { name: "Reconcile same cancellation request" }));
    expect(await screen.findByText(/was recorded\. Job status is RUNNING/u)).toBeTruthy();
    const replayBody = JSON.parse(String(fetchImpl.mock.calls[2]?.[1]?.body)) as Record<string, unknown>;
    const replayKey = new Headers(fetchImpl.mock.calls[2]?.[1]?.headers).get("idempotency-key");
    expect(fetchImpl).toHaveBeenCalledTimes(3);
    expect(cancelCalls).toBe(2);
    expect(replayBody).toEqual(firstBody);
    expect(replayBody.expectedJobVersion).toBe(6);
    expect(replayKey).toBe(firstKey);
  });

  it("does not report a race-to-terminal cancellation response as a new stop", async () => {
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if (init?.method === "GET") {
        return new Response(JSON.stringify(processingJob({ status: "RUNNING", version: 2 })), {
          status: 200, headers: { "content-type": "application/json" },
        });
      }
      const request = JSON.parse(String(init?.body)) as { requestId: string };
      return new Response(JSON.stringify({
        operationRef: "media.operation-slice.cancel-job",
        requestId: request.requestId,
        cancellationRequestId: request.requestId,
        state: "ALREADY_TERMINAL",
        replayed: false,
        observedAt: "2026-12-10T10:02:02Z",
        jobId: "job-7",
        currentJobState: "COMPLETED",
        currentAttemptStates: ["COMPLETED"],
        reconcilePath: "/api/v1/jobs/job-7",
        automaticRetryAllowed: false,
        job: processingJob({ status: "COMPLETED", version: 3 }),
      }), { status: 200, headers: { "content-type": "application/json" } });
    });
    const readClient = createVerifiedStudioCanonicalClient("https://media.test", "verified-bearer", {
      tenantId: "tenant-a", principalId: "principal-a",
    }, fetchImpl);
    render(<JobStatusLookup readClient={readClient} tenantId="tenant-a" principalId="principal-a"
      data={data} context={context} actionPort={actionPort} />);

    fireEvent.change(screen.getByLabelText("Exact Media job ID"), { target: { value: "job-7" } });
    fireEvent.click(screen.getByRole("button", { name: "Load job status" }));
    fireEvent.click(screen.getByRole("button", { name: "Prepare cancellation request" }));
    expect(await screen.findByRole("button", { name: "Confirm cancellation request" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Confirm cancellation request" }));

    expect(await screen.findByText("Job was already terminal (COMPLETED); no cancellation was applied.")).toBeTruthy();
    expect(fetchImpl).toHaveBeenCalledTimes(2);
  });
});
