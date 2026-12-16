import { runInNewContext } from "node:vm";
import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { OFFLINE_WORKSPACE_KEY, clearForeignOfflineWorkspacePointer, clearOfflineWorkspacePointer, observesOfflineHead, readOfflineWorkspacePointer, restoredRevision, writeOfflineWorkspacePointer, type OfflineWorkspacePointer } from "../src/dev-offline-workspace";

const pointer: OfflineWorkspacePointer = {
  v: 1, principalId: "principal-a", timelineIds: ["main"],
  project: { tenantId: "tenant-a", projectId: "project-a", workspaceId: "w1", ownerPrincipalId: "principal-a", title: "T", headRevisionId: "rev-1" },
};
function memory(initial?: string) {
  const values = new Map<string, string>(initial === undefined ? [] : [[OFFLINE_WORKSPACE_KEY, initial]]);
  return { getItem: (key: string) => values.get(key) ?? null, setItem: (key: string, value: string) => { values.set(key, value); },
    removeItem: (key: string) => { values.delete(key); }, values };
}

describe("offline workspace pointer", () => {
  it("round-trips identifiers only and never anything token-like", () => {
    const storage = memory();
    writeOfflineWorkspacePointer(pointer, storage);
    expect(readOfflineWorkspacePointer(storage)).toEqual(pointer);
    expect(storage.values.get(OFFLINE_WORKSPACE_KEY)).not.toMatch(/eyJ|token|bearer/iu);
  });
  it("locks only the departing owner's restore pointer without removing another owner's pointer", () => {
    const storage = memory();
    writeOfflineWorkspacePointer(pointer, storage);
    const owner = { tenantId: "tenant-a", principalId: "principal-a", workspaceId: "w1" };
    for (const other of [{ ...owner, tenantId: "tenant-b" }, { ...owner, principalId: "principal-b" },
      { ...owner, workspaceId: "w2" }]) {
      clearOfflineWorkspacePointer(other, storage);
      expect(readOfflineWorkspacePointer(storage)).toEqual(pointer);
    }
    clearOfflineWorkspacePointer(owner, storage);
    expect(readOfflineWorkspacePointer(storage)).toBeNull();
    expect(() => clearOfflineWorkspacePointer(owner, { getItem: () => { throw new Error("blocked"); },
      removeItem: () => { throw new Error("blocked"); } })).not.toThrow();
  });
  it("removes a stale restore shortcut when a different verified session starts", () => {
    const storage = memory();
    const owner = { tenantId: "tenant-a", principalId: "principal-a", workspaceId: "w1" };
    writeOfflineWorkspacePointer(pointer, storage);
    clearForeignOfflineWorkspacePointer(owner, storage);
    expect(readOfflineWorkspacePointer(storage)).toEqual(pointer);
    clearForeignOfflineWorkspacePointer({ ...owner, principalId: "principal-b" }, storage);
    expect(readOfflineWorkspacePointer(storage)).toBeNull();
  });
  it.each([
    ["not json", "{"],
    ["wrong version", JSON.stringify({ ...pointer, v: 2 })],
    ["bad head id", JSON.stringify({ ...pointer, project: { ...pointer.project, headRevisionId: "../x" } })],
    ["bad timeline id", JSON.stringify({ ...pointer, timelineIds: ["ok", " "] })],
    ["numeric project id", JSON.stringify({ ...pointer, project: { ...pointer.project, projectId: 17 } })],
    ["numeric timeline id", JSON.stringify({ ...pointer, timelineIds: [17] })],
    ["duplicate timelines", JSON.stringify({ ...pointer, timelineIds: ["main", "main"] })],
    ["missing principal", JSON.stringify({ ...pointer, principalId: "" })],
  ])("ignores a malformed pointer (%s)", (_name, raw) => {
    expect(readOfflineWorkspacePointer(memory(raw))).toBeNull();
  });
  it("drops fields outside the offline metadata projection on write and read", () => {
    const extended = { ...pointer, accessToken: "extra", project: { ...pointer.project, timelineDraft: "extra" } };
    const storage = memory();
    writeOfflineWorkspacePointer(extended, storage);
    expect(JSON.parse(storage.values.get(OFFLINE_WORKSPACE_KEY)!)).toEqual(pointer);
    expect(readOfflineWorkspacePointer(memory(JSON.stringify(extended)))).toEqual(pointer);
  });
  it("tolerates unavailable storage", () => {
    expect(readOfflineWorkspacePointer({ getItem: () => { throw new Error("blocked"); } })).toBeNull();
    expect(() => writeOfflineWorkspacePointer(pointer, { setItem: () => { throw new Error("quota"); } })).not.toThrow();
  });
  it("restores a content-free revision stub for the draft panel", () => {
    const revision = restoredRevision(pointer);
    expect(revision).toMatchObject({ projectId: "project-a", revisionId: "rev-1", timelines: [{ graph: { timelineId: "main", scenes: [], tracks: [], clips: [] } }] });
  });
  it("does not move the last observed head backward when an old mutation receipt replays", () => {
    const alreadyObserved = { ...pointer.project, headRevisionId: "rev-3" };
    const oldReceipt = { ...restoredRevision(pointer), revisionId: "rev-2", parentRevisionId: "rev-1" };
    expect(observesOfflineHead(alreadyObserved, oldReceipt, false)).toBe(false);
    expect(observesOfflineHead(alreadyObserved, { ...oldReceipt, revisionId: "rev-4", parentRevisionId: "rev-3" }, false)).toBe(true);
    expect(observesOfflineHead(alreadyObserved, { ...oldReceipt, revisionId: "rev-7", parentRevisionId: "rev-6" }, true)).toBe(true);
    expect(observesOfflineHead(alreadyObserved, { ...oldReceipt, tenantId: "tenant-b" }, true)).toBe(false);
  });
});

