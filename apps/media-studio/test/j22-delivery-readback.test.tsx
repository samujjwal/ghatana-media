// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DevExportResult } from "@audio-video/client/dev-render-export";
import { J22DeliveryReadback } from "../src/j22-delivery-readback";

const published = { artifactId: "artifact-a", versionId: "version-a", digest: "sha256:" + "a".repeat(64) };
const receipt: DevExportResult = {
  scope: "DEV_ONLY", requestId: "delivery-a", artifactId: "artifact-a", artifactVersionId: "version-a",
  artifactDigest: "a".repeat(64), destinationId: "dev-http-receiver", status: "DESTINATION_CONFIRMED",
  acknowledgedBytes: 1024, destinationConfirmed: true, destinationReceiptRef: "signed-receipt-a",
  ackState: "DELIVERED", failure: null, destinationReceivedBytes: 1024, replayed: false, httpStatus: 200,
};
afterEach(cleanup);

function inspect() {
  fireEvent.change(screen.getByLabelText("Delivery request ID"), { target: { value: "delivery-a" } });
  fireEvent.click(screen.getByRole("button", { name: "Read delivery acknowledgment" }));
}

describe("J22 published-version delivery readback", () => {
  it("reads only on explicit action and displays the exact version and verified receipt", async () => {
    const read = vi.fn(async () => receipt);
    render(<J22DeliveryReadback read={read} {...published} />);
    expect(read).not.toHaveBeenCalled();
    inspect();
    await screen.findByText("Delivered with verified destination receipt.");
    expect(read).toHaveBeenCalledExactlyOnceWith("delivery-a", expect.any(AbortSignal));
    expect(screen.getByText("signed-receipt-a")).toBeTruthy();
    expect(screen.getAllByText("artifact-a / version-a")).toHaveLength(2);
  });

  it("withholds confirmation for another version or an unreported ACK", async () => {
    const read = vi.fn(async () => ({ ...receipt, artifactVersionId: "version-b" }));
    const { rerender } = render(<J22DeliveryReadback read={read} {...published} />);
    inspect();
    await screen.findByText(/Delivery could not be confirmed for this exact version/u);
    expect(screen.queryByText("signed-receipt-a")).toBeNull();
    const unknown = vi.fn(async () => ({ ...receipt, ackState: undefined }));
    rerender(<J22DeliveryReadback read={unknown} {...published} />);
    inspect();
    await screen.findByText("Delivery is not confirmed.");
    expect(screen.queryByText("signed-receipt-a")).toBeNull();
  });

  it("drops a response when the published version changes during the read", async () => {
    let complete!: (value: DevExportResult) => void;
    const read = vi.fn((_id: string, _signal?: AbortSignal) => new Promise<DevExportResult>((resolve) => { complete = resolve; }));
    const { rerender } = render(<J22DeliveryReadback read={read} {...published} />);
    inspect();
    const signal = read.mock.calls[0]?.[1] as AbortSignal | undefined;
    rerender(<J22DeliveryReadback read={read} artifactId="artifact-a" versionId="version-b" digest={published.digest} />);
    expect(signal?.aborted).toBe(true);
    complete(receipt);
    expect(screen.queryByText("signed-receipt-a")).toBeNull();
  });

  it("withholds a receipt for matching IDs with a different digest", async () => {
    const read = vi.fn(async () => ({ ...receipt, artifactDigest: "b".repeat(64) }));
    render(<J22DeliveryReadback read={read} {...published} />);
    inspect();
    await screen.findByText(/Delivery could not be confirmed for this exact version/u);
    expect(screen.queryByText("signed-receipt-a")).toBeNull();
  });

  it("withholds confirmation when the destination reports a different byte count", async () => {
    render(<J22DeliveryReadback read={vi.fn(async () => ({ ...receipt, destinationReceivedBytes: 512 }))} {...published} />);
    inspect();
    await screen.findByText("Delivery is not confirmed.");
    expect(screen.queryByText("signed-receipt-a")).toBeNull();
  });
});
