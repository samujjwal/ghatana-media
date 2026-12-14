import React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { RecentJobsScreen, type CanonicalJobListReadClient } from "./RecentJobsScreen";

const observed = {
  observedAt: "2026-12-12T18:00:00Z",
  readVersion: "read-version-1",
  jobs: [{ jobId: "job-1", requestId: "request-1", status: "RUNNING" as const, createdAt: "2026-12-12T17:59:00Z", version: 2 }],
};

describe("RecentJobsScreen", () => {
  it("does not request until the authenticated caller explicitly refreshes", () => {
    const listJobs = vi.fn();
    render(<RecentJobsScreen client={null} />);

    expect(screen.getByRole("status").textContent).toContain("No request was sent");
    expect(screen.getByRole("button", { name: "Refresh recent jobs" }).hasAttribute("disabled")).toBe(true);
    expect(listJobs).not.toHaveBeenCalled();
  });

  it("renders the exact caller-scoped snapshot and empty state after a valid read", async () => {
    const listJobs = vi.fn().mockResolvedValue(observed);
    const { rerender } = render(<RecentJobsScreen client={{ listJobs } as unknown as CanonicalJobListReadClient} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));

    expect(await screen.findByRole("table", { name: "Jobs in the observed caller-scoped snapshot" })).toBeTruthy();
    expect(screen.getByText("job-1")).toBeTruthy();
    expect(screen.getByText("request-1")).toBeTruthy();
    expect(screen.getByText("RUNNING")).toBeTruthy();
    expect(screen.getByText("read-version-1")).toBeTruthy();
    const observedAt = screen.getByRole("status").querySelector("time");
    expect(observedAt?.className).toBe("media-recent-jobs__observed-at");
    expect(observedAt?.textContent).toBe(observed.observedAt);
    expect(observedAt?.getAttribute("datetime")).toBe(observed.observedAt);
    expect(listJobs).toHaveBeenCalledWith(expect.objectContaining({ limit: 50, signal: expect.any(AbortSignal) }));

    const emptyClient = { listJobs: vi.fn().mockResolvedValue({ ...observed, jobs: [] }) } as unknown as CanonicalJobListReadClient;
    rerender(<RecentJobsScreen client={emptyClient} />);
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByText("No jobs were observed in this snapshot.")).toBeTruthy();
  });

  it("hides previously observed rows after a denied refresh", async () => {
    const error = Object.assign(new Error("forbidden"), { statusCode: 403 });
    const listJobs = vi.fn().mockResolvedValueOnce(observed).mockRejectedValueOnce(error);
    const client = { listJobs } as unknown as CanonicalJobListReadClient;
    render(<RecentJobsScreen client={client} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    await screen.findByRole("table", { name: "Jobs in the observed caller-scoped snapshot" });
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));

    expect(await screen.findByText("Current job-list access was denied. No prior rows are shown.")).toBeTruthy();
    expect(screen.queryByRole("table")).toBeNull();
    expect(screen.queryByText("job-1")).toBeNull();
  });

  it("keeps transport and malformed-result failures unknown", async () => {
    const client = { listJobs: vi.fn().mockRejectedValue(new Error("host unavailable")) } as unknown as CanonicalJobListReadClient;
    render(<RecentJobsScreen client={client} />);
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));

    expect(await screen.findByText("The job-list observation is unavailable or invalid. No prior rows are shown.")).toBeTruthy();
    expect(screen.queryByRole("table")).toBeNull();
  });

  it("shows only a safe HTTP status for failed reads, not the server error body", async () => {
    const client = { listJobs: vi.fn().mockRejectedValue(Object.assign(new Error("sensitive server detail"), { statusCode: 503 })) } as unknown as CanonicalJobListReadClient;
    render(<RecentJobsScreen client={client} />);
    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));

    expect(await screen.findByText("The job-list observation is unavailable or invalid (HTTP 503). No prior rows are shown.")).toBeTruthy();
    expect(screen.queryByText("sensitive server detail")).toBeNull();
  });

  it("aborts a pending read when the user cancels", async () => {
    let signal: AbortSignal | undefined;
    let resolveRead: ((value: typeof observed) => void) | undefined;
    const client = {
      listJobs: vi.fn(({ signal: nextSignal }: { signal: AbortSignal }) => {
        signal = nextSignal;
        return new Promise<typeof observed>((resolve) => { resolveRead = resolve; });
      }),
    } as unknown as CanonicalJobListReadClient;
    render(<RecentJobsScreen client={client} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh recent jobs" }));
    expect(await screen.findByRole("button", { name: "Cancel read" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Cancel read" }));
    await waitFor(() => expect(signal?.aborted).toBe(true));
    resolveRead?.(observed);
    expect(screen.queryByRole("table")).toBeNull();
    expect(screen.getByRole("button", { name: "Refresh recent jobs" }).hasAttribute("disabled")).toBe(false);
  });
});
