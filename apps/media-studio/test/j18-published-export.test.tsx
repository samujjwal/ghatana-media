// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MediaClientError } from "@audio-video/client/http-core";
import type { DevExportRequest, DevExportResult } from "@audio-video/client/dev-render-export";
import { J18PublishedExport, type StudioExportClient } from "../src/j18-published-export";

const digest = "a".repeat(64);
const props = { tenant: "tenant-a", principal: "owner-a", project: "project-a", revision: "revision-a",
  artifactId: "artifact-a", versionId: "version-a", digest };
function receipt(request: DevExportRequest, extra: Partial<DevExportResult> = {}): DevExportResult {
  return { ...request, scope: "DEV_ONLY", artifactDigest: `sha256:${digest}`, status: "DESTINATION_CONFIRMED",
    acknowledgedBytes: 12, destinationConfirmed: true, destinationReceiptRef: "receipt-a", replayed: false,
    httpStatus: 201, ackState: "DELIVERED", destinationReceivedBytes: 12, ...extra };
}
function setup() {
  const createExport = vi.fn(async (r: DevExportRequest) => receipt(r));
  const getExport = vi.fn<(id: string) => Promise<DevExportResult>>();
  return { createExport, getExport, client: { createExport, getExport } as unknown as StudioExportClient };
}
function submit() {
  fireEvent.change(screen.getByLabelText("Destination ID"), { target: { value: "destination-a" } });
  fireEvent.click(screen.getByRole("button", { name: "Request export" }));
}
afterEach(() => { cleanup(); sessionStorage.clear(); });

describe("published J18 export", () => {
  it("requires an explicit destination and binds the receipt to the exact published version", async () => {
    const h = setup();
    render(<J18PublishedExport {...props} client={h.client} />);
    expect(h.createExport).not.toHaveBeenCalled();
    expect((screen.getByRole("button", { name: "Request export" }) as HTMLButtonElement).disabled).toBe(true);
    submit();
    await screen.findByText(/Delivered with destination receipt receipt-a/u);
    expect(h.createExport).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ artifactId: "artifact-a",
      artifactVersionId: "version-a", destinationId: "destination-a" }), expect.any(AbortSignal));
  });

  it("reconciles a lost response after remount without submitting another export", async () => {
    const h = setup();
    h.createExport.mockRejectedValueOnce(new Error("connection lost"));
    const view = render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/is unconfirmed/u);
    const request = h.createExport.mock.calls[0]![0];
    view.unmount();
    h.getExport.mockResolvedValue(receipt(request));
    render(<J18PublishedExport {...props} client={h.client} />);
    fireEvent.click(screen.getByRole("button", { name: "Read export outcome" }));
    await screen.findByText(/Delivered with destination receipt/u);
    expect(h.getExport).toHaveBeenCalledExactlyOnceWith(request.requestId, expect.any(AbortSignal));
    expect(h.createExport).toHaveBeenCalledTimes(1);
  });

  it("requires readback and explicit action before retrying the same missing request", async () => {
    const h = setup();
    h.createExport.mockRejectedValueOnce(new Error("connection lost"));
    render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/is unconfirmed/u);
    const request = h.createExport.mock.calls[0]![0];
    expect(screen.queryByRole("button", { name: /Reconcile or resume/u })).toBeNull();
    h.getExport.mockRejectedValueOnce(new MediaClientError({ code: "EXPORT_NOT_FOUND" } as never, 404));
    fireEvent.click(screen.getByRole("button", { name: "Read export outcome" }));
    const resume = await screen.findByRole("button", { name: /Reconcile or resume/u });
    expect(h.createExport).toHaveBeenCalledTimes(1);
    fireEvent.click(resume);
    await screen.findByText(/Delivered with destination receipt/u);
    expect(h.createExport).toHaveBeenLastCalledWith(request, expect.any(AbortSignal));
  });

  it("keeps the same marker when resumption is denied and never offers retry on a generic read failure", async () => {
    const h = setup();
    h.createExport.mockRejectedValueOnce(new Error("connection lost"));
    render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/is unconfirmed/u);
    const request = h.createExport.mock.calls[0]![0];
    h.getExport.mockRejectedValueOnce(new MediaClientError({ code: "OTHER_NOT_FOUND" } as never, 404));
    fireEvent.click(screen.getByRole("button", { name: "Read export outcome" }));
    await waitFor(() => expect(h.getExport).toHaveBeenCalledTimes(1));
    expect(screen.queryByRole("button", { name: /Reconcile or resume/u })).toBeNull();
    h.getExport.mockResolvedValueOnce(receipt(request, { status: "OUTCOME_UNKNOWN", destinationConfirmed: false,
      destinationReceiptRef: null, ackState: "UNKNOWN" }));
    fireEvent.click(screen.getByRole("button", { name: "Read export outcome" }));
    const resume = await screen.findByRole("button", { name: /Reconcile or resume/u });
    h.createExport.mockRejectedValueOnce(new MediaClientError({ code: "EXPORT_RIGHTS_NOT_ADMITTED" } as never, 403));
    fireEvent.click(resume);
    await screen.findByText(/existing export remains unconfirmed/u);
    expect(h.createExport).toHaveBeenLastCalledWith(request, expect.any(AbortSignal));
    expect(sessionStorage.length).toBe(2);
  });

  it("reuses an earlier destination request and permits a different destination after confirmation", async () => {
    const h = setup();
    render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/Delivered with destination receipt/u);
    const first = h.createExport.mock.calls[0]![0];
    h.getExport.mockResolvedValue(receipt(first));
    fireEvent.click(screen.getByRole("button", { name: "Export to another destination" }));
    submit();
    await screen.findByText(/Delivered with destination receipt/u);
    expect(h.getExport).toHaveBeenCalledExactlyOnceWith(first.requestId, expect.any(AbortSignal));
    expect(h.createExport).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole("button", { name: "Export to another destination" }));
    fireEvent.change(screen.getByLabelText("Destination ID"), { target: { value: "destination-b" } });
    fireEvent.click(screen.getByRole("button", { name: "Request export" }));
    await waitFor(() => expect(h.createExport).toHaveBeenCalledTimes(2));
    expect(h.createExport.mock.calls[1]![0]).toMatchObject({ destinationId: "destination-b", artifactId: "artifact-a" });
  });

  it("does not claim delivery for a mismatched or unacknowledged result", async () => {
    const h = setup();
    h.createExport.mockImplementationOnce(async r => receipt(r, { artifactDigest: "b".repeat(64) }));
    render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/is unconfirmed/u);
    expect(screen.queryByText(/Delivered with destination receipt/u)).toBeNull();
    const request = h.createExport.mock.calls[0]![0];
    h.getExport.mockResolvedValue(receipt(request, { ackState: "UNKNOWN" }));
    fireEvent.click(screen.getByRole("button", { name: "Read export outcome" }));
    await screen.findByText(/Delivery is not confirmed/u);
  });

  it("allows correction after an explicit host denial", async () => {
    const h = setup();
    h.createExport.mockRejectedValueOnce(new MediaClientError({ message: "denied" } as never, 403));
    render(<J18PublishedExport {...props} client={h.client} />);
    submit();
    await screen.findByText(/Export was rejected by the host/u);
    await waitFor(() => expect(screen.getByRole("button", { name: "Request export" })).toBeTruthy());
    expect(sessionStorage.length).toBe(0);
    expect(h.getExport).not.toHaveBeenCalled();
  });
});
