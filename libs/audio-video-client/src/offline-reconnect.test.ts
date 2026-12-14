import { beforeEach, describe, expect, it } from "vitest";
import {
  OfflineEditQueue,
  type OfflineEditRecord,
  type OfflineEditScope,
  type OfflineEditStore,
} from "./offline-edit-queue.js";
import {
  OfflineReconnectCoordinator,
  type OfflineReconnectOperations,
} from "./offline-reconnect.js";

const scope: OfflineEditScope = { tenantId: "tenant-a", projectId: "project-a" };
const edit = {
  ...scope, editId: "edit-a", idempotencyKey: "idem-a", expectedVersion: "revision-7",
  payload: { operation: "move-clip", clipId: "clip-a", position: 4 },
} as const;

class MemoryStore implements OfflineEditStore {
  readonly records = new Map<string, OfflineEditRecord>();
  async list(query: OfflineEditScope): Promise<readonly OfflineEditRecord[]> {
    return [...this.records.values()].filter((record) => record.tenantId === query.tenantId && record.projectId === query.projectId);
  }
  async insert(record: OfflineEditRecord, maximumEntries: number): Promise<boolean> {
    if ([...this.records.values()].some((item) => item.tenantId === record.tenantId && item.projectId === record.projectId
      && (item.editId === record.editId || item.idempotencyKey === record.idempotencyKey))) return false;
    if ([...this.records.values()].filter((item) => item.tenantId === record.tenantId && item.projectId === record.projectId).length >= maximumEntries) return false;
    this.records.set(record.editId, record);
    return true;
  }
  async put(record: OfflineEditRecord): Promise<void> { this.records.set(record.editId, record); }
  async compareAndSet(expected: OfflineEditRecord, replacement: OfflineEditRecord): Promise<boolean> {
    const current = this.records.get(expected.editId);
    if (!current || current.tenantId !== expected.tenantId || current.projectId !== expected.projectId
      || current.editId !== expected.editId || current.idempotencyKey !== expected.idempotencyKey
      || current.expectedVersion !== expected.expectedVersion || current.state !== expected.state
      || current.envelopeVersion !== expected.envelopeVersion
      || replacement.tenantId !== expected.tenantId || replacement.projectId !== expected.projectId
      || replacement.editId !== expected.editId
      || [...this.records.values()].some((item) => item.tenantId === replacement.tenantId
        && item.projectId === replacement.projectId && item.editId !== replacement.editId
        && item.idempotencyKey === replacement.idempotencyKey)) return false;
    this.records.set(replacement.editId, replacement);
    return true;
  }
  async remove(_scope: OfflineEditScope, editId: string): Promise<void> { this.records.delete(editId); }
}

