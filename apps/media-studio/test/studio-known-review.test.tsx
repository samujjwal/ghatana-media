// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { StudioKnownReview } from "../src/studio-known-review";

const sha = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
const review = {
  scope: "DEV_ONLY", reviewCaseId: "case-a", caseRevision: 2, currentness: "CURRENT",
  subject: { kind: "ARTIFACT_VERSION", reference: "artifact_version:artifact-a@version-a" },
  reviewState: { status: "NO_DECISION", establishesApproval: false, humanReviewApproval: false },
  records: [], assignments: [],
};
const token = async () => "reviewer-token";
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it("reads an assigned case's exact content through case authority and drops it on denied refresh", async () => {
  const originalCrypto = crypto;
  const digestBytes = Uint8Array.from(sha.match(/../gu)!, part => parseInt(part, 16));
  vi.stubGlobal("crypto", { randomUUID: () => originalCrypto.randomUUID(),
    subtle: { digest: vi.fn(async () => digestBytes.buffer) } });
  const revoke = vi.fn();
  class PreviewURL extends URL {
    static createObjectURL = vi.fn(() => "blob:review-subject");
    static revokeObjectURL = revoke;
  }
  vi.stubGlobal("URL", PreviewURL);
  let denied = false;
  const fetchImpl = vi.fn(async (path: string, init?: RequestInit) => {
    if (path === "/dev/v1/reviews/case-a/content") {
      expect(new Headers(init?.headers).get("Authorization")).toBe("Bearer reviewer-token");
      expect(new Headers(init?.headers).get("X-Tenant-ID")).toBe("tenant-a");
      expect(init?.redirect).toBe("error");
      return { status: 200, headers: new Headers({ ETag: `"sha256:${sha}"`, "Content-Type": "video/mp4", "Content-Length": "3" }),
        body: new ReadableStream({ start(controller) { controller.enqueue(new Uint8Array([1, 2, 3])); controller.close(); } }) } as Response;
    }
    if (path === "/dev/v1/reviews/case-a") {
      return { status: denied ? 403 : 200, ok: !denied,
        json: async () => denied ? { error: { code: "REVIEW_DENIED", message: "Denied" } } : review } as Response;
    }
    throw new Error("Unexpected route");
  });
  vi.stubGlobal("fetch", fetchImpl);
  render(<StudioKnownReview getAccessToken={token} tenantId="tenant-a" principalId="reviewer-a" />);
  fireEvent.change(screen.getByLabelText("Known review case ID"), { target: { value: "case-a" } });
  fireEvent.click(screen.getByRole("button", { name: "Reopen known review case" }));
  const load = await screen.findByRole("button", { name: "Load verified review subject" });
  fireEvent.click(load);
  expect(await screen.findByLabelText("Review subject video")).toBeTruthy();
  expect(fetchImpl.mock.calls.map(([path]) => path)).toEqual(["/dev/v1/reviews/case-a", "/dev/v1/reviews/case-a/content"]);
  denied = true;
  fireEvent.click(screen.getByRole("button", { name: "Re-read review case" }));
  await waitFor(() => expect(screen.queryByLabelText("Review subject video")).toBeNull());
  expect(revoke).toHaveBeenCalledWith("blob:review-subject");
});

it("does not display content when the host digest does not match the bytes", async () => {
  const originalCrypto = crypto;
  vi.stubGlobal("crypto", { randomUUID: () => originalCrypto.randomUUID(),
    subtle: { digest: async () => new Uint8Array(32).buffer } });
  vi.stubGlobal("fetch", vi.fn(async (path: string) => path.endsWith("/content")
    ? { status: 200, headers: new Headers({ ETag: `"sha256:${sha}"`, "Content-Type": "image/png" }),
      body: new ReadableStream({ start(controller) { controller.enqueue(new Uint8Array([1, 2, 3])); controller.close(); } }) } as Response
    : { status: 200, ok: true, json: async () => review } as Response));
  render(<StudioKnownReview getAccessToken={token} tenantId="tenant-a" principalId="reviewer-a" />);
  fireEvent.change(screen.getByLabelText("Known review case ID"), { target: { value: "case-a" } });
  fireEvent.click(screen.getByRole("button", { name: "Reopen known review case" }));
  fireEvent.click(await screen.findByRole("button", { name: "Load verified review subject" }));
  expect(await screen.findByText(/exact review subject could not be read and verified/u)).toBeTruthy();
  expect(screen.queryByAltText("Review subject")).toBeNull();
});
