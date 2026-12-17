import { describe, expect, it, vi } from "vitest";
import { createStudioAnimationPort } from "../src/dev-animation-port";
import { isAllowedMediaStudioRequest } from "../src/route-policy";

describe("Studio animation transport", () => {
  it("uses the current bearer for each exact operation and preserves uncertain writes", async () => {
    const token = vi.fn().mockResolvedValueOnce("first").mockResolvedValueOnce("second");
    const fetcher = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({ scope: "DEV_ONLY" })))
      .mockRejectedValueOnce(new Error("connection lost"));
    const read = vi.fn();
    const port = createStudioAnimationPort(token, "tenant-a", read, fetcher);
    await expect(port.getStatus()).resolves.toEqual({ status: 200, body: { scope: "DEV_ONLY" } });
    await expect(port.render({ requestId: "request-1", spec: {} })).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN", status: 0 });
    expect(fetcher).toHaveBeenCalledTimes(2);
    expect(fetcher.mock.calls[0]?.[1].headers).toMatchObject({ Authorization: "Bearer first", "X-Tenant-ID": "tenant-a" });
    expect(fetcher.mock.calls[1]?.[1].headers).toMatchObject({ Authorization: "Bearer second" });
    expect(port.readArtifactContent).toBe(read);
    expect(() => port.reopen?.("../bad")).toThrow();
  });

  it("denies missing identity and limits the proxy to exact animation routes", async () => {
    const fetcher = vi.fn();
    const port = createStudioAnimationPort(() => null, "tenant-a", vi.fn(), fetcher);
    await expect(port.getStatus()).rejects.toMatchObject({ code: "CALLER_CONTEXT_UNAVAILABLE" });
    expect(fetcher).not.toHaveBeenCalled();
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/animations/status")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/animations/renders")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/animations/renders/render-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/animations/status")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/animations/renders/render-1?extra=1")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/animations/renders/a%2Fb")).toBe(false);
  });
});
