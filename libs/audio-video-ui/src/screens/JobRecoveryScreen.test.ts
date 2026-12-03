// @vitest-environment jsdom
import React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { MediaCanonicalClient, type CanonicalProcessingJob } from "@audio-video/client/canonical-operations";
import { JobRecoveryScreen, type CanonicalJobReadClient } from "./JobRecoveryScreen";
import type { MediaActionPort, MediaContextPort, MediaDataPort } from "../ports";
import { canonicalMediaActionRequest } from "../ports";

const baseProps = {
  data: {
    currentProjection: {
      title: "Check job outcome",
      description: "Read the current owner status for this exact job.",
      steps: [{ id: "observe", title: "Observe status", description: "Read the same job.", state: "current" as const }],
      currentStepId: "observe",
    },
    operationObservation: { state: "READY", progress: { kind: "none" as const } },
  } satisfies MediaDataPort,
  actions: [],
  actionPort: { invoke: vi.fn(async () => ({ status: "unavailable" as const, reason: "No action dispatched." })) } satisfies MediaActionPort,
  context: { locale: "en-US" } satisfies MediaContextPort,
  job: { jobId: "job-canonical-17" },
};

function canonicalJob(overrides: Partial<CanonicalProcessingJob> = {}): CanonicalProcessingJob {
  return {
    jobId: "job-canonical-17",
    requestId: "request-canonical-17",
    tenantId: "tenant-1",
    principalId: "principal-1",
    artifactId: "artifact-17",
    jobType: "TRANSCODE",
    providerId: null,
    status: "RUNNING",
    createdAt: "2026-11-16T10:00:00Z",
    startedAt: "2026-11-16T10:00:01Z",
    completedAt: null,
    result: {},
    failureCode: null,
    version: 4,
    expectedArtifactVersion: `sha256:${"b".repeat(64)}`,
    requestFingerprint: `sha256:${"a".repeat(64)}`,
    ...overrides,
  };
}

