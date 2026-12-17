// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { createStudioCreativeOutputsPort } from "../src/dev-creative-outputs-port";
import { StudioCreativeOutputs } from "../src/studio-creative-outputs";

const identity = { tenantId: "tenant", principalId: "principal", workspaceId: "workspace" };
const context = { scope: "DEV_ONLY", tenantId: "tenant", principalId: "principal", selectedAuthorizedWorkspaceId: "workspace" };
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

describe("Studio creative outputs", () => {
  it("uses the same verified bearer for each allowlisted operation and preserves unknown writes", async () => {
    const token = vi.fn().mockResolvedValueOnce("one").mockResolvedValueOnce("two").mockResolvedValueOnce("three").mockResolvedValueOnce("four");
    const fetcher = vi.fn(async (path: RequestInfo | URL, init?: RequestInit) => {
      if (path === "/dev/v1/context") return json(context);
      if (path === "/dev/v1/creative-outputs/simulations") throw new Error("lost response");
      return json({ path, method: init?.method }, 201);
    });
    const port = createStudioCreativeOutputsPort({ ...identity, getAccessToken: token, fetcher });
    await port.repairAudio({ requestId: "r", source: { artifactId: "audio", artifactVersionId: "v1" }, profile: { threshold: 0.2, maxRunFrames: 4 } });
    await expect(port.simulate({ requestId: "s", scenario: {} })).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN", status: 0 });
    await port.exportSpatialGlb({ requestId: "g", rig: {} });
    await port.getOutput("output:1");
    const calls = fetcher.mock.calls;
    expect(calls.map(([path]) => path)).toEqual(["/dev/v1/context", "/dev/v1/creative-outputs/audio-repairs",
      "/dev/v1/context", "/dev/v1/creative-outputs/simulations", "/dev/v1/context", "/dev/v1/creative-outputs/spatial-glb",
      "/dev/v1/context", "/dev/v1/creative-outputs/output%3A1"]);
    expect(calls[0]?.[1]?.headers).toMatchObject({ Authorization: "Bearer one" });
    expect(calls[1]?.[1]?.headers).toMatchObject({ Authorization: "Bearer one", "X-Tenant-ID": "tenant", "X-Principal-Id": "principal" });
    expect(() => port.getOutput("../bad")).toThrow();
  });

  it("blocks mismatched workspace or principal before dispatch and never renders the panel", async () => {
    const fetcher = vi.fn(async (_path: RequestInfo | URL) => json({ ...context, principalId: "other" }));
    vi.stubGlobal("fetch", fetcher);
    render(<StudioCreativeOutputs {...identity} getAccessToken={() => "token"} />);
    await waitFor(() => expect(screen.getByRole("status").textContent).toMatch(/did not confirm/u));
    expect(screen.queryByRole("heading", { name: /creative outputs/iu })).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Retry creative workspace" }));
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(2));
    expect(fetcher.mock.calls.every(([path]) => path === "/dev/v1/context")).toBe(true);
  });

  it("shows the existing panel after verified identity and refuses missing credentials", async () => {
    const fetcher = vi.fn(async () => json(context));
    vi.stubGlobal("fetch", fetcher);
    render(<StudioCreativeOutputs {...identity} getAccessToken={() => "token"} />);
    await waitFor(() => expect(screen.getByRole("heading", { name: /creative outputs/iu })).toBeTruthy());
    const port = createStudioCreativeOutputsPort({ ...identity, getAccessToken: () => null, fetcher });
    await expect(port.getOutput("output")).rejects.toMatchObject({ code: "CALLER_CONTEXT_UNAVAILABLE", status: 401 });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });
});
