// @vitest-environment node
import { IDBFactory } from "fake-indexeddb";
import { describe, expect, it, vi } from "vitest";
import { MediaDevProjectTimelineError, type DevProjectRead, type DevProjectRevision, type DevRevisionRead } from "@audio-video/client/dev-project-timeline";
import { OfflineDraftKeyCustody, OfflineDraftKeyCustodyError, offlineDraftKeyId } from "./offlineDraftKeyCustody";
import { OfflineTimelineDrafts, isConnectivityFailure, type OfflineDraftsPort } from "./offlineTimelineDrafts";

const scope = { tenantId: "tenant-a", principalId: "principal-a", projectId: "project-a" };
const SECRET = "scene-super-secret-marker";
const EDITS = [{ type: "addScene", sceneId: SECRET, order: 1 }] as const;

function read(head: string): DevProjectRead {
  return { scope: "DEV_ONLY", project: { tenantId: "tenant-a", projectId: "project-a", headRevisionId: head },
    currentRevision: { tenantId: "tenant-a", projectId: "project-a", revisionId: head, timelines: [] } } as unknown as DevProjectRead;
}
function revisionRead(id: string, parent: string): never {
  return { scope: "DEV_ONLY", revision: { tenantId: "tenant-a", projectId: "project-a", revisionId: id, parentRevisionId: parent, timelines: [] } } as never;
}
function fixture(overrides: Partial<{ head: string }> = {}) {
  let head = overrides.head ?? "rev-1";
  const calls = { edit: [] as unknown[] };
  const port = {
    getProject: vi.fn(async () => read(head)),
    editTimeline: vi.fn(async (_p: string, _t: string, request: { expectedHeadRevisionId: string }) => {
      calls.edit.push(request);
      return revisionRead(request.expectedHeadRevisionId === "rev-2" ? "rev-3" : "rev-2", request.expectedHeadRevisionId);
    }),
  };
  let n = 0;
  return { port, calls, setHead: (value: string) => { head = value; }, newId: () => `id-${++n}` };
}
const open = (indexedDB: IDBFactory, port: OfflineDraftsPort, newId?: () => string, s = scope) =>
  OfflineTimelineDrafts.open({ scope: s, port, indexedDB, newId });

async function rawStoreBytes(factory: IDBFactory): Promise<string> {
  const names = (await factory.databases()).map((db) => db.name!).filter((name) => name.startsWith("ghatana-media-offline-drafts"));
  let all = "";
  for (const name of names) {
    const db = await new Promise<IDBDatabase>((resolve, reject) => { const r = factory.open(name); r.onsuccess = () => resolve(r.result); r.onerror = () => reject(r.error); });
    for (const storeName of Array.from(db.objectStoreNames)) {
      const rows = await new Promise<unknown[]>((resolve) => { const r = db.transaction(storeName).objectStore(storeName).getAll(); r.onsuccess = () => resolve(r.result); });
      for (const row of rows) {
        const record = row as Record<string, unknown>;
        all += JSON.stringify(record, (_k, v) => v instanceof ArrayBuffer ? Buffer.from(v).toString("latin1") : ArrayBuffer.isView(v) ? Buffer.from(v.buffer as ArrayBuffer).toString("latin1") : v);
      }
    }
    db.close();
  }
  return all;
}