describe("offline app-shell worker", () => {
  const worker = readFileSync(new URL("../public/dev-offline-sw.js", import.meta.url), "utf8");
  it("bypasses PKCE and sensitive reads and caches only public shell responses", async () => {
    const origin = "http://127.0.0.1:4178";
    const stored: string[] = [];
    let listener!: (event: unknown) => void;
    let cacheControl = "public";
    runInNewContext(worker, {
      URL,
      self: { location: { origin }, addEventListener(name: string, handler: typeof listener) {
        if (name === "fetch") listener = handler;
      } },
      fetch: async () => new Response("shell", { headers: { "Cache-Control": cacheControl } }),
      caches: { open: async () => ({ put: async (request: Request) => { stored.push(request.url); } }) },
    });
    const request = (path: string, destination: string, headers = new Headers()) => {
      let response: Promise<Response> | undefined;
      listener({ request: { method: "GET", url: origin + path, destination, headers,
        mode: destination === "document" ? "navigate" : "same-origin" },
        respondWith(value: Promise<Response>) { response = value; } });
      return response;
    };
    expect(request("/dev-project-timeline.html?code=one&state=two", "document")).toBeUndefined();
    expect(request("/issuer/.well-known/openid-configuration", "")).toBeUndefined();
    expect(request("/issuer/authorize", "document")).toBeUndefined();
    expect(request("/api/v1/sensitive", "script")).toBeUndefined();
    expect(request("/module.js", "script", new Headers({ Authorization: "Bearer test" }))).toBeUndefined();
    await request("/dev-project-timeline.html", "document");
    await request("/module.js?v=abc", "script");
    cacheControl = "private, no-store";
    await request("/private.js", "script");
    expect(stored).toEqual([origin + "/dev-project-timeline.html", origin + "/module.js?v=abc"]);
  });

  it("never caches host routes and only serves cached copies when the network fails", () => {
    expect(worker).toMatch(/startsWith\("\/dev\/v1"\)/u);
    expect(worker).toMatch(/startsWith\("\/api\/"\)/u);
    expect(worker).toMatch(/request\.method !== "GET"/u);
    expect(worker.indexOf("await fetch(request)")).toBeLessThan(worker.indexOf("cache.match"));
  });
});