describe("JobRecoveryScreen canonical read", () => {
  it("keeps an acknowledged host action locked until the same request has fresh owner reconciliation", async () => {
    const actionId = "media.action.retry-job";
    const subjectRefs = ["job:job-canonical-17"];
    const invoke = vi.fn(async () => ({ status: "request-acknowledged" as const, requestId: "request-17" }));
    const props = {
      ...baseProps,
      actions: [{ id: actionId, label: "Retry job", enabled: true, subjectRefs }],
      actionPort: { invoke },
    };
    const { rerender } = render(React.createElement(JobRecoveryScreen, props));

    fireEvent.click(screen.getByRole("button", { name: "Retry job" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Retry job" }).hasAttribute("disabled")).toBe(true));
    expect(screen.getByText("Request acknowledged (request-17). Completion remains unobserved.")).toBeTruthy();
    expect(invoke).toHaveBeenCalledTimes(1);

    const reconciliation = {
      actionId,
      requestId: "request-17",
      requestCanonical: canonicalMediaActionRequest(actionId, undefined, { subjectRefs }),
      subjectRefs,
      reconciliationRevision: "owner-revision-2",
      disposition: "retry-authorized" as const,
    };
    rerender(React.createElement(JobRecoveryScreen, {
      ...props,
      data: { ...props.data, actionReconciliations: [reconciliation] },
    }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Retry job" }).hasAttribute("disabled")).toBe(false));
    fireEvent.click(screen.getByRole("button", { name: "Retry job" }));
    await waitFor(() => expect(invoke).toHaveBeenCalledTimes(2));
  });

  it("shows loading and terminal status only after the injected canonical reader returns", async () => {
    let resolveRead: ((value: CanonicalProcessingJob) => void) | undefined;
    const canonicalJobReadClient: CanonicalJobReadClient = {
      getJob: vi.fn(() => new Promise<CanonicalProcessingJob>((resolve) => { resolveRead = resolve; })),
    };
    render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient }));

    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(screen.getByText("Loading canonical job status…")).toBeTruthy();
    expect(screen.getByRole("button", { name: "Refresh canonical status" }).hasAttribute("disabled")).toBe(true);

    resolveRead?.(canonicalJob({ status: "COMPLETED", completedAt: "2026-11-16T10:01:00Z", version: 8 }));
    expect(await screen.findByText("Terminal status observed: COMPLETED (version 8).")).toBeTruthy();
    expect(screen.getByText("request-canonical-17")).toBeTruthy();
    expect(screen.getByText("artifact-17")).toBeTruthy();
    expect(screen.getByText(`sha256:${"b".repeat(64)}`)).toBeTruthy();
    expect(canonicalJobReadClient.getJob).toHaveBeenCalledWith("job-canonical-17", expect.any(AbortSignal));
  });

  it("uses the authenticated canonical SDK and renders a scoped OUTCOME_UNKNOWN job observation", async () => {
    const responseJob = canonicalJob({ status: "OUTCOME_UNKNOWN", version: 9 });
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(JSON.stringify(responseJob), {
      status: 200,
      headers: { "content-type": "application/json" },
    }));
    const canonicalClient = new MediaCanonicalClient({
      baseUrl: "http://127.0.0.1:8093",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1" },
      getAccessToken: () => "local-test-bearer",
      fetchImpl,
    });

    render(React.createElement(JobRecoveryScreen, {
      ...baseProps,
      canonicalJobReadClient: canonicalClient,
    }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));

    expect(await screen.findByText("Canonical job reports OUTCOME_UNKNOWN. Reconcile the same job before retrying.")).toBeTruthy();
    expect(screen.getByText("request-canonical-17")).toBeTruthy();
    expect(screen.getByText("artifact-17")).toBeTruthy();
    expect(screen.getByText(`sha256:${"b".repeat(64)}`)).toBeTruthy();
    expect(fetchImpl).toHaveBeenCalledTimes(1);
    const [input, init] = fetchImpl.mock.calls[0]!;
    expect(new URL(String(input)).pathname).toBe("/api/v1/jobs/job-canonical-17");
    const headers = new Headers(init?.headers);
    expect(headers.get("authorization")).toBe("Bearer local-test-bearer");
    expect(headers.get("x-tenant-id")).toBe("tenant-1");
    expect(headers.get("x-principal-id")).toBe("principal-1");
  });

  it("keeps retry locked after an unknown provider outcome and stale reconciliation reads", async () => {
    const invoke = vi.fn(async () => ({ status: "request-acknowledged" as const, requestId: "retry-request" }));
    const canonicalJobReadClient = { getJob: vi.fn()
      .mockResolvedValueOnce(canonicalJob({ status: "OUTCOME_UNKNOWN", version: 9, failureCode: "PROCESSING_OUTCOME_UNKNOWN" }))
      .mockResolvedValueOnce(canonicalJob({ status: "FAILED", version: 8 }))
      .mockResolvedValueOnce(canonicalJob({ status: "FAILED", version: 9 }))
      .mockResolvedValueOnce(canonicalJob({ status: "FAILED", version: 10 })) };
    render(React.createElement(JobRecoveryScreen, {
      ...baseProps, canonicalJobReadClient, actionPort: { invoke },
      actions: [{ id: "media.action.retry-job", label: "Retry job", enabled: true, subjectRefs: ["job:job-canonical-17"] }],
    }));
    const refresh = screen.getByRole("button", { name: "Refresh canonical status" });
    const retry = screen.getByRole("button", { name: "Retry job" });
    const read = async (count: number): Promise<void> => {
      fireEvent.click(refresh);
      await waitFor(() => {
        expect(canonicalJobReadClient.getJob).toHaveBeenCalledTimes(count);
        expect(refresh).toHaveProperty("disabled", false);
      });
    };
    for (const count of [1, 2, 3]) {
      await read(count);
      expect(screen.getByText("PROCESSING_OUTCOME_UNKNOWN")).toBeTruthy();
      expect(retry).toHaveProperty("disabled", true);
      fireEvent.click(retry);
    }
    expect(invoke).not.toHaveBeenCalled();

    await read(4);
    expect(screen.getByText("Terminal status observed: FAILED (version 10).")).toBeTruthy();
    expect(retry).toHaveProperty("disabled", false);
  });

  it("refuses a newer terminal readback for the same job ID with a different request fingerprint", async () => {
    const canonicalJobReadClient = { getJob: vi.fn()
      .mockResolvedValueOnce(canonicalJob({ status: "OUTCOME_UNKNOWN", version: 9 }))
      .mockResolvedValueOnce(canonicalJob({ status: "FAILED", version: 10, requestFingerprint: `sha256:${"b".repeat(64)}` }))
      .mockResolvedValueOnce(canonicalJob({ status: "FAILED", version: 10 })) };
    render(React.createElement(JobRecoveryScreen, {
      ...baseProps, canonicalJobReadClient,
      actions: [{ id: "media.action.retry-job", label: "Retry job", enabled: true, subjectRefs: ["job:job-canonical-17"] }],
    }));
    const refresh = screen.getByRole("button", { name: "Refresh canonical status" });
    const retry = screen.getByRole("button", { name: "Retry job" });
    fireEvent.click(refresh);
    await screen.findByText(/Canonical job reports OUTCOME_UNKNOWN/u);
    fireEvent.click(refresh);
    await screen.findByText(/Canonical job status is unknown/u);
    expect(screen.queryByText(/Terminal status observed/u)).toBeNull();
    expect(retry).toHaveProperty("disabled", true);

    fireEvent.click(refresh);
    await screen.findByText("Terminal status observed: FAILED (version 10).");
    expect(retry).toHaveProperty("disabled", false);
  });

  it("distinguishes denied, unknown, and server-reported unknown outcomes", async () => {
    const deniedClient: CanonicalJobReadClient = {
      getJob: vi.fn(async () => { throw Object.assign(new Error("forbidden"), { statusCode: 403 }); }),
    };
    const { rerender } = render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient: deniedClient }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Canonical job status read was denied. No status is disclosed.")).toBeTruthy();

    const unavailableClient: CanonicalJobReadClient = { getJob: vi.fn(async () => { throw new Error("network unavailable"); }) };
    rerender(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient: unavailableClient }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Canonical job status is unknown. Reconcile the same job before taking another action.")).toBeTruthy();

    const unknownClient: CanonicalJobReadClient = {
      getJob: vi.fn(async () => canonicalJob({ status: "OUTCOME_UNKNOWN", version: 9 })),
    };
    rerender(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient: unknownClient }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Canonical job reports OUTCOME_UNKNOWN. Reconcile the same job before retrying.")).toBeTruthy();
  });

  it("recovers from a reader that throws synchronously and leaves refresh available", async () => {
    const getJob = vi.fn()
      .mockImplementationOnce(() => { throw new Error("transport setup failed"); })
      .mockResolvedValueOnce(canonicalJob({ status: "RUNNING", version: 4 }));
    const canonicalJobReadClient: CanonicalJobReadClient = { getJob };
    render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient }));

    const refresh = screen.getByRole("button", { name: "Refresh canonical status" });
    fireEvent.click(refresh);
    expect(await screen.findByText("Canonical job status is unknown. Reconcile the same job before taking another action.")).toBeTruthy();
    expect(refresh.hasAttribute("disabled")).toBe(false);

    fireEvent.click(refresh);
    expect(await screen.findByText("Canonical job status observed: RUNNING (version 4).")).toBeTruthy();
    expect(getJob).toHaveBeenCalledTimes(2);
  });

  it("fails closed when a canonical response has the wrong identity, status, or version", async () => {
    const malformedSnapshots: readonly unknown[] = [
      { jobId: "another-job", status: "COMPLETED", version: 2 },
      { jobId: "job-canonical-17", status: "CANCEL_REQUESTED", version: 2 },
      { jobId: "job-canonical-17", status: "COMPLETED", version: 0 },
      { jobId: "job-canonical-17", status: "COMPLETED", version: Number.MAX_SAFE_INTEGER + 1 },
    ];

    for (const snapshot of malformedSnapshots) {
      const canonicalJobReadClient: CanonicalJobReadClient = {
        getJob: vi.fn(async () => snapshot as Awaited<ReturnType<CanonicalJobReadClient["getJob"]>>),
      };
      const { unmount } = render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient }));
      fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
      expect(await screen.findByText("Canonical job status is unknown. Reconcile the same job before taking another action.")).toBeTruthy();
      expect(screen.queryByText(/Terminal status observed/u)).toBeNull();
      unmount();
    }
  });

  it("does not retain a previous job's canonical read when the selected identity changes", async () => {
    const canonicalJobReadClient: CanonicalJobReadClient = {
      getJob: vi.fn(async (jobId) => canonicalJob({ jobId, status: "FAILED", version: 3 })),
    };
    const { rerender } = render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(await screen.findByText("Terminal status observed: FAILED (version 3).")).toBeTruthy();

    rerender(React.createElement(JobRecoveryScreen, {
      ...baseProps,
      job: { jobId: "job-canonical-18" },
      canonicalJobReadClient,
    }));
    expect(screen.getByText("Canonical status has not been refreshed in this view.")).toBeTruthy();
  });

  it("aborts the in-flight canonical read when the selected job changes", () => {
    let requestSignal: AbortSignal | undefined;
    const canonicalJobReadClient: CanonicalJobReadClient = {
      getJob: vi.fn((_jobId, signal) => {
        requestSignal = signal;
        return new Promise<never>(() => undefined);
      }),
    };
    const { rerender } = render(React.createElement(JobRecoveryScreen, { ...baseProps, canonicalJobReadClient }));
    fireEvent.click(screen.getByRole("button", { name: "Refresh canonical status" }));
    expect(requestSignal?.aborted).toBe(false);

    rerender(React.createElement(JobRecoveryScreen, {
      ...baseProps,
      job: { jobId: "job-canonical-18" },
      canonicalJobReadClient,
    }));

    expect(requestSignal?.aborted).toBe(true);
    expect(screen.getByText("Canonical status has not been refreshed in this view.")).toBeTruthy();
  });
});