describe("offline key custody", () => {
  it("keeps the original key scope across asynchronous creation and lookup", async () => {
    const custody = new OfflineDraftKeyCustody({ indexedDB: new IDBFactory() });
    const mutable = { ...scope };
    const pending = custody.getOrCreate(mutable);
    mutable.principalId = "principal-b";
    const original = await pending;
    expect(await custody.get(mutable)).toBeUndefined();
    const lookup = { ...scope };
    const reading = custody.get(lookup);
    lookup.projectId = "project-b";
    const restored = await reading;
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const sealed = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, original, new Uint8Array([42]));
    expect(new Uint8Array(await crypto.subtle.decrypt({ name: "AES-GCM", iv }, restored!, sealed))).toEqual(new Uint8Array([42]));
  });

  it("concurrent first opens all use the key committed by the winning tab", async () => {
    const indexedDB = new IDBFactory();
    const keys = await Promise.all(Array.from({ length: 8 }, () =>
      new OfflineDraftKeyCustody({ indexedDB }).getOrCreate(scope)));
    const stored = await new OfflineDraftKeyCustody({ indexedDB }).get(scope);
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const sealed = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, stored!, new Uint8Array([7]));
    for (const key of keys) {
      expect(new Uint8Array(await crypto.subtle.decrypt({ name: "AES-GCM", iv }, key, sealed))[0]).toBe(7);
    }
  });

  it("refuses unsafe generated keys before they can be persisted or returned", async () => {
    const algorithm = { name: "AES-GCM", length: 256 };
    for (const unsafe of [
      await crypto.subtle.generateKey(algorithm, true, ["encrypt", "decrypt"]),
      { algorithm, extractable: false, type: "secret", usages: ["encrypt", "decrypt"] },
    ]) {
      const indexedDB = new IDBFactory();
      const custody = new OfflineDraftKeyCustody({ indexedDB,
        crypto: { subtle: { generateKey: async () => unsafe } } as unknown as Crypto });
      await expect(custody.getOrCreate(scope)).rejects.toMatchObject({ code: "KEY_INVALID" });
      expect(await new OfflineDraftKeyCustody({ indexedDB }).get(scope)).toBeUndefined();
    }
  });

  it("generates a non-extractable AES-GCM key per scope and reuses it", async () => {
    const idb = new IDBFactory();
    const custody = new OfflineDraftKeyCustody({ indexedDB: idb });
    const key = await custody.getOrCreate(scope);
    expect(key.algorithm.name).toBe("AES-GCM");
    expect((key.algorithm as KeyAlgorithm & { length?: number }).length).toBe(256);
    expect([...key.usages].sort()).toEqual(["decrypt", "encrypt"]);
    expect(key.extractable).toBe(false);
    await expect(globalThis.crypto.subtle.exportKey("raw", key)).rejects.toBeTruthy();
    const again = await new OfflineDraftKeyCustody({ indexedDB: idb }).getOrCreate(scope);
    // Same persisted key material: ciphertext from one decrypts with the other.
    const iv = new Uint8Array(12);
    const sealed = await globalThis.crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, new TextEncoder().encode("x"));
    expect(new Uint8Array(await globalThis.crypto.subtle.decrypt({ name: "AES-GCM", iv }, again, sealed))[0]).toBe(120);
  });

  it("gives another principal, tenant or project a different key and denies a forged scope record", async () => {
    const idb = new IDBFactory();
    const custody = new OfflineDraftKeyCustody({ indexedDB: idb });
    const a = await custody.getOrCreate(scope);
    const other = await custody.getOrCreate({ ...scope, principalId: "principal-b" });
    const iv = new Uint8Array(12);
    const sealed = await globalThis.crypto.subtle.encrypt({ name: "AES-GCM", iv }, a, new Uint8Array([1]));
    await expect(globalThis.crypto.subtle.decrypt({ name: "AES-GCM", iv }, other, sealed)).rejects.toBeTruthy();
    expect(await custody.get({ ...scope, tenantId: "tenant-z" })).toBeUndefined();
    // Tamper: relabel the stored record's principal; the exact scope check must refuse it.
    const db = await new Promise<IDBDatabase>((resolve) => { const r = idb.open("ghatana-media-offline-draft-keys-v1"); r.onsuccess = () => resolve(r.result); });
    await new Promise<void>((resolve) => {
      const tx = db.transaction("keys", "readwrite"); const store = tx.objectStore("keys");
      const get = store.getAll(); get.onsuccess = () => { for (const row of get.result) if (row.principalId === "principal-b") store.put({ ...row, principalId: "principal-a-forged" }); };
      tx.oncomplete = () => resolve();
    });
    db.close();
    await expect(new OfflineDraftKeyCustody({ indexedDB: idb }).get({ ...scope, principalId: "principal-b" }))
      .rejects.toMatchObject({ code: "KEY_SCOPE_MISMATCH" });
    await expect(custody.getOrCreate({ ...scope, tenantId: " " })).rejects.toBeInstanceOf(OfflineDraftKeyCustodyError);
  });

  it("refuses persisted AES-GCM keys with weaker size or broader/missing usages", async () => {
    for (const testCase of [
      { length: 128, usages: ["encrypt", "decrypt"] as KeyUsage[] },
      { length: 256, usages: ["encrypt"] as KeyUsage[] },
      { length: 256, usages: ["encrypt", "decrypt", "wrapKey"] as KeyUsage[] },
    ]) {
      const idb = new IDBFactory();
      const custody = new OfflineDraftKeyCustody({ indexedDB: idb });
      await custody.getOrCreate(scope); // initialize the scoped store
      const key = await globalThis.crypto.subtle.generateKey(
        { name: "AES-GCM", length: testCase.length }, false, testCase.usages);
      const db = await new Promise<IDBDatabase>((resolve, reject) => {
        const request = idb.open("ghatana-media-offline-draft-keys-v1");
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
      });
      await new Promise<void>((resolve, reject) => {
        const tx = db.transaction("keys", "readwrite");
        tx.objectStore("keys").put({ keyId: offlineDraftKeyId(scope), ...scope, key });
        tx.oncomplete = () => resolve();
        tx.onerror = tx.onabort = () => reject(tx.error);
      });
      db.close();
      await expect(new OfflineDraftKeyCustody({ indexedDB: idb }).get(scope))
        .rejects.toMatchObject({ code: "KEY_INVALID" });
    }
  });
});

