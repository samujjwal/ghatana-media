import { describe, expect, it } from "vitest";
import {
  OfflineEditQueue,
  OfflineEditQueueError,
  type OfflineEditReplayAdapter,
  type OfflineEditRecord,
  type OfflineEditScope,
  type OfflineEditStore,
} from "./offline-edit-queue.js";

const scope: OfflineEditScope = { tenantId: "tenant-1", projectId: "project-1" };
const edit = {
  ...scope,
  editId: "edit-1",
  idempotencyKey: "idem-1",
  expectedVersion: "v7",
  payload: { operation: "move-clip", clipId: "clip-1", position: 12 },
} as const;

class MemoryStore implements OfflineEditStore {
  readonly records = new Map<string, OfflineEditRecord>();
  failNextPut = false;
  failNextCas = false;
  async list(query: OfflineEditScope): Promise<readonly OfflineEditRecord[]> {
    return [...this.records.values()].filter((record) => record.tenantId === query.tenantId
      && record.projectId === query.projectId);
  }
  async insert(record: OfflineEditRecord, maximumEntries: number): Promise<boolean> {
    if ([...this.records.values()].some((item) => item.tenantId === record.tenantId
      && item.projectId === record.projectId
      && (item.editId === record.editId || item.idempotencyKey === record.idempotencyKey))) return false;
    if ([...this.records.values()].filter((item) => item.tenantId === record.tenantId
      && item.projectId === record.projectId).length >= maximumEntries) return false;
    if (this.failNextPut) { this.failNextPut = false; throw new Error("local storage unavailable"); }
    this.records.set(record.editId, record);
    return true;
  }
  async put(record: OfflineEditRecord): Promise<void> {
    if (this.failNextPut) { this.failNextPut = false; throw new Error("local storage unavailable"); }
    this.records.set(record.editId, record);
  }
  async compareAndSet(expected: OfflineEditRecord, replacement: OfflineEditRecord): Promise<boolean> {
    if (this.failNextCas) { this.failNextCas = false; throw new Error("local CAS unavailable"); }
    const current = this.records.get(expected.editId);
    if (!current || current.tenantId !== expected.tenantId || current.projectId !== expected.projectId
      || current.editId !== expected.editId || current.idempotencyKey !== expected.idempotencyKey
      || current.expectedVersion !== expected.expectedVersion || current.state !== expected.state
      || current.envelopeVersion !== expected.envelopeVersion
      || !sameBytes(current.nonce, expected.nonce) || !sameBytes(current.ciphertext, expected.ciphertext)
      || replacement.tenantId !== expected.tenantId || replacement.projectId !== expected.projectId
      || replacement.editId !== expected.editId
      || [...this.records.values()].some((item) => item.tenantId === replacement.tenantId
        && item.projectId === replacement.projectId && item.editId !== replacement.editId
        && item.idempotencyKey === replacement.idempotencyKey)) return false;
    this.records.set(replacement.editId, replacement);
    return true;
  }
  async removeIfMatches(expected: OfflineEditRecord): Promise<boolean> {
    const current = this.records.get(expected.editId);
    if (!current || current.tenantId !== expected.tenantId || current.projectId !== expected.projectId
      || current.editId !== expected.editId || current.idempotencyKey !== expected.idempotencyKey
      || current.expectedVersion !== expected.expectedVersion || current.payloadBytes !== expected.payloadBytes
      || current.state !== expected.state || current.envelopeVersion !== expected.envelopeVersion
      || !sameBytes(current.nonce, expected.nonce)
      || !sameBytes(current.ciphertext, expected.ciphertext)) return false;
    this.records.delete(expected.editId);
    return true;
  }
  async remove(_query: OfflineEditScope, editId: string): Promise<void> { this.records.delete(editId); }
}

function sameBytes(left: Uint8Array, right: Uint8Array): boolean {
  return left.length === right.length && left.every((value, index) => value === right[index]);
}

async function createQueue(store = new MemoryStore()): Promise<{ queue: OfflineEditQueue; store: MemoryStore; key: CryptoKey }> {
  const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
  return { queue: new OfflineEditQueue({ store, encryptionKey: key, maximumEntries: 2 }), store, key };
}

/** Models a host supplying the exact queue snapshot it presented for review. */
async function replayAfterExplicitReview<T, R>(queue: OfflineEditQueue, targetScope: OfflineEditScope,
    adapter: OfflineEditReplayAdapter<T, R>) {
  const reviewedQueue = await queue.readEdits<T>(targetScope);
  return queue.replay<T, R>(targetScope, adapter, reviewedQueue);
}

