import { describe, expect, it, vi } from "vitest";
import { MediaWorkspaceContextClient } from "./workspace-context.js";

describe("PXD-293 workspace selection adapter", () => {
  it("sends only the exact workspace selection with the bearer and verified tenant assertion", async () => {
    const fetcher = vi.fn(function (this: unknown, _input: RequestInfo | URL, _init?: RequestInit) {
      expect(this).toBe(globalThis);
      return Promise.resolve(new Response(null, { status: 204 }));
    });
    await new MediaWorkspaceContextClient(fetcher as unknown as typeof fetch).confirmWorkspaceSelection({ accessToken: "bearer-token", verifiedTenantId: "tenant-a", workspaceId: "workspace-a" });
    expect(fetcher).toHaveBeenCalledWith("/api/v1/workspace-context", expect.objectContaining({ method: "PUT", credentials: "omit", cache: "no-store", redirect: "error", body: JSON.stringify({ workspaceId: "workspace-a" }) }));
    const init = fetcher.mock.calls[0]?.[1];
    expect(new Headers(init?.headers).get("Authorization")).toBe("Bearer bearer-token");
    expect(new Headers(init?.headers).get("X-Tenant-Id")).toBe("tenant-a");
  });
  it("keeps denial and unknown outcomes distinct", async () => {
    const request = { accessToken: "token", verifiedTenantId: "tenant-a", workspaceId: "workspace-a" };
    const denied = new MediaWorkspaceContextClient(async () => new Response(null, { status: 403 }));
    await expect(denied.confirmWorkspaceSelection(request)).rejects.toMatchObject({ outcome: "DENIED" });
    const unknown = new MediaWorkspaceContextClient(async () => new Response(null, { status: 503 }));
    await expect(unknown.confirmWorkspaceSelection(request)).rejects.toMatchObject({ outcome: "UNKNOWN" });
  });
});