describe("offline timeline drafts", () => {
  it("keeps the draft database and replay port bound to the original opening scope", async () => {
    const idb = new IDBFactory();
    const owner = fixture();
    const other = fixture();
    const options = { indexedDB: idb, scope: { ...scope }, port: owner.port, newId: owner.newId };
    const opening = OfflineTimelineDrafts.open(options);
    options.scope.principalId = "principal-b";
    options.scope.projectId = "project-b";
    options.indexedDB = new IDBFactory();
    options.port = other.port;
    const drafts = await opening;
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: EDITS, baseRevisionId: "rev-1" });
    await drafts.review(draft.editId);
    expect(owner.port.getProject).toHaveBeenCalledWith(scope.projectId);
    expect(other.port.getProject).not.toHaveBeenCalled();
    await drafts.close();
    const restored = await open(idb, owner.port);
    expect(await restored.list()).toMatchObject([{ requestId: draft.requestId }]);
    await restored.close();
    const different = await open(idb, other.port, other.newId, options.scope);
    expect(await different.list()).toEqual([]);
    await different.close();
  });

  it("encrypts drafts at rest, restores them after reopen, and sends nothing on capture", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(draft.state).toBe("PENDING");
    expect(f.port.editTimeline).not.toHaveBeenCalled();
    expect(f.port.getProject).not.toHaveBeenCalled();
    const raw = await rawStoreBytes(idb);
    expect(raw).toContain("draft-id-2");
    expect(raw).not.toContain(SECRET);
    await drafts.close();
    const reopened = await open(idb, f.port, f.newId);
    const listed = await reopened.list();
    expect(listed).toHaveLength(1);
    expect(listed[0]).toMatchObject({ baseRevisionId: "rev-1", timelineId: "timeline-main", requestId: draft.requestId, state: "PENDING" });
    expect(JSON.stringify(listed[0]!.edits)).toContain(SECRET);
    expect(f.port.editTimeline).not.toHaveBeenCalled(); // no auto-replay on reopen
  });

  it("denies access to drafts for a different principal or tenant (key and store scope mismatch)", async () => {
    const idb = new IDBFactory(); const f = fixture();
    await (await open(idb, f.port, f.newId)).capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const otherPrincipal = await open(idb, f.port, f.newId, { ...scope, principalId: "principal-b" });
    expect(await otherPrincipal.list()).toEqual([]);
    const otherTenant = await open(idb, f.port, f.newId, { ...scope, tenantId: "tenant-b" });
    expect(await otherTenant.list()).toEqual([]);
    // Destroying the key makes the original drafts permanently unreadable (clearing site data loses drafts by design).
    await new OfflineDraftKeyCustody({ indexedDB: idb }).destroy(scope);
    const afterLoss = await open(idb, f.port, f.newId);
    await expect(afterLoss.list()).rejects.toBeTruthy();
  });

  it("requires explicit review and replays with CAS on the base revision and the draft's requestId", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ headRevisionId: "rev-1", stale: false });
    expect(f.port.editTimeline).not.toHaveBeenCalled(); // review never sends
    const outcome = await drafts.replay(review);
    expect(outcome).toMatchObject({ kind: "APPLIED", revisionId: "rev-2", requestId: draft.requestId, httpStatus: 201 });
    expect(f.calls.edit).toEqual([{ expectedHeadRevisionId: "rev-1", edits: EDITS, requestId: draft.requestId }]);
    expect(await drafts.list()).toEqual([]);
  });

  it("only replays the reviewed draft, never the others", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const first = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const second = await drafts.capture({ timelineId: "timeline-main", edits: [{ type: "removeScene", sceneId: "s2" }], baseRevisionId: "rev-1" });
    await drafts.replay(await drafts.review(first.editId));
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    const rest = await drafts.list();
    expect(rest.map((d) => [d.editId, d.state])).toEqual([[second.editId, "PENDING"]]);
  });

  it("fails closed when the queue changed after review", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const first = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(first.editId);
    await drafts.capture({ timelineId: "timeline-main", edits: [{ type: "removeScene", sceneId: "late" }], baseRevisionId: "rev-1" });
    expect(await drafts.replay(review)).toMatchObject({ kind: "REVIEW_REQUIRED" });
    expect(f.port.editTimeline).not.toHaveBeenCalled();
  });

  it("shows REVISION_CONFLICT with the current head and never auto-merges", async () => {
    const idb = new IDBFactory(); const f = fixture({ head: "rev-9" });
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ stale: true, headRevisionId: "rev-9" });
    const outcome = await drafts.replay(review);
    expect(outcome).toMatchObject({ kind: "REVISION_CONFLICT", baseRevisionId: "rev-1", currentHeadRevisionId: "rev-9" });
    expect(f.port.editTimeline).not.toHaveBeenCalled();
    expect((await drafts.list())[0]).toMatchObject({ state: "CONFLICT", baseRevisionId: "rev-1" });
    // An explicit rebase onto the shown head yields a new pending draft with a new requestId; still nothing is sent.
    const rebased = await drafts.rebaseConflict(draft.editId, "rev-9");
    expect(rebased.requestId).not.toBe(draft.requestId);
    expect(f.port.editTimeline).not.toHaveBeenCalled();
  });

  it("maps a host-side REVISION_CONFLICT (head moved after the preflight read)", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "Project head changed", { currentHeadRevisionId: "rev-5" }));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "REVISION_CONFLICT", currentHeadRevisionId: "rev-5" });
  });

  it("refreshes the current head when a conflict response omits it and never reports the preflight head as current", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.getProject
      .mockResolvedValueOnce(read("rev-1")) // explicit review
      .mockResolvedValueOnce(read("rev-1")) // fresh authorization read
      .mockResolvedValueOnce(read("rev-1")) // CAS preflight
      .mockResolvedValueOnce(read("rev-1")) // pre-effect authorization read
      .mockResolvedValueOnce(read("rev-1")) // post-fence authorization read
      .mockResolvedValueOnce(read("rev-5")); // post-conflict current head
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "Project head changed"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId)))
      .toMatchObject({ kind: "REVISION_CONFLICT", currentHeadRevisionId: "rev-5" });
    expect(f.port.getProject).toHaveBeenCalledTimes(6);
  });

  it("reports an unknown conflict head when the post-conflict refresh fails", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.getProject
      .mockResolvedValueOnce(read("rev-1"))
      .mockResolvedValueOnce(read("rev-1"))
      .mockResolvedValueOnce(read("rev-1"))
      .mockResolvedValueOnce(read("rev-1"))
      .mockResolvedValueOnce(read("rev-1"))
      .mockRejectedValueOnce(new MediaDevProjectTimelineError("TRANSPORT_ERROR", 0, "unavailable"));
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "Project head changed"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId)))
      .toMatchObject({ kind: "REVISION_CONFLICT", currentHeadRevisionId: "unknown" });
  });

  it.each([[401, "AUTH_EXPIRED"], [403, "ACCESS_DENIED"], [404, "PROJECT_UNAVAILABLE"]] as const)(
    "refuses with a typed %i outcome on the fresh authorization read and KEEPS the draft pending", async (status, reason) => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(draft.editId);
    f.port.getProject.mockRejectedValue(new MediaDevProjectTimelineError("FORBIDDEN", status, "denied"));
    const outcome = await drafts.replay(review);
    expect(outcome).toMatchObject({ kind: "REFUSED", status, reason, draftKept: true });
    expect((outcome as { message: string }).message).toMatch(/draft is kept/);
    expect(f.port.editTimeline).not.toHaveBeenCalled();
    expect(await drafts.list()).toMatchObject([{ editId: draft.editId, state: "PENDING", requestId: draft.requestId }]);
    // The user can retry with fresh authorization: the same draft then replays once.
    f.port.getProject.mockImplementation(async () => read("rev-1"));
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "APPLIED", requestId: draft.requestId });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
  });

  it("refuses a 403 returned by the edit itself, keeps the very same draft pending and sends nothing twice", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("FORBIDDEN", 403, "denied"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "REFUSED", status: 403, reason: "ACCESS_DENIED", draftKept: true });
    expect(f.port.editTimeline).toHaveBeenCalledWith("project-a", "timeline-main", {
      expectedHeadRevisionId: "rev-1", edits: EDITS, requestId: draft.requestId,
    });
    const kept = await drafts.list();
    expect(kept).toMatchObject([{ editId: draft.editId, requestId: draft.requestId, baseRevisionId: "rev-1", state: "PENDING" }]);
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "APPLIED" });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(2);
  });

  it("keeps a draft refused by a domain 4xx (REJECTED) instead of discarding it", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("INVALID_REQUEST", 400, "bad"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "REFUSED", status: 400, reason: "REJECTED", draftKept: true });
    expect(await drafts.list()).toHaveLength(1);
  });

  it("keeps the draft retryable when authorization or the head cannot be read", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(draft.editId);
    f.port.getProject.mockRejectedValue(new MediaDevProjectTimelineError("TRANSPORT_ERROR", 0, "down"));
    expect(await drafts.replay(review)).toMatchObject({ kind: "RETRYABLE", reason: "AUTHORIZATION_UNKNOWN" });
    expect((await drafts.list())[0]!.state).toBe("PENDING");
    expect(f.port.editTimeline).not.toHaveBeenCalled();
  });

  it("keeps an unchanged-head unknown unresolved without an exact owner receipt", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost response"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "OUTCOME_UNKNOWN", requestId: draft.requestId });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    // The unchanged head and an inconclusive receipt read do not prove no effect.
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ reconciliation: "OUTCOME_UNKNOWN", stale: false, draft: { state: "OUTCOME_UNKNOWN" } });
    expect("readEditReceipt" in f.port).toBe(false);
    expect(await drafts.replay(review)).toMatchObject({ kind: "REVIEW_REQUIRED" });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    expect(await drafts.list()).toMatchObject([{ editId: draft.editId, requestId: draft.requestId, state: "OUTCOME_UNKNOWN" }]);
  });

  it("reopens a lost-ack draft with the exact encrypted identity and reconciles its receipt without resending", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost response"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });

    expect(await drafts.replay(await drafts.review(draft.editId)))
      .toMatchObject({ kind: "OUTCOME_UNKNOWN", requestId: draft.requestId });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    expect(await drafts.list()).toMatchObject([{
      editId: draft.editId, requestId: draft.requestId, timelineId: "timeline-main",
      baseRevisionId: "rev-1", edits: EDITS, state: "OUTCOME_UNKNOWN",
    }]);
    await drafts.close();

    const receiptLookup = vi.fn(async (_projectId: string, _timelineId: string, request: {
      requestId: string; expectedHeadRevisionId: string; edits: readonly unknown[];
    }) => ({ outcome: "APPLIED" as const, requestId: request.requestId, revisionId: "rev-2" }));
    Object.assign(f.port, { readEditReceipt: receiptLookup });
    const reopened = await open(idb, f.port, f.newId);
    const persisted = await reopened.list();
    expect(persisted).toMatchObject([{
      editId: draft.editId, requestId: draft.requestId, timelineId: "timeline-main",
      baseRevisionId: "rev-1", edits: EDITS, state: "OUTCOME_UNKNOWN",
    }]);

    expect((await reopened.review(draft.editId)).reconciliation).toBe("OUTCOME_UNKNOWN");
    Object.assign(f.port, { getRevision: async () => revisionRead("rev-2", "foreign-parent") });
    expect((await reopened.review(draft.editId)).reconciliation).toBe("OUTCOME_UNKNOWN");
    Object.assign(f.port, { getRevision: async () => revisionRead("rev-2", "rev-1") });
    const review = await reopened.review(draft.editId);

    expect(receiptLookup).toHaveBeenCalledWith("project-a", "timeline-main", {
      requestId: draft.requestId, expectedHeadRevisionId: "rev-1", edits: EDITS,
    });
    expect(review).toMatchObject({ reconciliation: "APPLIED_CONFIRMED", appliedRevisionId: "rev-2" });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    await reopened.acknowledgeApplied(review);
    expect(await reopened.list()).toEqual([]);
    await reopened.close();
  });

  it.each([{ tenantId: "other" }, { projectId: "other" }, { parentRevisionId: "other" },
    { revisionId: "rev-1" }, { revisionId: " " }])("preserves the encrypted draft after a mismatched successor %o", async (patch) => {
    const f = fixture();
    const response = revisionRead("rev-2", "rev-1") as DevRevisionRead;
    f.port.editTimeline.mockResolvedValueOnce({ ...response, revision: { ...response.revision, ...patch } } as never);
    const drafts = await open(new IDBFactory(), f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "OUTCOME_UNKNOWN" });
    expect(await drafts.list()).toEqual([{ ...draft, state: "OUTCOME_UNKNOWN" }]);
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    await drafts.close();
  });

  it("labels REPLAYED only when the owner supplies replayed true", async () => {
    for (const [replayed, expectedKind] of [[true, "REPLAYED"], [false, "APPLIED"], [undefined, "APPLIED"]] as const) {
      const idb = new IDBFactory(); const f = fixture();
      const response = revisionRead("rev-2", "rev-1") as unknown as DevRevisionRead;
      f.port.editTimeline.mockResolvedValueOnce({ ...response, ...(replayed === undefined ? {} : { replayed }) } as never);
      const drafts = await open(idb, f.port, f.newId);
      const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
      const outcome = await drafts.replay(await drafts.review(draft.editId));
      expect(outcome.kind).toBe(expectedKind);
    }
  });

  it("cannot re-arm an unknown draft when the head moved (possibly applied)", async () => {
    const idb = new IDBFactory(); const f = fixture();
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 504, "gateway"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    await drafts.replay(await drafts.review(draft.editId));
    f.setHead("rev-2");
    const review = await drafts.review(draft.editId);
    expect(review.reconciliation).toBe("OUTCOME_UNKNOWN");
    expect(await drafts.replay(review)).toMatchObject({ kind: "REVIEW_REQUIRED" });
  });

  it.each(["rev-1", "rev-2"])("retains the original draft when the receipt reports an identity conflict at %s", async (head) => {
    const f = fixture();
    const readEditReceipt = vi.fn(async (_projectId, _timelineId, request) => ({
      scope: "DEV_ONLY" as const, outcome: "IDEMPOTENCY_CONFLICT" as const, requestId: request.requestId,
    }));
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost response"));
    const drafts = await open(new IDBFactory(), Object.assign(f.port, { readEditReceipt }), f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    await drafts.replay(await drafts.review(draft.editId));
    f.setHead(head);

    const review = await drafts.review(draft.editId);

    expect(readEditReceipt).toHaveBeenLastCalledWith("project-a", "timeline-main", {
      requestId: draft.requestId, expectedHeadRevisionId: draft.baseRevisionId, edits: draft.edits,
    });
    expect(review.reconciliation).toBe("IDEMPOTENCY_CONFLICT");
    expect(review.appliedRevisionId).toBeUndefined();
    await expect(drafts.acknowledgeApplied(review)).rejects.toThrow();
    await expect(drafts.rebase(review)).rejects.toThrow();
    expect(await drafts.replay(review)).toMatchObject({ kind: "REVIEW_REQUIRED" });
    expect(await drafts.list()).toEqual([{ ...draft, state: "OUTCOME_UNKNOWN" }]);
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
  });

  const sceneGraph = (ids: string[]) => ({ timelineId: "timeline-main", scenes: ids.map((sceneId, order) => ({ sceneId, order })), tracks: [], clips: [] });
  const revision = (id: string, parent: string | null, scenes: string[]) => ({ tenantId: "tenant-a", projectId: "project-a", revisionId: id,
    parentRevisionId: parent, timelines: [{ semanticVersionId: `v-${id}`, graph: sceneGraph(scenes) }] });

  it("does not disclose a same-id base revision returned from another tenant", async () => {
    const f = fixture({ head: "rev-2" });
    const foreignBase = { ...revision("rev-1", null, ["foreign-tenant-scene"]), tenantId: "tenant-z" };
    Object.assign(f.port, { getRevision: vi.fn(async () => ({ scope: "DEV_ONLY", revision: foreignBase })) });
    const drafts = await open(new IDBFactory(), f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });

    const review = await drafts.review(draft.editId);

    expect(review).toMatchObject({ stale: true, theirs: {
      baseRevisionId: "rev-1", headRevisionId: "rev-2", changes: [], unavailable: true,
    } });
    expect(JSON.stringify(review)).not.toContain("foreign-tenant-scene");
    expect(f.port.editTimeline).not.toHaveBeenCalled();
  });

  it("keeps a lost response unknown even when the child of the base contains identical edits", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const history: Record<string, ReturnType<typeof revision>> = { "rev-1": revision("rev-1", null, []), "rev-2": revision("rev-2", "rev-1", [SECRET]) };
    f.port.getProject.mockImplementation(async () => ({ ...read("rev-1"), project: { ...read("rev-1").project, headRevisionId: "rev-2" }, currentRevision: history["rev-2"] }) as never);
    (f.port as unknown as { getRevision: unknown }).getRevision = vi.fn(async (_p: string, id: string) => ({ scope: "DEV_ONLY", revision: history[id] }));
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost response"));
    // The first replay read sees rev-1 as head; afterwards the (committed) rev-2 is the head.
    f.port.getProject.mockImplementationOnce(async () => read("rev-1")).mockImplementationOnce(async () => read("rev-1")).mockImplementationOnce(async () => read("rev-1")).mockImplementationOnce(async () => read("rev-1"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "OUTCOME_UNKNOWN" });
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ reconciliation: "OUTCOME_UNKNOWN", stale: true });
    expect(await drafts.replay(review)).toMatchObject({ kind: "REVIEW_REQUIRED" });
    await expect(drafts.rebase(review)).rejects.toThrow();
    expect(await drafts.list()).toMatchObject([{ editId: draft.editId, requestId: draft.requestId, state: "OUTCOME_UNKNOWN" }]);
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1); // exactly one send ever
  });

  it("keeps a lost credit-track edit unconfirmed when the host child has the same track id without its role", async () => {
    const f = fixture();
    const authored = revision("rev-2", "rev-1", ["scene"]);
    const child: DevProjectRevision = { ...authored, timelines: [{ semanticVersionId: "v-rev-2",
      graph: { ...sceneGraph(["scene"]), tracks: [{ trackId: "slate", sceneId: "scene", kind: "OVERLAY", order: 0 }] },
    }] };
    Object.assign(f.port, { getRevision: vi.fn(async (): Promise<DevRevisionRead> => ({
      scope: "DEV_ONLY", revision: revision("rev-1", null, ["scene"]),
    })) });
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost response"));
    const drafts = await open(new IDBFactory(), f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", baseRevisionId: "rev-1",
      edits: [{ type: "addTrack", trackId: "slate", sceneId: "scene", trackKind: "OVERLAY", order: 0, semanticRole: "CREDIT" }],
    });
    expect(await drafts.replay(await drafts.review(draft.editId))).toMatchObject({ kind: "OUTCOME_UNKNOWN" });
    f.port.getProject.mockResolvedValue({ ...read("rev-2"), currentRevision: child });
    expect(await drafts.review(draft.editId)).toMatchObject({ reconciliation: "OUTCOME_UNKNOWN" });
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
  });

  it("shows other edits without rebasing an unknown request whose base is stale", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const history: Record<string, ReturnType<typeof revision>> = { "rev-1": revision("rev-1", null, []), "rev-2": revision("rev-2", "rev-1", ["theirs-scene"]) };
    (f.port as unknown as { getRevision: unknown }).getRevision = vi.fn(async (_p: string, id: string) => ({ scope: "DEV_ONLY", revision: history[id] }));
    f.port.editTimeline.mockRejectedValueOnce(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost"));
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    await drafts.replay(await drafts.review(draft.editId));
    f.port.getProject.mockImplementation(async () => ({ ...read("rev-2"), currentRevision: history["rev-2"] }) as never);
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ reconciliation: "OUTCOME_UNKNOWN", theirs: { changes: ["Added scene theirs-scene in timeline-main"] } });
    await expect(drafts.rebase(review)).rejects.toThrow();
    expect(await drafts.list()).toMatchObject([{ editId: draft.editId, requestId: draft.requestId, state: "OUTCOME_UNKNOWN" }]);
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
  });

  it("shows both versions on a stale PENDING draft; keep-mine rebases without sending and the new CAS replays once", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const history: Record<string, ReturnType<typeof revision>> = { "rev-1": revision("rev-1", null, ["a"]), "rev-2": revision("rev-2", "rev-1", ["a", "b"]) };
    (f.port as unknown as { getRevision: unknown }).getRevision = vi.fn(async (_p: string, id: string) => ({ scope: "DEV_ONLY", revision: history[id] }));
    f.port.getProject.mockImplementation(async () => ({ ...read("rev-2"), currentRevision: history["rev-2"] }) as never);
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const review = await drafts.review(draft.editId);
    expect(review).toMatchObject({ stale: true, theirs: { baseRevisionId: "rev-1", headRevisionId: "rev-2", changes: ["Added scene b in timeline-main"] } });
    const mine = await drafts.rebase(review);
    expect(f.port.editTimeline).not.toHaveBeenCalled();
    expect(await drafts.replay(await drafts.review(mine.editId))).toMatchObject({ kind: "APPLIED", requestId: mine.requestId });
    expect(f.calls.edit).toEqual([{ expectedHeadRevisionId: "rev-2", edits: EDITS, requestId: mine.requestId }]);
    expect(await drafts.list()).toEqual([]);
  });

  it("keeps another tab's unknown dispatch fenced when a stale review tries to rebase", async () => {
    const idb = new IDBFactory(); const f = fixture({ head: "rev-2" });
    const first = await open(idb, f.port, f.newId);
    const second = await open(idb, f.port, f.newId);
    const draft = await first.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const stale = await first.review(draft.editId);
    expect(stale.stale).toBe(true);
    f.setHead("rev-1");
    f.port.editTimeline.mockRejectedValueOnce(new Error("response lost"));
    expect((await second.replay(await second.review(draft.editId))).kind).toBe("OUTCOME_UNKNOWN");
    await expect(first.rebase(stale)).rejects.toMatchObject({ code: "REVIEW_REQUIRED" });
    expect(await first.list()).toMatchObject([{ editId: draft.editId, requestId: draft.requestId, state: "OUTCOME_UNKNOWN" }]);
    expect(f.port.editTimeline).toHaveBeenCalledTimes(1);
    await first.close(); await second.close();
  });

  it("take-theirs discards only the chosen draft", async () => {
    const idb = new IDBFactory(); const f = fixture({ head: "rev-9" });
    const drafts = await open(idb, f.port, f.newId);
    const one = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    const two = await drafts.capture({ timelineId: "timeline-main", edits: [{ type: "removeScene", sceneId: "s2" }], baseRevisionId: "rev-1" });
    await drafts.discard(one.editId);
    expect((await drafts.list()).map((d) => d.editId)).toEqual([two.editId]);
    expect(f.port.editTimeline).not.toHaveBeenCalled();
  });

  it("fails closed with a typed DRAFTS_UNREADABLE error on a tampered row and makes no remote call", async () => {
    const idb = new IDBFactory(); const f = fixture();
    const drafts = await open(idb, f.port, f.newId);
    const draft = await drafts.capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    await drafts.close();
    const name = (await idb.databases()).map((db) => db.name!).find((n) => n.startsWith("ghatana-media-offline-drafts-v1:"))!;
    const db = await new Promise<IDBDatabase>((resolve) => { const r = idb.open(name); r.onsuccess = () => resolve(r.result); });
    const store = Array.from(db.objectStoreNames)[0]!;
    await new Promise<void>((resolve) => {
      const tx = db.transaction(store, "readwrite"); const os = tx.objectStore(store); const all = os.getAll();
      all.onsuccess = () => { for (const row of all.result) { const bytes = new Uint8Array(row.ciphertext); bytes[0] = bytes[0]! ^ 0xff; os.put({ ...row, ciphertext: bytes }); } };
      tx.oncomplete = () => resolve();
    });
    db.close();
    const reopened = await open(idb, f.port, f.newId);
    await expect(reopened.list()).rejects.toMatchObject({ code: "DRAFTS_UNREADABLE" });
    await expect(reopened.review(draft.editId)).rejects.toMatchObject({ code: "DRAFTS_UNREADABLE" });
    expect(f.port.getProject).not.toHaveBeenCalled();
    expect(f.port.editTimeline).not.toHaveBeenCalled();
    // Only an explicit user action removes the unreadable rows.
    expect(await reopened.discardUnreadableLocalDrafts()).toBe(1);
    expect(await reopened.list()).toEqual([]);
  });

  it("fails closed with DRAFTS_UNREADABLE when the browser key was lost (rows can no longer be decrypted)", async () => {
    const idb = new IDBFactory(); const f = fixture();
    await (await open(idb, f.port, f.newId)).capture({ timelineId: "timeline-main", edits: [...EDITS], baseRevisionId: "rev-1" });
    await new OfflineDraftKeyCustody({ indexedDB: idb }).destroy(scope);
    const reopened = await open(idb, f.port, f.newId);
    await expect(reopened.list()).rejects.toMatchObject({ code: "DRAFTS_UNREADABLE" });
    expect(f.port.getProject).not.toHaveBeenCalled();
  });

  it("classifies only no-response failures as connectivity loss", () => {
    expect(isConnectivityFailure(new MediaDevProjectTimelineError("TRANSPORT_ERROR", 0, "x"))).toBe(true);
    expect(isConnectivityFailure(new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "x"))).toBe(true);
    expect(isConnectivityFailure(new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "x"))).toBe(false);
    expect(isConnectivityFailure(new Error("x"))).toBe(false);
  });
});