describe("OfflineReconnectCoordinator", () => {
  let store: MemoryStore;
  let key: CryptoKey;
  beforeEach(async () => {
    store = new MemoryStore();
    key = await globalThis.crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
  });

  async function queue(editStore: OfflineEditStore = store): Promise<OfflineEditQueue> {
    return new OfflineEditQueue({ store: editStore, encryptionKey: key });
  }
  function operations(overrides: Partial<OfflineReconnectOperations<typeof edit.payload>> = {}): OfflineReconnectOperations<typeof edit.payload> {
    return {
      reauthorize: async (queued) => ({ ...scope, disposition: "AUTHORIZED" }),
      readProjectVersion: async () => ({ ...scope, disposition: "CURRENT", version: "revision-7" }),
      applyEdit: async (queued) => ({ ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
        expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: `receipt:${queued.idempotencyKey}`, replayed: false }),
      ...overrides,
    };
  }

  it("preserves dirty offline state and reports unavailable when no canonical project operation is available", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const coordinator = new OfflineReconnectCoordinator(q, scope);
    await expect(coordinator.reconnect(false)).resolves.toEqual({ status: "OFFLINE", dirty: true });
    await expect(coordinator.reconnect(true, { reviewedQueue: await q.readEdits(scope) })).resolves.toEqual({ status: "UNAVAILABLE",
      reason: "CANONICAL_PROJECT_EDIT_OPERATION_UNAVAILABLE", dirty: true });
  });

  it("reports an unavailable local queue read as dirty without consulting remote edit ports", async () => {
    let authorizationReads = 0;
    let versionReads = 0;
    let applyCalls = 0;
    const rejectingStore: OfflineEditStore = {
      list: async () => { throw new Error("private storage detail"); },
      insert: (record, maximumEntries) => store.insert(record, maximumEntries),
      put: (record) => store.put(record),
      compareAndSet: (expected, replacement) => store.compareAndSet(expected, replacement),
      remove: (targetScope, editId) => store.remove(targetScope, editId),
    };
    const coordinator = new OfflineReconnectCoordinator(await queue(rejectingStore), scope, operations({
      reauthorize: async () => { authorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      readProjectVersion: async () => {
        versionReads++;
        return { ...scope, disposition: "CURRENT", version: "revision-7" };
      },
      applyEdit: async (queued) => {
        applyCalls++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "unexpected", replayed: false };
      },
    }));

    await expect(coordinator.reconnect(true, { reviewedQueue: [] })).resolves.toEqual({
      status: "UNAVAILABLE", reason: "OFFLINE_EDIT_STORE_UNAVAILABLE", dirty: true,
    });
    expect({ authorizationReads, versionReads, applyCalls }).toEqual({
      authorizationReads: 0, versionReads: 0, applyCalls: 0,
    });
  });

  it("keeps the reviewed edit pending when the replay snapshot cannot be read", async () => {
    let readsUntilFailure = Number.POSITIVE_INFINITY;
    const flakyStore: OfflineEditStore = {
      list: async (query) => {
        if (--readsUntilFailure === 0) throw new Error("private storage detail");
        return store.list(query);
      },
      insert: (record, maximumEntries) => store.insert(record, maximumEntries),
      put: (record) => store.put(record),
      compareAndSet: (expected, replacement) => store.compareAndSet(expected, replacement),
      remove: (query, editId) => store.remove(query, editId),
    };
    const q = await queue(flakyStore);
    await q.enqueue(edit);
    const reviewedQueue = await q.readEdits<typeof edit.payload>(scope);
    readsUntilFailure = 2;
    let authorizations = 0;
    let dispatches = 0;
    const coordinator = new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => { authorizations++; return { ...scope, disposition: "AUTHORIZED" }; },
      applyEdit: async (queued) => {
        dispatches++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "persisted-receipt", replayed: false };
      },
    }));

    await expect(coordinator.reconnect(true, { reviewedQueue })).resolves.toEqual({
      status: "UNAVAILABLE", reason: "OFFLINE_EDIT_STORE_UNAVAILABLE", dirty: true,
    });
    expect({ authorizations, dispatches }).toEqual({ authorizations: 0, dispatches: 0 });
    expect(await q.readEdits(scope)).toMatchObject([{ edit, state: "PENDING" }]);

    await expect(coordinator.reconnect(true, { reviewedQueue })).resolves.toMatchObject({
      status: "RECONNECTED", dirty: false, results: [{ editId: edit.editId, state: "APPLIED" }],
    });
    expect(dispatches).toBe(1);
  });

  it("reports a failed post-replay dirty read as unavailable while preserving the applied result", async () => {
    let listReads = 0;
    let failOnListRead = Number.POSITIVE_INFINITY;
    const flakyStore: OfflineEditStore = {
      list: async (query) => {
        listReads++;
        if (listReads === failOnListRead) throw new Error("private storage detail");
        return store.list(query);
      },
      insert: (record, maximumEntries) => store.insert(record, maximumEntries),
      put: (record) => store.put(record),
      compareAndSet: (expected, replacement) => store.compareAndSet(expected, replacement),
      remove: (_scope, editId) => store.remove(_scope, editId),
    };
    const q = await queue(flakyStore);
    await q.enqueue(edit);
    const reviewedQueue = await q.readEdits<typeof edit.payload>(scope);
    // Reconnect performs an initial dirty read, a replay snapshot, then the
    // final dirty read after the apply result has been persisted.
    failOnListRead = listReads + 3;
    let applyCalls = 0;
    const coordinator = new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => {
        applyCalls++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "persisted-receipt", replayed: false };
      },
    }));

    await expect(coordinator.reconnect(true, { reviewedQueue })).resolves.toEqual({
      status: "UNAVAILABLE", reason: "OFFLINE_EDIT_STORE_UNAVAILABLE", dirty: true,
    });
    expect(applyCalls).toBe(1);
    expect(listReads).toBe(failOnListRead);
    expect(await q.readEdits(scope)).toMatchObject([{ edit, state: "APPLIED" }]);
  });

  it("does not send queued private edits to remote operations while still offline", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let remoteCalls = 0;
    const coordinator = new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async (...args) => { remoteCalls++; return operations().reauthorize(...args); },
      readProjectVersion: async (...args) => { remoteCalls++; return operations().readProjectVersion(...args); },
      applyEdit: async (...args) => { remoteCalls++; return operations().applyEdit(...args); },
    }));

    await expect(coordinator.reconnect(false, { reviewedQueue: await q.readEdits(scope) }))
      .resolves.toEqual({ status: "OFFLINE", dirty: true });
    expect(remoteCalls).toBe(0);
    expect(await q.readEdits(scope)).toMatchObject([{ edit, state: "PENDING" }]);
  });

  it("requires an explicit host review action before an online reconnect can submit a draft", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let versionReads = 0;
    let authorizationReads = 0;
    let applyCalls = 0;
    const coordinator = new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => { versionReads++; return { ...scope, disposition: "CURRENT", version: edit.expectedVersion }; },
      reauthorize: async () => { authorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      applyEdit: async () => { applyCalls++; return { ...scope, editId: edit.editId,
        idempotencyKey: edit.idempotencyKey, expectedVersion: edit.expectedVersion,
        outcome: "APPLIED", receipt: "fixture-receipt", replayed: false }; },
    }));

    await expect(coordinator.reconnect(true)).resolves.toEqual({ status: "REVIEW_REQUIRED", dirty: true });
    expect(await q.readEdits(scope)).toMatchObject([{ edit, state: "PENDING" }]);
    expect({ versionReads, authorizationReads, applyCalls }).toEqual({ versionReads: 0, authorizationReads: 0, applyCalls: 0 });

    const submitted = await coordinator.reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(submitted).toMatchObject({ status: "RECONNECTED", dirty: false,
      results: [{ editId: edit.editId, state: "APPLIED" }] });
    expect(applyCalls).toBe(1);
  });

  it("requires another review when a draft is added after the host read the queue", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const reviewedQueue = await q.readEdits<typeof edit.payload>(scope);
    const addedAfterReview = { ...edit, editId: "edit-added", idempotencyKey: "idem-added" };
    await q.enqueue(addedAfterReview);
    let versionReads = 0;
    let authorizationReads = 0;
    let applyCalls = 0;
    const coordinator = new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => {
        versionReads++;
        return { ...scope, disposition: "CURRENT", version: edit.expectedVersion };
      },
      reauthorize: async () => { authorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      applyEdit: async (queued) => {
        applyCalls++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "fixture-receipt", replayed: false };
      },
    }));

    await expect(coordinator.reconnect(true, { reviewedQueue })).resolves.toEqual({
      status: "REVIEW_REQUIRED", dirty: true,
    });
    expect({ versionReads, authorizationReads, applyCalls }).toEqual({ versionReads: 0, authorizationReads: 0, applyCalls: 0 });
    expect(await q.readEdits(scope)).toMatchObject([
      { edit, state: "PENDING" },
      { edit: addedAfterReview, state: "PENDING" },
    ]);
  });

  it("snapshots every reviewed edit before async queue verification can observe later mutations", async () => {
    const q = await queue();
    const secondEdit = { ...edit, editId: "edit-b", idempotencyKey: "idem-b",
      payload: { ...edit.payload, position: 8 } };
    await q.enqueue(edit);
    await q.enqueue(secondEdit);
    const reviewedQueue = (await q.readEdits<typeof edit.payload>(scope)).map(({ edit: queuedEdit, state }) => ({
      edit: { ...queuedEdit, payload: { ...queuedEdit.payload } }, state,
    }));
    const laterReview = reviewedQueue[1]!;
    const mutablePayload = laterReview.edit.payload as { position: number };
    // The owner reviewed position 999, which does not match the encrypted row.
    // A caller mutation after reconnect starts must not replace that observation
    // while verification of the first row is awaiting WebCrypto.
    mutablePayload.position = 999;

    const originalCryptoDescriptor = Object.getOwnPropertyDescriptor(globalThis, "crypto");
    if (!originalCryptoDescriptor?.configurable) throw new Error("test crypto property cannot be restored");
    const nativeCrypto = globalThis.crypto;
    let notifyDecryptStarted!: () => void;
    const decryptStarted = new Promise<void>((resolve) => { notifyDecryptStarted = resolve; });
    let releaseDecrypt!: () => void;
    const decryptGate = new Promise<void>((resolve) => { releaseDecrypt = resolve; });
    let holdFirstDecrypt = true;
    const gatedSubtle = new Proxy(nativeCrypto.subtle, {
      get(target, property) {
        if (property !== "decrypt") {
          const value = Reflect.get(target, property, target) as unknown;
          return typeof value === "function" ? value.bind(target) : value;
        }
        return async (...args: Parameters<SubtleCrypto["decrypt"]>) => {
          if (holdFirstDecrypt) {
            holdFirstDecrypt = false;
            notifyDecryptStarted();
            await decryptGate;
          }
          return target.decrypt(...args);
        };
      },
    }) as SubtleCrypto;
    const gatedCrypto = new Proxy(nativeCrypto, {
      get(target, property) {
        if (property === "subtle") return gatedSubtle;
        const value = Reflect.get(target, property, target) as unknown;
        return typeof value === "function" ? value.bind(target) : value;
      },
    }) as Crypto;

    let applyCalls = 0;
    let result: Awaited<ReturnType<OfflineReconnectCoordinator<typeof edit.payload>["reconnect"]>>;
    try {
      Object.defineProperty(globalThis, "crypto", {
        configurable: true,
        enumerable: originalCryptoDescriptor.enumerable,
        writable: true,
        value: gatedCrypto,
      });
      const replayQueue = await queue();
      const pending = new OfflineReconnectCoordinator(replayQueue, scope, operations({
        applyEdit: async (...args) => { applyCalls++; return operations().applyEdit(...args); },
      })).reconnect(true, { reviewedQueue });
      await decryptStarted;
      // This now matches the stored row but is not the value the owner reviewed.
      mutablePayload.position = 8;
      releaseDecrypt();
      result = await pending;
    } finally {
      releaseDecrypt();
      Object.defineProperty(globalThis, "crypto", originalCryptoDescriptor);
    }

    expect(result).toEqual({ status: "REVIEW_REQUIRED", dirty: true });
    expect(applyCalls).toBe(0);
    expect(await q.readEdits(scope)).toMatchObject([
      { edit, state: "PENDING" },
      { edit: secondEdit, state: "PENDING" },
    ]);
  });

  it("keeps the constructor-time tenant and project scope when the caller mutates its input", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const mutableScope = { ...scope };
    const observedScopes: OfflineEditScope[] = [];
    const coordinator = new OfflineReconnectCoordinator(q, mutableScope, operations({
      reauthorize: async (queued) => {
        observedScopes.push({ tenantId: queued.tenantId, projectId: queued.projectId });
        return { ...scope, disposition: "AUTHORIZED" };
      },
      readProjectVersion: async (queriedScope) => {
        observedScopes.push({ ...queriedScope });
        return { ...scope, disposition: "CURRENT", version: edit.expectedVersion };
      },
      applyEdit: async (queued) => {
        observedScopes.push({ tenantId: queued.tenantId, projectId: queued.projectId });
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "receipt", replayed: false };
      },
    }));

    mutableScope.tenantId = "tenant-other";
    mutableScope.projectId = "project-other";
    const result = await coordinator.reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result).toMatchObject({ status: "RECONNECTED", dirty: false,
      results: [{ editId: edit.editId, state: "APPLIED" }] });
    expect(observedScopes).toEqual([scope, scope, scope, scope, scope]);
  });

  it("validates the copied scope rather than rereading caller getters", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let tenantReads = 0;
    const getterScope = {
      get tenantId() {
        tenantReads += 1;
        return tenantReads === 1 ? scope.tenantId : "tenant-other";
      },
      projectId: scope.projectId,
    };
    const coordinator = new OfflineReconnectCoordinator(q, getterScope);

    await expect(coordinator.reconnect(false)).resolves.toEqual({ status: "OFFLINE", dirty: true });
    expect(tenantReads).toBe(1);
  });

  it("preserves legacy stores but reports unavailable before authority reads when replay CAS is unsupported", async () => {
    const legacyStore: OfflineEditStore = {
      list: (query) => store.list(query),
      insert: (record, maximumEntries) => store.insert(record, maximumEntries),
      put: (record) => store.put(record),
      remove: (query, editId) => store.remove(query, editId),
    };
    const q = await queue(legacyStore);
    await q.enqueue(edit);
    let authorityReads = 0;
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => { authorityReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      readProjectVersion: async () => { authorityReads++; return { ...scope, disposition: "CURRENT", version: "revision-7" }; },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result).toEqual({ status: "UNAVAILABLE", reason: "OFFLINE_STORE_CAS_UNAVAILABLE", dirty: true,
      results: [{ editId: edit.editId, state: "STORE_CAS_UNAVAILABLE" }] });
    expect(authorityReads).toBe(0);
    expect(applyCount).toBe(0);
    expect(store.records.get(edit.editId)?.state).toBe("PENDING");
  });

  it("records stale authorization as revoked without applying any local edit", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const adapter = operations({
      reauthorize: async () => ({ ...scope, disposition: "REVOKED" }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    });
    const result = await new OfflineReconnectCoordinator(q, scope, adapter).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") expect(result.results[0]?.state).toBe("REVOKED");
    expect(applyCount).toBe(0);
    expect((await q.readEdits(scope))[0]?.state).toBe("REVOKED");
    const afterRestart = await new OfflineReconnectCoordinator(await queue(), scope, operations({
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(afterRestart.status).toBe("RECONNECTED");
    if (afterRestart.status === "RECONNECTED") expect(afterRestart.results).toEqual([]);
    expect(applyCount).toBe(0);
  });

  it("does not read the canonical revision before current project access is authorized", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let versionReads = 0;
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => { versionReads++; return { ...scope, disposition: "CURRENT", version: edit.expectedVersion }; },
      reauthorize: async () => ({ ...scope, disposition: "REVOKED" }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") expect(result.results[0]?.state).toBe("REVOKED");
    expect(versionReads).toBe(0);
    expect(applyCount).toBe(0);
    expect((await q.readEdits(scope))[0]?.state).toBe("REVOKED");
  });

  it("revalidates rights after version preflight and does not replay a revoke observed before dispatch", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let revokedDuringVersionRead = false;
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => {
        revokedDuringVersionRead = true;
        return { ...scope, disposition: "CURRENT", version: "revision-7" };
      },
      reauthorize: async () => ({ ...scope, disposition: revokedDuringVersionRead ? "REVOKED" : "AUTHORIZED" }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") expect(result.results[0]?.state).toBe("REVOKED");
    expect(applyCount).toBe(0);
    expect((await q.readEdits(scope))[0]?.state).toBe("REVOKED");
  });

  it("keeps the decrypted edit immutable across authorization checks and effect dispatch", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async (queued) => {
        const mutable = queued as unknown as { expectedVersion: string; payload: { position: number } };
        try { mutable.expectedVersion = "revision-other"; } catch { /* readonly contract enforced at runtime */ }
        try { mutable.payload.position = 999; } catch { /* readonly payload enforced at runtime */ }
        return { ...scope, disposition: "AUTHORIZED" };
      },
      applyEdit: async (queued) => {
        applyCount++;
        expect(queued.expectedVersion).toBe("revision-7");
        expect(queued.payload.position).toBe(4);
        return operations().applyEdit(queued);
      },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") expect(result.results[0]?.state).toBe("APPLIED");
    expect(applyCount).toBe(1);
  });

  it("keeps authorization and version uncertainty distinct and prevents dispatch", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const authUnknown = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => ({ ...scope, disposition: "UNKNOWN" }),
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(authUnknown.status).toBe("RECONNECTED");
    if (authUnknown.status === "RECONNECTED") expect(authUnknown.results[0]?.state).toBe("AUTHORIZATION_UNKNOWN");
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    const authRecovered = await new OfflineReconnectCoordinator(q, scope, operations()).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(authRecovered.status).toBe("RECONNECTED");
    if (authRecovered.status === "RECONNECTED") expect(authRecovered.results[0]?.state).toBe("APPLIED");

    store = new MemoryStore();
    const versionQueue = await queue();
    await versionQueue.enqueue(edit);
    const versionUnknown = await new OfflineReconnectCoordinator(versionQueue, scope, operations({
      readProjectVersion: async () => ({ ...scope, disposition: "UNKNOWN" }),
    })).reconnect(true, { reviewedQueue: await versionQueue.readEdits(scope) });
    expect(versionUnknown.status).toBe("RECONNECTED");
    if (versionUnknown.status === "RECONNECTED") expect(versionUnknown.results[0]?.state).toBe("VERSION_UNKNOWN");
    expect((await versionQueue.readEdits(scope))[0]?.state).toBe("PENDING");
    const versionRecovered = await new OfflineReconnectCoordinator(versionQueue, scope, operations()).reconnect(true, { reviewedQueue: await versionQueue.readEdits(scope) });
    expect(versionRecovered.status).toBe("RECONNECTED");
    if (versionRecovered.status === "RECONNECTED") expect(versionRecovered.results[0]?.state).toBe("APPLIED");
  });

  it("recovers from transient version and authorization read failures without losing the pending edit", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;

    const versionFailure = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => { throw new Error("temporary version read failure"); },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(versionFailure).toMatchObject({ status: "RECONNECTED", dirty: true,
      results: [{ editId: edit.editId, state: "VERSION_UNKNOWN" }] });
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(applyCount).toBe(0);

    const authorizationFailure = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => { throw new Error("temporary authorization read failure"); },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(authorizationFailure).toMatchObject({ status: "RECONNECTED", dirty: true,
      results: [{ editId: edit.editId, state: "AUTHORIZATION_UNKNOWN" }] });
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(applyCount).toBe(0);

    const recovered = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(recovered).toMatchObject({ status: "RECONNECTED", dirty: false,
      results: [{ editId: edit.editId, state: "APPLIED", receipt: "receipt:idem-a" }] });
    expect(applyCount).toBe(1);
    expect((await q.readEdits(scope))[0]?.state).toBe("APPLIED");
  });

  it("keeps malformed authorization readback unknown instead of recording a false revocation", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const malformed = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => ({ ...scope, disposition: "ALLOW" } as never),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(malformed.status).toBe("RECONNECTED");
    if (malformed.status === "RECONNECTED") {
      expect(malformed.results[0]?.state).toBe("AUTHORIZATION_UNKNOWN");
    }
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(applyCount).toBe(0);

    const recovered = await new OfflineReconnectCoordinator(q, scope, operations()).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(recovered.status).toBe("RECONNECTED");
    if (recovered.status === "RECONNECTED") expect(recovered.results[0]?.state).toBe("APPLIED");
  });

  it("uses one authorization disposition snapshot when the adapter returns an accessor", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let dispositionReads = 0;
    let applyCount = 0;
    const revoked = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => ({
        ...scope,
        get disposition() {
          dispositionReads++;
          return dispositionReads === 1 ? "REVOKED" : "AUTHORIZED";
        },
      }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(revoked).toMatchObject({ status: "RECONNECTED", dirty: true,
      results: [{ editId: edit.editId, state: "REVOKED" }] });
    expect(dispositionReads).toBe(1);
    expect(applyCount).toBe(0);
    expect((await q.readEdits(scope))[0]?.state).toBe("REVOKED");
  });

  it("keeps wrong-project authorization readback unknown without applying or revoking the edit", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const wrongProject = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => ({ ...scope, projectId: "project-other", disposition: "AUTHORIZED" }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(wrongProject.status).toBe("RECONNECTED");
    if (wrongProject.status === "RECONNECTED") {
      expect(wrongProject.results[0]?.state).toBe("AUTHORIZATION_UNKNOWN");
    }
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(applyCount).toBe(0);
  });

  it("keeps wrong-project version readback unknown without authorizing or applying the edit", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let authorizationReads = 0;
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => ({ ...scope, projectId: "project-other", disposition: "CURRENT", version: "revision-7" }),
      reauthorize: async () => { authorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") {
      expect(result.results).toEqual([{ editId: edit.editId, state: "VERSION_UNKNOWN" }]);
    }
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(authorizationReads).toBe(1);
    expect(applyCount).toBe(0);
  });

  it("uses one exact version snapshot from host readback accessors", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let versionReads = 0;
    let authorizationReads = 0;
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => ({
        ...scope,
        disposition: "CURRENT" as const,
        get version() {
          versionReads++;
          return versionReads === 1 ? "revision-8" : edit.expectedVersion;
        },
      }),
      reauthorize: async () => {
        authorizationReads++;
        return { ...scope, disposition: "AUTHORIZED" };
      },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result.status).toBe("RECONNECTED");
    if (result.status === "RECONNECTED") {
      expect(result.results).toEqual([{ editId: edit.editId, state: "CONFLICT" }]);
    }
    expect(versionReads).toBe(1);
    expect(authorizationReads).toBe(1);
    expect(applyCount).toBe(0);
    expect((await q.readEdits(scope))[0]?.state).toBe("CONFLICT");
  });

  it("keeps wrong-tenant authorization unknown across queue recreation, then recovers safely", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const wrongTenant = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async () => ({ ...scope, tenantId: "tenant-other", disposition: "AUTHORIZED" }),
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(wrongTenant.status).toBe("RECONNECTED");
    if (wrongTenant.status === "RECONNECTED") {
      expect(wrongTenant.results[0]?.state).toBe("AUTHORIZATION_UNKNOWN");
    }
    expect((await q.readEdits(scope))[0]?.state).toBe("PENDING");
    expect(applyCount).toBe(0);

    const restartedQueue = await queue();
    const recovered = await new OfflineReconnectCoordinator(restartedQueue, scope, operations({
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await restartedQueue.readEdits(scope) });

    expect(recovered.status).toBe("RECONNECTED");
    if (recovered.status === "RECONNECTED") {
      expect(recovered.results[0]).toMatchObject({ state: "APPLIED", receipt: "receipt:idem-a" });
    }
    expect(applyCount).toBe(1);
    expect((await restartedQueue.readEdits(scope))[0]?.state).toBe("APPLIED");
  });

  it("detects version conflict and supports explicit rebase with a fresh idempotency key", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const conflict = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => ({ ...scope, disposition: "CURRENT", version: "revision-8" }),
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(conflict.status).toBe("RECONNECTED");
    if (conflict.status === "RECONNECTED") expect(conflict.results[0]?.state).toBe("CONFLICT");

    await q.resolveConflict({ ...edit, idempotencyKey: "idem-rebased", expectedVersion: "revision-8",
      payload: { ...edit.payload, position: 8 } });
    const applied = await new OfflineReconnectCoordinator(q, scope, operations({
      readProjectVersion: async () => ({ ...scope, disposition: "CURRENT", version: "revision-8" }),
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(applied.status).toBe("RECONNECTED");
    if (applied.status === "RECONNECTED") expect(applied.results[0]).toMatchObject({ state: "APPLIED", receipt: "receipt:idem-rebased" });
  });

  it("keeps an offline edit dirty through conflict resolution, then honors revocation after queue recreation", async () => {
    const offlineQueue = await queue();
    await offlineQueue.enqueue(edit);
    let authorizationReads = 0;
    let versionReads = 0;
    let applyCount = 0;

    const offline = await new OfflineReconnectCoordinator(offlineQueue, scope, operations({
      reauthorize: async () => { authorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      readProjectVersion: async () => { versionReads++; return { ...scope, disposition: "CURRENT", version: "revision-8" }; },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(false);
    expect(offline).toEqual({ status: "OFFLINE", dirty: true });
    expect(authorizationReads).toBe(0);
    expect(versionReads).toBe(0);
    expect(applyCount).toBe(0);

    const conflict = await new OfflineReconnectCoordinator(offlineQueue, scope, operations({
      readProjectVersion: async () => { versionReads++; return { ...scope, disposition: "CURRENT", version: "revision-8" }; },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await offlineQueue.readEdits(scope) });
    expect(conflict.status).toBe("RECONNECTED");
    if (conflict.status === "RECONNECTED") expect(conflict.results).toEqual([{ editId: edit.editId, state: "CONFLICT" }]);
    expect(await offlineQueue.readEdits(scope)).toMatchObject([{ edit, state: "CONFLICT" }]);
    expect(await offlineQueue.hasDirtyEdits(scope)).toBe(true);
    expect(authorizationReads).toBe(0);
    expect(versionReads).toBe(1);
    expect(applyCount).toBe(0);

    const rebasedEdit = { ...edit, idempotencyKey: "idem-rebased", expectedVersion: "revision-8",
      payload: { ...edit.payload, position: 8 } };
    await offlineQueue.resolveConflict(rebasedEdit);
    let reconnectAuthorizationReads = 0;
    let reconnectVersionReads = 0;
    const revoked = await new OfflineReconnectCoordinator(offlineQueue, scope, operations({
      reauthorize: async () => {
        reconnectAuthorizationReads++;
        return { ...scope, disposition: "REVOKED" };
      },
      readProjectVersion: async () => {
        reconnectVersionReads++;
        return { ...scope, disposition: "CURRENT", version: "revision-8" };
      },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await offlineQueue.readEdits(scope) });
    expect(revoked.status).toBe("RECONNECTED");
    if (revoked.status === "RECONNECTED") expect(revoked.results).toEqual([{ editId: edit.editId, state: "REVOKED" }]);
    expect(reconnectVersionReads).toBe(0);
    expect(reconnectAuthorizationReads).toBe(1);
    expect(await offlineQueue.readEdits(scope)).toMatchObject([{ edit: rebasedEdit, state: "REVOKED" }]);
    expect(await offlineQueue.hasDirtyEdits(scope)).toBe(true);
    expect(applyCount).toBe(0);

    // This creates a fresh queue object over the same in-memory store fixture; it does not
    // establish process-restart or durable-store recovery behavior.
    const recreatedQueue = await queue();
    const afterQueueRecreation = await new OfflineReconnectCoordinator(recreatedQueue, scope, operations({
      reauthorize: async () => { reconnectAuthorizationReads++; return { ...scope, disposition: "AUTHORIZED" }; },
      readProjectVersion: async () => { reconnectVersionReads++; return { ...scope, disposition: "CURRENT", version: "revision-8" }; },
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await recreatedQueue.readEdits(scope) });
    expect(afterQueueRecreation).toEqual({ status: "RECONNECTED", dirty: true, results: [] });
    expect(reconnectAuthorizationReads).toBe(1);
    expect(reconnectVersionReads).toBe(0);
    expect(applyCount).toBe(0);
    expect(await recreatedQueue.readEdits(scope)).toMatchObject([{ edit: rebasedEdit, state: "REVOKED" }]);
  });

  it("stores lost apply acknowledgment as unknown and never blindly reapplies, including after restart", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const lostAck = operations({ applyEdit: async () => { applyCount++; throw new Error("connection lost after dispatch"); } });
    const first = await new OfflineReconnectCoordinator(q, scope, lostAck).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(first.status).toBe("RECONNECTED");
    if (first.status === "RECONNECTED") expect(first.results[0]?.state).toBe("OUTCOME_UNKNOWN");

    const restartedQueue = await queue(); // same encrypted store/key; new coordinator simulates process restart.
    const resumed = await new OfflineReconnectCoordinator(restartedQueue, scope, operations({
      applyEdit: async (queued) => { applyCount++; return operations().applyEdit(queued); },
    })).reconnect(true, { reviewedQueue: await restartedQueue.readEdits(scope) });
    expect(resumed.status).toBe("RECONNECTED");
    if (resumed.status === "RECONNECTED") expect(resumed.results).toEqual([]);
    expect(applyCount).toBe(1);
    expect((await restartedQueue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("keeps a committed pre-dispatch fence after its CAS acknowledgment is lost", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    let failedAfterCommit = false;
    const ambiguousFenceStore: OfflineEditStore = {
      list: (query) => store.list(query),
      insert: (record, maximumEntries) => store.insert(record, maximumEntries),
      put: (record) => store.put(record),
      remove: (query, editId) => store.remove(query, editId),
      compareAndSet: async (expected, replacement) => {
        const committed = await store.compareAndSet(expected, replacement);
        if (committed && replacement.state === "OUTCOME_UNKNOWN" && !failedAfterCommit) {
          failedAfterCommit = true;
          throw new Error("store acknowledgment lost after durable fence commit");
        }
        return committed;
      },
    };
    const fencedQueue = await queue(ambiguousFenceStore);
    const first = await new OfflineReconnectCoordinator(fencedQueue, scope, operations({
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await fencedQueue.readEdits(scope) });

    expect(first.status).toBe("RECONNECTED");
    if (first.status === "RECONNECTED") {
      expect(first.results).toEqual([{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }]);
    }
    expect(applyCount).toBe(0);
    expect((await fencedQueue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");

    const restartedQueue = await queue();
    const afterRestart = await new OfflineReconnectCoordinator(restartedQueue, scope, operations({
      applyEdit: async (...args) => { applyCount++; return operations().applyEdit(...args); },
    })).reconnect(true, { reviewedQueue: await restartedQueue.readEdits(scope) });
    expect(afterRestart).toEqual({ status: "RECONNECTED", dirty: true, results: [] });
    expect(applyCount).toBe(0);
    expect((await restartedQueue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("treats an applied response without a receipt as unknown and preserves the no-replay fence", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const first = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => {
        applyCount++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "  ", replayed: false };
      },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(first.status).toBe("RECONNECTED");
    if (first.status === "RECONNECTED") expect(first.results[0]?.state).toBe("OUTCOME_UNKNOWN");
    expect((await q.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");

    const recreatedQueue = await queue();
    const afterRecreation = await new OfflineReconnectCoordinator(recreatedQueue, scope, operations({
      applyEdit: async (queued) => {
        applyCount++;
        return operations().applyEdit(queued);
      },
    })).reconnect(true, { reviewedQueue: await recreatedQueue.readEdits(scope) });

    expect(afterRecreation).toEqual({ status: "RECONNECTED", dirty: true, results: [] });
    expect(applyCount).toBe(1);
    expect((await recreatedQueue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("treats a malformed non-string receipt as unknown and preserves the no-replay fence", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const malformedReceipt = operations({
      applyEdit: async (queued) => {
        applyCount++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: 42, replayed: false } as never;
      },
    });

    const first = await new OfflineReconnectCoordinator(q, scope, malformedReceipt).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(first.status).toBe("RECONNECTED");
    if (first.status === "RECONNECTED") expect(first.results[0]?.state).toBe("OUTCOME_UNKNOWN");
    expect((await q.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");

    const recreatedQueue = await queue();
    const afterRecreation = await new OfflineReconnectCoordinator(recreatedQueue, scope, operations({
      applyEdit: async (queued) => {
        applyCount++;
        return operations().applyEdit(queued);
      },
    })).reconnect(true, { reviewedQueue: await recreatedQueue.readEdits(scope) });

    expect(afterRecreation).toEqual({ status: "RECONNECTED", dirty: true, results: [] });
    expect(applyCount).toBe(1);
    expect((await recreatedQueue.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("preserves receipt-backed APPLIED when the host omits replay metadata without inferring it", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let applyCount = 0;
    const first = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => {
        applyCount++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "receipt" } as never;
      },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(first).toMatchObject({ status: "RECONNECTED", dirty: false,
      results: [{ editId: edit.editId, state: "APPLIED", receipt: "receipt" }] });
    if (first.status === "RECONNECTED") expect(first.results[0]).not.toHaveProperty("replayed");
    expect((await q.readEdits(scope))[0]?.state).toBe("APPLIED");

    const restartedQueue = await queue();
    const afterRestart = await new OfflineReconnectCoordinator(restartedQueue, scope, operations({
      applyEdit: async () => { applyCount++; return operations().applyEdit({ ...edit }); },
    })).reconnect(true, { reviewedQueue: await restartedQueue.readEdits(scope) });
    expect(afterRestart).toEqual({ status: "RECONNECTED", dirty: false, results: [] });
    expect(applyCount).toBe(1);
  });

  it("treats a present non-boolean replay flag as unknown", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => ({ ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
        expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "receipt", replayed: "yes" } as never),
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result).toMatchObject({ status: "RECONNECTED", dirty: true,
      results: [{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }] });
    expect((await q.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("treats replay claims on CONFLICT or OUTCOME_UNKNOWN as ambiguous", async () => {
    for (const outcome of ["CONFLICT", "OUTCOME_UNKNOWN"] as const) {
      store = new MemoryStore();
      const q = await queue();
      await q.enqueue(edit);
      const result = await new OfflineReconnectCoordinator(q, scope, operations({
        applyEdit: async (queued) => ({ ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome, replayed: false } as never),
      })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

      expect(result).toMatchObject({ status: "RECONNECTED", dirty: true,
        results: [{ editId: edit.editId, state: "OUTCOME_UNKNOWN" }] });
      expect((await q.readEdits(scope))[0]?.state).toBe("OUTCOME_UNKNOWN");
    }
  });

  it("validates and persists the same single reads of receipt and replay metadata", async () => {
    const q = await queue();
    await q.enqueue(edit);
    let receiptReads = 0;
    let replayedReads = 0;
    const changingFinalityMetadata = operations({
      applyEdit: async (queued) => {
        const response = { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED" as const, receipt: "receipt:placeholder", replayed: false };
        Object.defineProperty(response, "receipt", {
          get: () => ++receiptReads === 1 ? "receipt:exact" : 42,
        });
        Object.defineProperty(response, "replayed", {
          get: () => ++replayedReads === 1 ? true : "invalid",
        });
        return response;
      },
    });

    const result = await new OfflineReconnectCoordinator(q, scope, changingFinalityMetadata).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(receiptReads).toBe(1);
    expect(replayedReads).toBe(1);
    expect(result).toMatchObject({ status: "RECONNECTED", dirty: false,
      results: [{ editId: edit.editId, state: "APPLIED", receipt: "receipt:exact", replayed: true }] });
    expect((await q.readEdits(scope))[0]?.state).toBe("APPLIED");
    expect((await q.readEdits(scope))[0]).not.toHaveProperty("replayed");
  });

  it("resumes a still-pending encrypted edit after restart with the same idempotency key", async () => {
    const originalQueue = await queue();
    await originalQueue.enqueue(edit);
    const restartedQueue = await queue();
    let observedKey = "";
    const resumed = await new OfflineReconnectCoordinator(restartedQueue, scope, operations({
      applyEdit: async (queued) => {
        observedKey = queued.idempotencyKey;
        return operations().applyEdit(queued);
      },
    })).reconnect(true, { reviewedQueue: await restartedQueue.readEdits(scope) });
    expect(observedKey).toBe(edit.idempotencyKey);
    expect(resumed.status).toBe("RECONNECTED");
    if (resumed.status === "RECONNECTED") expect(resumed.results[0]?.state).toBe("APPLIED");
  });

  it("suppresses exact duplicate edits and accepts apply only when response scope and identity match", async () => {
    const q = await queue();
    await q.enqueue(edit);
    await q.enqueue(edit);
    let applyCount = 0;
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => {
        applyCount++;
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "receipt", replayed: false };
      },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(applyCount).toBe(1);
    expect(result.status).toBe("RECONNECTED");

    await q.enqueue({ ...edit, editId: "edit-b", idempotencyKey: "idem-b" });
    const mismatch = await new OfflineReconnectCoordinator(q, scope, operations({
      applyEdit: async (queued) => ({ tenantId: "tenant-other", projectId: scope.projectId, editId: queued.editId,
        idempotencyKey: queued.idempotencyKey, expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "wrong", replayed: false }),
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });
    expect(mismatch.status).toBe("RECONNECTED");
    if (mismatch.status === "RECONNECTED") expect(mismatch.results.find((item) => item.editId === "edit-b")?.state).toBe("OUTCOME_UNKNOWN");
  });

  it("keeps encrypted storage envelope fields out of reconnect operation inputs", async () => {
    const q = await queue();
    await q.enqueue(edit);
    const observed: Record<string, unknown>[] = [];
    const capture = (value: object) => observed.push(value as Record<string, unknown>);
    const result = await new OfflineReconnectCoordinator(q, scope, operations({
      reauthorize: async (queued) => { capture(queued); return { ...scope, disposition: "AUTHORIZED" }; },
      applyEdit: async (queued) => {
        capture(queued);
        return { ...scope, editId: queued.editId, idempotencyKey: queued.idempotencyKey,
          expectedVersion: queued.expectedVersion, outcome: "APPLIED", receipt: "receipt", replayed: false };
      },
    })).reconnect(true, { reviewedQueue: await q.readEdits(scope) });

    expect(result.status).toBe("RECONNECTED");
    expect(observed).toHaveLength(4); // three authorization reads and one apply
    for (const operationInput of observed) {
      expect(Object.keys(operationInput).sort()).toEqual([
        "editId", "expectedVersion", "idempotencyKey", "payload", "projectId", "tenantId",
      ]);
      expect(operationInput.payload).toEqual(edit.payload);
    }
  });
});