describe("OfflineEditQueue", () => {
  it("keeps the local dirty edit encrypted, bounded and scoped", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    expect(await queue.hasDirtyEdits(scope)).toBe(true);
    expect(store.records.size).toBe(1);
    expect(new TextDecoder().decode(store.records.get(edit.editId)!.ciphertext)).not.toContain("move-clip");
    expect(await queue.readEdits(scope)).toMatchObject([{ edit, state: "PENDING" }]);
    await queue.enqueue(edit);
    expect(store.records.size).toBe(1);
    await expect(queue.enqueue({ ...edit, editId: "edit-2", idempotencyKey: "idem-2" })).resolves.toBeUndefined();
    await expect(queue.enqueue({ ...edit, editId: "edit-3", idempotencyKey: "idem-3" }))
      .rejects.toMatchObject({ code: "QUEUE_FULL" } satisfies Partial<OfflineEditQueueError>);
  });

  it("pins the selected store when the caller mutates queue options during replay", async () => {
    const primary = new MemoryStore();
    const alternate = new MemoryStore();
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const options = { store: primary, encryptionKey: key };
    const queue = new OfflineEditQueue(options);
    await queue.enqueue(edit);
    alternate.records.set(edit.editId, primary.records.get(edit.editId)!);

    let authorizationReads = 0;
    const results = await replayAfterExplicitReview(queue, scope, {
      readCurrentVersion: async () => "v7",
      reauthorize: async () => {
        if (++authorizationReads === 1) options.store = alternate;
        return { authorized: true, disposition: "AUTHORIZED" as const };
      },
      apply: async () => ({ outcome: "APPLIED" as const, receipt: "receipt-1" }),
    });

    expect(results).toMatchObject([{ editId: edit.editId, state: "APPLIED" }]);
    expect(primary.records.get(edit.editId)?.state).toBe("APPLIED");
    expect(alternate.records.get(edit.editId)?.state).toBe("PENDING");
  });

  it("uses the same snapshotted queue limit it captured from constructor options", async () => {
    const store = new MemoryStore();
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    let limitReads = 0;
    const queue = new OfflineEditQueue({
      store,
      encryptionKey: key,
      get maximumEntries() { return ++limitReads === 1 ? 1 : 2; },
    });

    await queue.enqueue(edit);
    await expect(queue.enqueue({ ...edit, editId: "edit-2", idempotencyKey: "idem-2" }))
      .rejects.toMatchObject({ code: "QUEUE_FULL" } satisfies Partial<OfflineEditQueueError>);
    expect(limitReads).toBe(1);
    expect(store.records.size).toBe(1);
  });

  it("snapshots exact tenant, project, edit and version identity before an async store read", async () => {
    let startList!: () => void;
    let releaseList!: () => void;
    const listStarted = new Promise<void>((resolve) => { startList = resolve; });
    const listReleased = new Promise<void>((resolve) => { releaseList = resolve; });
    class DelayedListStore extends MemoryStore {
      override async list(query: OfflineEditScope): Promise<readonly OfflineEditRecord[]> {
        startList();
        await listReleased;
        return super.list(query);
      }
    }

    const store = new DelayedListStore();
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const queue = new OfflineEditQueue({ store, encryptionKey: key });
    const mutableEdit: {
      tenantId: string;
      projectId: string;
      editId: string;
      idempotencyKey: string;
      expectedVersion: string;
      payload: { operation: string; clipId: string; position: number };
    } = { ...edit, payload: { ...edit.payload } };
    const enqueue = queue.enqueue(mutableEdit);
    await listStarted;
    mutableEdit.tenantId = "tenant-retargeted";
    mutableEdit.projectId = "project-retargeted";
    mutableEdit.editId = "edit-retargeted";
    mutableEdit.idempotencyKey = "idem-retargeted";
    mutableEdit.expectedVersion = "v8";
    mutableEdit.payload.position = 99;
    releaseList();
    await enqueue;

    expect([...store.records.values()]).toHaveLength(1);
    expect([...store.records.values()][0]).toMatchObject({
      tenantId: scope.tenantId,
      projectId: scope.projectId,
      editId: edit.editId,
      idempotencyKey: edit.idempotencyKey,
      expectedVersion: edit.expectedVersion,
    });
    expect(await queue.readEdits(scope)).toEqual([{ edit, state: "PENDING" }]);
  });

  it("uses the snapshotted reconnect scope for version preflight", async () => {
    let blockNextList = false;
    let startList!: () => void;
    let releaseList!: () => void;
    let listStarted = Promise.resolve();
    let listReleased = Promise.resolve();
    class DelayedListStore extends MemoryStore {
      override async list(query: OfflineEditScope): Promise<readonly OfflineEditRecord[]> {
        if (blockNextList) {
          blockNextList = false;
          startList();
          await listReleased;
        }
        return super.list(query);
      }
    }

    const store = new DelayedListStore();
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const queue = new OfflineEditQueue({ store, encryptionKey: key });
    await queue.enqueue(edit);
    const reviewedQueue = await queue.readEdits(scope);
    const mutableScope = { ...scope };
    blockNextList = true;
    listStarted = new Promise<void>((resolve) => { startList = resolve; });
    listReleased = new Promise<void>((resolve) => { releaseList = resolve; });
    const replay = queue.replay(mutableScope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async (observedScope) => {
        expect(observedScope).toEqual(scope);
        return "v7";
      },
      apply: async () => ({ outcome: "APPLIED" as const, receipt: "receipt-1" }),
    }, reviewedQueue);
    await listStarted;
    mutableScope.tenantId = "tenant-retargeted";
    mutableScope.projectId = "project-retargeted";
    releaseList();

    await expect(replay).resolves.toMatchObject([{ editId: edit.editId, state: "APPLIED" }]);
  });

  it("rejects a reused edit identity when its payload changes", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);

    await expect(queue.enqueue({ ...edit, payload: { ...edit.payload, position: 99 } }))
      .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    await expect(queue.enqueue({ ...edit, editId: "edit-other" }))
      .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    expect(await queue.readEdits(scope)).toEqual([{ edit, state: "PENDING" }]);
    expect(store.records.size).toBe(1);
  });

  it("rejects padded and NUL-delimited AAD identity fields before storing an edit", async () => {
    const { queue, store } = await createQueue();
    const invalidEdits = [
      { ...edit, tenantId: "tenant-1\u0000tenant-2" },
      { ...edit, projectId: " project-1 " },
      { ...edit, editId: "edit-1\u0000alias" },
      { ...edit, editId: " edit-1 " },
      { ...edit, idempotencyKey: "idem-1\u0000alias" },
      { ...edit, idempotencyKey: " idem-1 " },
      { ...edit, expectedVersion: "v7\u0000v8" },
      { ...edit, expectedVersion: " v7 " },
    ];

    for (const invalid of invalidEdits) {
      await expect(queue.enqueue(invalid))
        .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    }
    expect(store.records.size).toBe(0);
  });

  it("rejects a stored AAD identity containing the field separator before decryption", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const record = store.records.get(edit.editId)!;
    store.records.set(edit.editId, { ...record, idempotencyKey: "idem-1\u0000alias" });

    await expect(queue.readEdits(scope))
      .rejects.toMatchObject({ code: "STORE_SCOPE_MISMATCH" } satisfies Partial<OfflineEditQueueError>);
  });

  it("rejects a changed payload when concurrent inserts race on one identity", async () => {
    const { queue, store } = await createQueue();
    const candidates = [
      edit,
      { ...edit, payload: { ...edit.payload, position: 99 } },
    ];

    const outcomes = await Promise.allSettled(candidates.map((candidate) => queue.enqueue(candidate)));
    expect(outcomes.filter((outcome) => outcome.status === "fulfilled")).toHaveLength(1);
    expect(outcomes.filter((outcome) => outcome.status === "rejected")).toMatchObject([
      { reason: { code: "INVALID_EDIT" } },
    ]);
    expect(store.records.size).toBe(1);
    expect(await queue.readEdits(scope)).toHaveLength(1);
  });

  it("enforces entry bounds atomically per tenant/project, including concurrent enqueue", async () => {
    const { queue, store } = await createQueue();
    const candidates = [1, 2, 3].map((n) => ({ ...edit, editId: `parallel-${n}`, idempotencyKey: `parallel-key-${n}` }));
    const outcomes = await Promise.allSettled(candidates.map((candidate) => queue.enqueue(candidate)));
    expect(outcomes.filter((result) => result.status === "fulfilled")).toHaveLength(2);
    expect(outcomes.filter((result) => result.status === "rejected").map((result) => result.status === "rejected" && result.reason.code))
      .toEqual(["QUEUE_FULL"]);
    expect(await queue.readEdits(scope)).toHaveLength(2);

    const otherScope = { tenantId: "tenant-2", projectId: "project-1" };
    await queue.enqueue({ ...otherScope, editId: "other-tenant", idempotencyKey: "other-tenant-key",
      expectedVersion: "v1", payload: { operation: "private-edit" } });
    expect(store.records.size).toBe(3);
    expect(await queue.readEdits(otherScope)).toHaveLength(1);
  });

  it("enforces the UTF-8 payload byte limit before storing ciphertext", async () => {
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const store = new MemoryStore();
    const bounded = new OfflineEditQueue({ store, encryptionKey: key, maximumPayloadBytes: 8 });
    await expect(bounded.enqueue({ ...edit, payload: "123456" })).resolves.toBeUndefined();
    expect(await bounded.readEdits(scope)).toMatchObject([{ edit: { payload: "123456" }, state: "PENDING" }]);
    await expect(bounded.enqueue({ ...edit, editId: "too-large", idempotencyKey: "too-large-key", payload: "1234567" }))
      .rejects.toMatchObject({ code: "PAYLOAD_TOO_LARGE" } satisfies Partial<OfflineEditQueueError>);
    await expect(bounded.enqueue({ ...edit, editId: "large-string", idempotencyKey: "large-string-key",
      payload: "x".repeat(1_000_000) }))
      .rejects.toMatchObject({ code: "PAYLOAD_TOO_LARGE" } satisfies Partial<OfflineEditQueueError>);
    await expect(bounded.enqueue({ ...edit, editId: "large-object", idempotencyKey: "large-object-key",
      payload: { text: "x".repeat(1_000_000) } }))
      .rejects.toMatchObject({ code: "PAYLOAD_TOO_LARGE" } satisfies Partial<OfflineEditQueueError>);
    expect(store.records.size).toBe(1);
  });

  it("rejects stored payload byte metadata that is inconsistent or exceeds the configured bound", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const original = store.records.get(edit.editId)!;
    let authorityReads = 0;
    let applyCount = 0;
    const adapter = {
      reauthorize: async () => { authorityReads++; return { authorized: true }; },
      readCurrentVersion: async () => { authorityReads++; return "v7"; },
      apply: async () => { applyCount++; return { outcome: "APPLIED" as const, receipt: "receipt" }; },
    };

    store.records.set(edit.editId, { ...original, payloadBytes: original.payloadBytes + 1 });
    await expect(queue.readEdits(scope))
      .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
    await expect(replayAfterExplicitReview(queue, scope, adapter))
      .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
    expect(authorityReads).toBe(0);
    expect(applyCount).toBe(0);

    store.records.set(edit.editId, { ...original, payloadBytes: Number.MAX_SAFE_INTEGER });
    await expect(queue.readEdits(scope))
      .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
    expect(authorityReads).toBe(0);
    expect(applyCount).toBe(0);
  });

  it("rejects malformed AES-GCM nonce and oversized ciphertext before decrypt or replay", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const original = store.records.get(edit.editId)!;
    let authorityReads = 0;
    let applyCount = 0;
    const adapter = {
      reauthorize: async () => { authorityReads++; return { authorized: true }; },
      readCurrentVersion: async () => { authorityReads++; return "v7"; },
      apply: async () => { applyCount++; return { outcome: "APPLIED" as const, receipt: "receipt" }; },
    };
    const malformedRows = [
      { ...original, nonce: undefined as unknown as Uint8Array },
      { ...original, ciphertext: new ArrayBuffer(16) as unknown as Uint8Array },
      { ...original, nonce: new Uint8Array(11) },
      { ...original, ciphertext: new Uint8Array(256 * 1024 + 17) },
    ];

    for (const malformed of malformedRows) {
      store.records.set(edit.editId, malformed);
      await expect(queue.readEdits(scope))
        .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
      await expect(replayAfterExplicitReview(queue, scope, adapter))
        .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
    }
    expect(authorityReads).toBe(0);
    expect(applyCount).toBe(0);
  });

  it("snapshots only faithful JSON trees and rejects lossy values before storage", async () => {
    const { queue, store } = await createQueue();
    const cycle: Record<string, unknown> = {};
    cycle.self = cycle;
    const accessor = Object.defineProperty({}, "value", { enumerable: true, get: () => 1 });
    const sparse = [1, , 3];
    const hidden = Object.defineProperty({ visible: true }, "hidden", { value: 1 });
    const invalidPayloads: unknown[] = [
      NaN, Infinity, undefined, () => 1, 1n, cycle, sparse, accessor, hidden,
      { value: undefined }, { [Symbol("extra")]: 1 }, new Date(0),
      Object.assign(Object.create({ inherited: true }) as object, { value: 1 }),
    ];

    for (const payload of invalidPayloads) {
      await expect(queue.enqueue({ ...edit, payload }))
        .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    }
    expect(store.records.size).toBe(0);

    const specialKey = Object.defineProperty({}, "__proto__", { value: "data", enumerable: true });
    const validPayload = Object.assign(Object.create(null) as Record<string, unknown>, {
      nested: [null, true, "é", 0, specialKey],
    });
    await queue.enqueue({ ...edit, payload: validPayload });
    expect(await queue.readEdits(scope)).toEqual([{ edit: { ...edit, payload: validPayload }, state: "PENDING" }]);
    expect(store.records.size).toBe(1);
  });

  it("rejects an object with more own keys than the traversal bound before storage", async () => {
    const { queue, store } = await createQueue();
    const oversized: Record<string, number> = {};
    for (let index = 0; index <= 100_000; index++) oversized[`key-${index}`] = 1;

    await expect(queue.enqueue({ ...edit, payload: oversized }))
      .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    expect(store.records.size).toBe(0);
  });

  it("rejects invalid conflict payloads without replacing the conflicted stored edit", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v8",
      apply: async () => ({ outcome: "APPLIED", receipt: "unused" }),
    });
    const originalRecord = store.records.get(edit.editId);
    await expect(queue.resolveConflict({ ...edit, idempotencyKey: "idem-rebased", expectedVersion: "v8",
      payload: { score: Number.NaN } }))
      .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    expect(store.records.get(edit.editId)).toBe(originalRecord);
    expect((await queue.readEdits(scope))[0]?.state).toBe("CONFLICT");
  });

  it("rejects a store that returns another tenant or project in a scoped read", async () => {
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const leakingStore: OfflineEditStore = {
      list: async () => [{ tenantId: "tenant-other", projectId: "project-other", editId: "x", idempotencyKey: "x",
        expectedVersion: "v1", nonce: new Uint8Array(12), ciphertext: new Uint8Array(), payloadBytes: 0, state: "PENDING" }],
      insert: async () => false,
      put: async () => undefined,
      compareAndSet: async () => false,
      remove: async () => undefined,
    };
    const q = new OfflineEditQueue({ store: leakingStore, encryptionKey: key });
    await expect(q.readEdits(scope)).rejects.toMatchObject({ code: "STORE_SCOPE_MISMATCH" });
  });

  it("authenticates the offline idempotency key with the encrypted edit metadata", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const record = store.records.get(edit.editId)!;
    store.records.set(edit.editId, { ...record, idempotencyKey: "tampered-key" });

    await expect(queue.readEdits(scope)).rejects.toThrow();
  });

  it("requires fresh authorization and detects a stale project version before dispatch", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    let dispatched = false;
    const denied = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: false }),
      readCurrentVersion: async () => "v7",
      apply: async () => { dispatched = true; return { outcome: "APPLIED", receipt: "r" }; },
    });
    expect(denied[0]?.state).toBe("REVOKED");
    expect(dispatched).toBe(false);
    expect(store.records.get(edit.editId)?.state).toBe("REVOKED");

    const { queue: conflictQueue, store: conflictStore } = await createQueue();
    await conflictQueue.enqueue(edit);
    const conflict = await replayAfterExplicitReview(conflictQueue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v8",
      apply: async () => { dispatched = true; return { outcome: "APPLIED", receipt: "r" }; },
    });
    expect(conflict[0]?.state).toBe("CONFLICT");
    expect(dispatched).toBe(false);
    expect(conflictStore.records.get(edit.editId)?.state).toBe("CONFLICT");
    await conflictQueue.resolveConflict({ ...edit, idempotencyKey: "idem-2", expectedVersion: "v8",
      payload: { ...edit.payload, position: 13 } });
    expect(conflictStore.records.get(edit.editId)).toMatchObject({
      idempotencyKey: "idem-2", expectedVersion: "v8", state: "PENDING",
    });
    const rebased = await replayAfterExplicitReview(conflictQueue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v8",
      apply: async (queued) => ({ outcome: "APPLIED", receipt: queued.idempotencyKey }),
    });
    expect(rebased[0]).toMatchObject({ state: "APPLIED", receipt: "idem-2" });
  });

  it("atomically rebases only the exact pending edit and preserves a concurrent dispatch fence", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const next = { ...edit, idempotencyKey: "idem-rebased", expectedVersion: "v8" };
    await expect(queue.rebasePending({ ...edit, payload: { ...edit.payload, position: 99 } }, next))
      .rejects.toMatchObject({ code: "REVIEW_REQUIRED" });
    const originalCas = store.compareAndSet.bind(store);
    let enter!: () => void;
    let resume!: () => void;
    const entered = new Promise<void>((resolve) => { enter = resolve; });
    const gate = new Promise<void>((resolve) => { resume = resolve; });
    store.compareAndSet = async (expected, replacement) => {
      if (replacement.idempotencyKey === next.idempotencyKey) { enter(); await gate; }
      return originalCas(expected, replacement);
    };
    const rebase = queue.rebasePending(edit, next);
    await entered;
    const dispatched = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => edit.expectedVersion,
      apply: async () => ({ outcome: "OUTCOME_UNKNOWN" }),
    });
    expect(dispatched[0]?.state).toBe("OUTCOME_UNKNOWN");
    resume();
    await expect(rebase).rejects.toMatchObject({ code: "STORE_RECORD_CHANGED" });
    expect(await queue.readEdits(scope)).toEqual([{ edit, state: "OUTCOME_UNKNOWN" }]);
  });

  it("keeps one pending row with a fresh key after an exact rebase", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const next = { ...edit, idempotencyKey: "idem-rebased", expectedVersion: "v8" };
    await queue.rebasePending(edit, next);
    expect(store.records.size).toBe(1);
    expect(await queue.readEdits(scope)).toEqual([{ edit: next, state: "PENDING" }]);
    await expect(queue.rebasePending(edit, next)).rejects.toMatchObject({ code: "REVIEW_REQUIRED" });
  });

  it("does not automatically replay an unknown outcome and requires no-effect reconciliation to discard", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    let attempts = 0;
    const adapter = {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => { attempts += 1; throw new Error("connection lost after dispatch"); },
    };
    expect((await replayAfterExplicitReview(queue, scope, adapter))[0]?.state).toBe("OUTCOME_UNKNOWN");
    expect((await replayAfterExplicitReview(queue, scope, adapter)).length).toBe(0);
    expect(attempts).toBe(1);
    await expect(queue.discardUnknown(scope, edit.editId, false)).rejects.toThrow(/authoritative no-effect/u);
    await queue.discardUnknown(scope, edit.editId, true);
    expect(store.records.has(edit.editId)).toBe(false);
    expect(await queue.hasDirtyEdits(scope)).toBe(false);
  });

  it("re-arms the exact unknown edit atomically and retains it if the CAS fails", async () => {
    const { queue, store, key } = await createQueue();
    await queue.enqueue(edit);
    await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => ({ outcome: "OUTCOME_UNKNOWN" }),
    });
    const before = store.records.get(edit.editId)!;
    expect(before.state).toBe("OUTCOME_UNKNOWN");
    await expect(queue.rearmUnknown({ ...edit, expectedVersion: "wrong-base" }, true))
      .rejects.toMatchObject({ code: "REVIEW_REQUIRED" });
    store.failNextCas = true;
    await expect(queue.rearmUnknown(edit, true)).rejects.toThrow("local CAS unavailable");
    expect(store.records.get(edit.editId)).toEqual(before);
    const recreated = new OfflineEditQueue({ store, encryptionKey: key });
    expect(await recreated.readEdits(scope)).toEqual([{ edit, state: "OUTCOME_UNKNOWN" }]);
    await recreated.rearmUnknown(edit, true);
    expect(await recreated.readEdits(scope)).toEqual([{ edit, state: "PENDING" }]);
    expect(store.records.get(edit.editId)?.nonce).not.toEqual(before.nonce);
  });

  it("changedPayloadAfterUnknownDispatchPreservesTheOriginalFenceAcrossRecreation", async () => {
    const { queue, store, key } = await createQueue();
    await queue.enqueue(edit);
    let applyCalls = 0;
    const lostAcknowledgment = {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => {
        applyCalls++;
        throw new Error("connection lost after dispatch");
      },
    };

    expect((await replayAfterExplicitReview(queue, scope, lostAcknowledgment))[0]?.state).toBe("OUTCOME_UNKNOWN");
    await expect(queue.enqueue({ ...edit, payload: { ...edit.payload, position: 99 } }))
      .rejects.toMatchObject({ code: "INVALID_EDIT" } satisfies Partial<OfflineEditQueueError>);
    expect(store.records.get(edit.editId)?.state).toBe("OUTCOME_UNKNOWN");

    const recreatedQueue = new OfflineEditQueue({ store, encryptionKey: key });
    const afterRecreation = await replayAfterExplicitReview(recreatedQueue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => { applyCalls++; return { outcome: "APPLIED" as const, receipt: "unsafe-replay" }; },
    });

    expect(afterRecreation).toEqual([]);
    expect(applyCalls).toBe(1);
    expect((await recreatedQueue.readEdits(scope))[0]).toMatchObject({ edit, state: "OUTCOME_UNKNOWN" });
  });

  it("authenticates replay state so a persisted unknown fence cannot be downgraded to pending", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const first = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => ({ outcome: "OUTCOME_UNKNOWN" }),
    });
    expect(first[0]?.state).toBe("OUTCOME_UNKNOWN");
    const fenced = store.records.get(edit.editId)!;
    expect(fenced.state).toBe("OUTCOME_UNKNOWN");

    // Simulate storage tampering that tries to make an unknown effect replayable.
    store.records.set(edit.editId, { ...fenced, state: "PENDING" });
    let adapterCalls = 0;
    await expect(replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => { adapterCalls++; return { authorized: true }; },
      readCurrentVersion: async () => { adapterCalls++; return "v7"; },
      apply: async () => { adapterCalls++; return { outcome: "APPLIED", receipt: "r" }; },
    })).rejects.toMatchObject({ code: "STORE_RECORD_INVALID" } satisfies Partial<OfflineEditQueueError>);
    expect(adapterCalls).toBe(0);
  });

  it("does not replace an unknown dispatch fence mislabeled as a conflict in storage", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => ({ outcome: "OUTCOME_UNKNOWN" }),
    });
    const fenced = store.records.get(edit.editId)!;
    expect(fenced.state).toBe("OUTCOME_UNKNOWN");
    const mislabeled = { ...fenced, state: "CONFLICT" as const };
    store.records.set(edit.editId, mislabeled);

    await expect(queue.resolveConflict({ ...edit, expectedVersion: "v8", idempotencyKey: "rebased" }))
      .rejects.toMatchObject({ code: "STORE_RECORD_INVALID" });
    expect(store.records.get(edit.editId)).toBe(mislabeled);

    store.records.set(edit.editId, fenced);
    expect((await queue.readEdits(scope))[0]).toMatchObject({ edit, state: "OUTCOME_UNKNOWN" });
  });

  it("migrates legacy v1 rows to an authenticated unknown fence before replay adapter reads", async () => {
    const { queue, store, key } = await createQueue();
    await queue.enqueue(edit);
    const v2 = store.records.get(edit.editId)!;
    const baseAad = new TextEncoder().encode(
      `${edit.tenantId}\u0000${edit.projectId}\u0000${edit.editId}\u0000${edit.expectedVersion}\u0000${edit.idempotencyKey}`,
    );
    const v2Aad = new TextEncoder().encode(`${new TextDecoder().decode(baseAad)}\u0000${v2.state}`);
    const plaintext = await crypto.subtle.decrypt({ name: "AES-GCM", iv: v2.nonce.buffer as ArrayBuffer,
      additionalData: v2Aad }, key, v2.ciphertext.buffer as ArrayBuffer);
    const nonce = crypto.getRandomValues(new Uint8Array(12));
    const ciphertext = new Uint8Array(await crypto.subtle.encrypt(
      { name: "AES-GCM", iv: nonce.buffer as ArrayBuffer, additionalData: baseAad }, key, plaintext,
    ));
    const { envelopeVersion: _version, ...legacy } = v2;
    store.records.set(edit.editId, { ...legacy, nonce, ciphertext });

    expect((await queue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
    expect(await queue.hasDirtyEdits(scope)).toBe(true);
    let adapterCalls = 0;
    store.failNextCas = true;
    const results = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => { adapterCalls++; return { authorized: true }; },
      readCurrentVersion: async () => { adapterCalls++; return "v7"; },
      apply: async () => { adapterCalls++; return { outcome: "APPLIED", receipt: "r" }; },
    });
    expect(results).toEqual([{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }]);
    expect(adapterCalls).toBe(0);
    expect(store.records.get(edit.editId)?.envelopeVersion).toBeUndefined();
    const migratedResults = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => { adapterCalls++; return { authorized: true }; },
      readCurrentVersion: async () => { adapterCalls++; return "v7"; },
      apply: async () => { adapterCalls++; return { outcome: "APPLIED", receipt: "r" }; },
    });
    expect(migratedResults).toEqual([{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }]);
    expect(adapterCalls).toBe(0);
    expect(store.records.get(edit.editId)).toMatchObject({ state: "OUTCOME_UNKNOWN", envelopeVersion: 2 });

    // A legacy state cannot authorize cleanup either; the first attempt only
    // migrates and fences the row, requiring a later reconciliation.
    store.records.set(edit.editId, { ...legacy, nonce, ciphertext, state: "OUTCOME_UNKNOWN" });
    await expect(queue.discardUnknown(scope, edit.editId, true)).rejects.toThrow("Legacy edit fenced");
    expect(store.records.get(edit.editId)).toMatchObject({ state: "OUTCOME_UNKNOWN", envelopeVersion: 2 });
  });

  it("does not delete a replacement row when unknown-outcome cleanup races with another context", async () => {
    class ReplacingStore extends MemoryStore {
      replaceAfterNextList = false;
      override async list(query: OfflineEditScope): Promise<readonly OfflineEditRecord[]> {
        const snapshot = await super.list(query);
        if (this.replaceAfterNextList) {
          this.replaceAfterNextList = false;
          const current = this.records.get(edit.editId)!;
          this.records.set(edit.editId, { ...current, idempotencyKey: "replacement-key", state: "PENDING" });
        }
        return snapshot;
      }
    }

    const store = new ReplacingStore();
    const { queue } = await createQueue(store);
    await queue.enqueue(edit);
    await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => { throw new Error("connection lost after dispatch"); },
    });
    const replacement = { ...store.records.get(edit.editId)!, idempotencyKey: "replacement-key", state: "PENDING" as const };
    store.replaceAfterNextList = true;

    await expect(queue.discardUnknown(scope, edit.editId, true)).rejects.toMatchObject({ code: "STORE_RECORD_CHANGED" });
    expect(store.records.get(edit.editId)).toEqual(replacement);
  });

  it("persists an outcome fence before dispatch across queue instances sharing the encrypted store", async () => {
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    const store = new MemoryStore();
    const firstQueue = new OfflineEditQueue({ store, encryptionKey: key });
    const secondQueue = new OfflineEditQueue({ store, encryptionKey: key });
    await firstQueue.enqueue(edit);

    let dispatches = 0;
    let releaseDispatch!: () => void;
    let markStarted!: () => void;
    const release = new Promise<void>((resolve) => { releaseDispatch = resolve; });
    const started = new Promise<void>((resolve) => { markStarted = resolve; });
    const adapter = {
      reauthorize: async () => ({ authorized: true, disposition: "AUTHORIZED" as const }),
      readCurrentVersion: async () => "v7",
      apply: async () => {
        dispatches += 1;
        expect(store.records.get(edit.editId)?.state).toBe("OUTCOME_UNKNOWN");
        markStarted();
        await release;
        return { outcome: "APPLIED" as const, receipt: "receipt-1" };
      },
    };

    const firstReview = await firstQueue.readEdits(scope);
    const secondReview = await secondQueue.readEdits(scope);
    const firstRun = firstQueue.replay(scope, adapter, firstReview);
    await started;
    await expect(secondQueue.replay(scope, adapter, secondReview))
      .rejects.toMatchObject({ code: "REVIEW_REQUIRED" } satisfies Partial<OfflineEditQueueError>);
    releaseDispatch();
    expect(await firstRun).toMatchObject([{ state: "APPLIED", receipt: "receipt-1" }]);
    expect(dispatches).toBe(1);
  });

  it("allows one concurrent reviewed PENDING snapshot to win the pre-dispatch CAS", async () => {
    for (const winningOutcome of ["APPLIED", "OUTCOME_UNKNOWN"] as const) {
      class CoordinatedStore extends MemoryStore {
        casAttempts = 0;
        private releaseValidatedCas!: () => void;
        private readonly bothValidatedCas = new Promise<void>((resolve) => { this.releaseValidatedCas = resolve; });

        override async compareAndSet(expected: OfflineEditRecord, replacement: OfflineEditRecord): Promise<boolean> {
          if (expected.state === "PENDING" && replacement.state === "OUTCOME_UNKNOWN") {
            this.casAttempts++;
            if (this.casAttempts === 2) this.releaseValidatedCas();
            await this.bothValidatedCas;
          }
          return super.compareAndSet(expected, replacement);
        }
      }

      const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
      const store = new CoordinatedStore();
      const firstQueue = new OfflineEditQueue({ store, encryptionKey: key });
      const secondQueue = new OfflineEditQueue({ store, encryptionKey: key });
      await firstQueue.enqueue(edit);

      const firstReview = await firstQueue.readEdits(scope);
      const secondReview = await secondQueue.readEdits(scope);
      expect(firstReview).toMatchObject([{ edit, state: "PENDING" }]);
      expect(secondReview).toEqual(firstReview);

      let dispatches = 0;
      const adapter: OfflineEditReplayAdapter<typeof edit.payload, string> = {
        reauthorize: async () => ({ authorized: true, disposition: "AUTHORIZED" }),
        readCurrentVersion: async () => "v7",
        apply: async () => {
          dispatches++;
          expect(store.records.get(edit.editId)?.state).toBe("OUTCOME_UNKNOWN");
          return winningOutcome === "APPLIED"
            ? { outcome: "APPLIED", receipt: "race-winner" }
            : { outcome: "OUTCOME_UNKNOWN" };
        },
      };

      const [firstResult, secondResult] = await Promise.all([
        firstQueue.replay(scope, adapter, firstReview),
        secondQueue.replay(scope, adapter, secondReview),
      ]);

      expect(store.casAttempts).toBe(2);
      expect(dispatches).toBe(1);
      expect([...firstResult, ...secondResult].map(({ state }) => state).sort()).toEqual(
        winningOutcome === "APPLIED" ? ["APPLIED", "OUTCOME_UNKNOWN"] : ["OUTCOME_UNKNOWN", "OUTCOME_UNKNOWN"],
      );
      expect(store.records.get(edit.editId)?.state).toBe(winningOutcome);
    }
  });

  it("keeps the exact store readback as the CAS expectation when an adapter mutates its live row", async () => {
    class ObservedStore extends MemoryStore {
      readonly expectedStates: string[] = [];
      override async compareAndSet(expected: OfflineEditRecord, replacement: OfflineEditRecord): Promise<boolean> {
        this.expectedStates.push(expected.state);
        return super.compareAndSet(expected, replacement);
      }
    }

    const store = new ObservedStore();
    const { queue } = await createQueue(store);
    await queue.enqueue(edit);
    let dispatches = 0;
    const result = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true, disposition: "AUTHORIZED" }),
      readCurrentVersion: async () => {
        // Some store adapters expose their live row object. A concurrent
        // context changing it during preflight must not rewrite this replay's
        // previously observed CAS expectation.
        (store.records.get(edit.editId)! as { state: OfflineEditRecord["state"] }).state = "APPLIED";
        return "v7";
      },
      apply: async () => { dispatches++; return { outcome: "APPLIED" as const, receipt: "receipt" }; },
    });

    expect(result).toEqual([{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }]);
    expect(store.expectedStates).toEqual(["PENDING"]);
    expect(dispatches).toBe(0);
  });

  it("rechecks revocation after the pre-dispatch fence and never applies after a rights change during storage", async () => {
    let revoked = false;
    class RevokingFenceStore extends MemoryStore {
      override async compareAndSet(expected: OfflineEditRecord, replacement: OfflineEditRecord): Promise<boolean> {
        const committed = await super.compareAndSet(expected, replacement);
        if (committed && replacement.state === "OUTCOME_UNKNOWN") revoked = true;
        return committed;
      }
    }

    const { queue, store } = await createQueue(new RevokingFenceStore());
    await queue.enqueue(edit);
    let authorizationReads = 0;
    let dispatches = 0;
    const result = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => {
        authorizationReads++;
        return revoked ? { authorized: false, disposition: "REVOKED" as const }
          : { authorized: true, disposition: "AUTHORIZED" as const };
      },
      readCurrentVersion: async () => "v7",
      apply: async () => { dispatches++; return { outcome: "APPLIED" as const, receipt: "receipt" }; },
    });

    expect(result).toEqual([{ editId: edit.editId, state: "REVOKED" }]);
    expect(authorizationReads).toBe(3);
    expect(dispatches).toBe(0);
    expect(store.records.get(edit.editId)?.state).toBe("REVOKED");
  });

  it("fails closed when the pre-dispatch CAS throws and can retry while the edit remains pending", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    store.failNextCas = true;
    let dispatches = 0;
    const adapter = {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => { dispatches++; return { outcome: "APPLIED" as const, receipt: "receipt" }; },
    };

    expect(await replayAfterExplicitReview(queue, scope, adapter)).toMatchObject([{ state: "OUTCOME_UNKNOWN" }]);
    expect(store.records.get(edit.editId)?.state).toBe("PENDING");
    expect(dispatches).toBe(0);

    expect(await replayAfterExplicitReview(queue, scope, adapter)).toMatchObject([{ state: "APPLIED", receipt: "receipt" }]);
    expect(dispatches).toBe(1);
  });

  it("keeps the durable unknown fence when the post-dispatch result CAS throws", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    let dispatches = 0;
    const adapter = {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => {
        dispatches++;
        store.failNextCas = true;
        return { outcome: "APPLIED" as const, receipt: "receipt" };
      },
    };

    expect(await replayAfterExplicitReview(queue, scope, adapter)).toMatchObject([{ state: "OUTCOME_UNKNOWN" }]);
    expect(store.records.get(edit.editId)?.state).toBe("OUTCOME_UNKNOWN");
    expect(await replayAfterExplicitReview(queue, scope, adapter)).toEqual([]);
    expect(dispatches).toBe(1);
  });

  it("snapshots apply outcome and receipt once before persisting replay state", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    let outcomeReads = 0;
    let receiptReads = 0;

    const result = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => ({
        get outcome(): "APPLIED" | "CONFLICT" {
          outcomeReads++;
          return outcomeReads === 1 ? "APPLIED" : "CONFLICT";
        },
        get receipt(): string {
          receiptReads++;
          return receiptReads === 1 ? "receipt-first" : "receipt-second";
        },
      }),
    });

    expect(result).toEqual([{ editId: edit.editId, state: "APPLIED", receipt: "receipt-first" }]);
    expect(outcomeReads).toBe(1);
    expect(receiptReads).toBe(1);
    expect(store.records.get(edit.editId)?.state).toBe("APPLIED");
    expect(await queue.readEdits(scope)).toMatchObject([{ edit, state: "APPLIED" }]);
  });

  it("keeps a conflict that also claims an applied receipt unknown and prevents rebasing", async () => {
    const { queue } = await createQueue();
    await queue.enqueue(edit);
    let dispatches = 0;
    const adapter: OfflineEditReplayAdapter<typeof edit.payload, string> = {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => edit.expectedVersion,
      apply: async () => {
        dispatches++;
        return { outcome: "CONFLICT", receipt: "unexpected-application-receipt" };
      },
    };

    await expect(replayAfterExplicitReview(queue, scope, adapter))
      .resolves.toEqual([{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }]);
    await expect(queue.resolveConflict({ ...edit, idempotencyKey: "rebased-key", expectedVersion: "v8" }))
      .rejects.toThrow(/requires a conflicted edit/u);
    await expect(replayAfterExplicitReview(queue, scope, adapter)).resolves.toEqual([]);
    expect(dispatches).toBe(1);
    expect(await queue.readEdits(scope)).toMatchObject([{ edit, state: "OUTCOME_UNKNOWN" }]);
  });

  it("keeps malformed version and apply observations out of conflict or success states", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    let applyCount = 0;
    let authorizationReads = 0;
    const unknownVersion = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => { authorizationReads++; return { authorized: true }; },
      readCurrentVersion: async () => ({ disposition: "CURRENT", version: "   " }),
      apply: async () => { applyCount++; return { outcome: "APPLIED", receipt: "receipt" }; },
    });
    expect(unknownVersion[0]?.state).toBe("VERSION_UNKNOWN");
    expect(store.records.get(edit.editId)?.state).toBe("PENDING");
    expect(applyCount).toBe(0);

    const paddedVersion = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => { authorizationReads++; return { authorized: true }; },
      readCurrentVersion: async () => " revision-7 ",
      apply: async () => { applyCount++; return { outcome: "APPLIED", receipt: "receipt" }; },
    });
    expect(paddedVersion[0]?.state).toBe("VERSION_UNKNOWN");
    expect(store.records.get(edit.editId)?.state).toBe("PENDING");
    expect(authorizationReads).toBe(2);
    expect(applyCount).toBe(0);

    const malformedAck = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async () => ({ outcome: "APPLIED" }) as { outcome: "APPLIED"; receipt: string },
    });
    expect(malformedAck[0]?.state).toBe("OUTCOME_UNKNOWN");
    expect(store.records.get(edit.editId)?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("snapshots authorization fields once before evaluating replay", async () => {
    const { queue, store } = await createQueue();
    await queue.enqueue(edit);
    const authorizationReads: Array<{ authorized: number; disposition: number }> = [];
    const result = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => {
        let authorizedReads = 0;
        let dispositionReads = 0;
        authorizationReads.push({ authorized: 0, disposition: 0 });
        const index = authorizationReads.length - 1;
        return {
          get authorized(): boolean {
            authorizedReads++;
            authorizationReads[index]!.authorized = authorizedReads;
            // Expose a changing adapter readback if the queue accesses this
            // property repeatedly while validating the same observation.
            return authorizedReads === 1 || authorizedReads >= 4;
          },
          get disposition(): "AUTHORIZED" {
            dispositionReads++;
            authorizationReads[index]!.disposition = dispositionReads;
            return "AUTHORIZED";
          },
        };
      },
      readCurrentVersion: async () => "v7",
      apply: async () => ({ outcome: "APPLIED", receipt: "receipt" }),
    });

    expect(result).toEqual([{ editId: edit.editId, state: "APPLIED", receipt: "receipt" }]);
    expect(authorizationReads).toEqual([
      { authorized: 1, disposition: 1 },
      { authorized: 1, disposition: 1 },
      { authorized: 1, disposition: 1 },
    ]);
    expect(store.records.get(edit.editId)?.state).toBe("APPLIED");
  });

  it("allows a failed local persistence attempt to be retried without losing the edit", async () => {
    const { queue, store } = await createQueue();
    store.failNextPut = true;
    await expect(queue.enqueue(edit)).rejects.toThrow("local storage unavailable");
    expect(await queue.hasDirtyEdits(scope)).toBe(false);
    await queue.enqueue(edit);
    expect(await queue.hasDirtyEdits(scope)).toBe(true);
    const result = await replayAfterExplicitReview(queue, scope, {
      reauthorize: async () => ({ authorized: true }),
      readCurrentVersion: async () => "v7",
      apply: async (queued) => ({ outcome: "APPLIED", receipt: queued.idempotencyKey }),
    });
    expect(result[0]).toMatchObject({ state: "APPLIED", receipt: "idem-1" });
    expect(await queue.hasDirtyEdits(scope)).toBe(false);
  });

  it("rejects an extractable key so queue payload confidentiality survives host storage inspection", async () => {
    const key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, true, ["encrypt", "decrypt"]);
    expect(() => new OfflineEditQueue({ store: new MemoryStore(), encryptionKey: key }))
      .toThrow("non-extractable AES-GCM key");
    expect(OfflineEditQueueError).toBeDefined();
  });
});