describe("source-bound offline clips", () => {
  const source = { scope: "DEV_ONLY" as const, tenantId: "tenant-a", projectId: "project-a", principalId: "principal-a",
    artifactId: "artifact-a", artifactVersionId: "av1_source", sha256: "a".repeat(64), sizeBytes: 123,
    fileName: "source.mp4", contentType: "video/mp4", observedAt: "2026-12-15T00:00:00Z" };
  const time = { ticks: "0", rateNumerator: "24", rateDenominator: "1" };
  const clip = { clipId: "clip-a", sceneId: "scene-a", trackId: "track-a",
    source: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId },
    sourceIn: { ...time, clock: "SOURCE_PRESENTATION" as const },
    sourceOut: { ...time, ticks: "24", clock: "SOURCE_PRESENTATION" as const },
    storyStart: { ...time, clock: "STORY" as const },
    storyDuration: { ...time, ticks: "24", clock: "STORY" as const } };
  const edits = [{ type: "putClip" as const, clip }];

  it("requires scoped metadata and rechecks the exact source after reopening before sending", async () => {
    const f = fixture();
    let current = source;
    const port = { ...f.port, getProject: vi.fn(async () => {
      const result = read("rev-1");
      return { ...result, project: { ...result.project, ownerPrincipalId: scope.principalId } };
    }), getProjectSourceArtifact: vi.fn(async () => current) };
    const db = new IDBFactory();
    const drafts = await open(db, port, f.newId);
    await expect(drafts.capture({ timelineId: "main", edits, baseRevisionId: "rev-1" })).rejects.toThrow(/scoped source/);
    await expect(drafts.capture({ timelineId: "main", edits, baseRevisionId: "rev-1",
      sources: [{ ...source, principalId: "other" }] })).rejects.toThrow(/scoped source/);
    const saved = await drafts.capture({ timelineId: "main", edits, baseRevisionId: "rev-1", sources: [source] });
    await drafts.close();
    const reopened = await open(db, port, f.newId);
    expect((await reopened.list())[0]?.sources).toEqual([source]);
    current = { ...source, sha256: "b".repeat(64) };
    const review = await reopened.review(saved.editId);
    expect((await reopened.replay(review)).kind).toBe("RETRYABLE");
    expect(port.editTimeline).not.toHaveBeenCalled();
    current = source;
    const fresh = await reopened.review(saved.editId);
    expect((await reopened.replay(fresh)).kind).toBe("APPLIED");
    expect(port.editTimeline).toHaveBeenCalledTimes(1);
    expect(port.editTimeline).toHaveBeenCalledWith("project-a", "main",
      { expectedHeadRevisionId: "rev-1", edits, requestId: saved.requestId });
    await reopened.close();
  });

  it("keeps the source-bound draft when the fresh source read is denied", async () => {
    const f = fixture();
    const port = { ...f.port, getProject: vi.fn(async () => {
      const result = read("rev-1");
      return { ...result, project: { ...result.project, ownerPrincipalId: scope.principalId } };
    }), getProjectSourceArtifact: vi.fn(async () => { throw new MediaDevProjectTimelineError("FORBIDDEN", 403, "revoked"); }) };
    const drafts = await open(new IDBFactory(), port, f.newId);
    const saved = await drafts.capture({ timelineId: "main", edits, baseRevisionId: "rev-1", sources: [source] });
    expect((await drafts.replay(await drafts.review(saved.editId))).kind).toBe("REFUSED");
    expect(port.editTimeline).not.toHaveBeenCalled();
    expect((await drafts.list())[0]?.sources).toEqual([source]);
    await drafts.close();
  });

  it("preserves exact source metadata when rebasing a stale pending clip", async () => {
    const f = fixture();
    let head = "rev-1";
    let current = source;
    const port = { ...f.port, getProject: vi.fn(async () => {
      const result = read(head);
      return { ...result, project: { ...result.project, ownerPrincipalId: scope.principalId } };
    }), getProjectSourceArtifact: vi.fn(async () => current) };
    const db = new IDBFactory();
    const drafts = await open(db, port, f.newId);
    const saved = await drafts.capture({ timelineId: "main", edits, baseRevisionId: head, sources: [source] });
    head = "rev-2";
    const review = await drafts.review(saved.editId);
    expect(review.stale).toBe(true);
    const rebased = await drafts.rebase(review);
    expect(rebased.sources).toEqual([source]);
    expect(port.editTimeline).not.toHaveBeenCalled();
    await drafts.close();
    const reopened = await open(db, port, f.newId);
    expect((await reopened.list())[0]).toMatchObject({ requestId: rebased.requestId, sources: [source] });
    current = { ...source, sha256: "b".repeat(64) };
    expect((await reopened.replay(await reopened.review(rebased.editId))).kind).toBe("RETRYABLE");
    expect(port.editTimeline).not.toHaveBeenCalled();
    current = source;
    expect((await reopened.replay(await reopened.review(rebased.editId))).kind).toBe("APPLIED");
    expect(port.editTimeline).toHaveBeenCalledExactlyOnceWith("project-a", "main",
      { expectedHeadRevisionId: "rev-2", edits, requestId: rebased.requestId });
    await reopened.close();
  });
});
