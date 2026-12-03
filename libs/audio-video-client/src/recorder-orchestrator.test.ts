import { afterEach, describe, expect, it, vi } from "vitest";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  ScenarioError,
  changedSceneLineages,
  executeScenario,
  orchestrateScenario,
  recaptureScenario,
  scenesRequiringRecapture,
  selectSceneCaptureWork,
  publishFinalRender,
  createFinalRenderJobSubmission,
  submitFinalRenderJob,
  type Scenario,
} from "./recorder-orchestrator";
import { MediaOperationAmbiguousError } from "./operations";
import {
  CaptureNotAdmittedError,
  CaptureOutcomeUnknownError,
  routedCaptureAdapter,
  type CaptureRequest,
  type CapturedFrame,
} from "./capture-adapters";
import { HttpApiCaptureAdapter } from "./http-capture-adapter";
import { MediaFileCaptureAdapter } from "./file-capture-adapter";

function scenario(overrides: Partial<Scenario> = {}): Scenario {
  const source = (identity: string, sourceVersionRef: string) => ({
    kind: "BROWSER" as const,
    sourceIdentity: identity,
    purposeRef: "purpose/demo-recording",
    exactRightsScope: "rights/demo-recording/v1",
    sourceVersionRef,
    secretsRef: "secrets/demo-host",
    frameClockRef: "clock/demo-host",
  });
  return {
    scenarioId: "demo-1",
    revision: "rev-3",
    actors: [{ actorId: "actor-1", role: "presenter" }],
    scenes: [
      {
        sceneId: "intro",
        sourceRef: source("browser/demo/intro", "intro@v2"),
        actorRefs: ["actor-1"],
        narration: [{ atMillis: 500, trackRef: "narration/intro@v1" }],
        captionRefs: ["captions/intro@v1"],
        durationMillis: 5_000,
      },
      {
        sceneId: "main",
        sourceRef: source("browser/demo/main", "main@v4"),
        actorRefs: ["actor-1"],
        narration: [],
        captionRefs: [],
        durationMillis: 10_000,
      },
    ],
    ...overrides,
  };
}

describe("orchestrateScenario", () => {
  it("two identical runs produce identical scene lineage", () => {
    const a = orchestrateScenario(scenario());
    const b = orchestrateScenario(scenario());
    expect(a.sceneRuns.map((r) => r.lineageId))
      .toEqual(b.sceneRuns.map((r) => r.lineageId));
    expect(b).toEqual(a);
    expect(a.dryRunOnly).toBe(true);
    expect(a.planIdentity).toMatch(/^media\.scenario-plan\.v1:/u);
    expect(a.planIdentity).toBe(b.planIdentity);
    expect(a.sceneRuns[0]!.capturePlan).toEqual({
      kind: "BROWSER",
      sourceIdentity: "browser/demo/intro",
      purposeRef: "purpose/demo-recording",
      exactRightsScope: "rights/demo-recording/v1",
      sourceVersionRef: "intro@v2",
      secretsRef: "secrets/demo-host",
      frameClockRef: "clock/demo-host",
    });
    expect(a.sceneRuns[0]!.narration[0]!.atMillis).toBe(500);
  });

  it("freezes the complete planned data graph after computing its identity", () => {
    const plan = orchestrateScenario(scenario());
    const identity = plan.planIdentity;
    const scene = plan.sceneRuns[0]!;

    expect(Object.isFrozen(plan)).toBe(true);
    expect(Object.isFrozen(plan.sceneRuns)).toBe(true);
    expect(Object.isFrozen(scene)).toBe(true);
    expect(Object.isFrozen(scene.capturePlan)).toBe(true);
    expect(Object.isFrozen(scene.actorBindings)).toBe(true);
    expect(Object.isFrozen(scene.actorBindings[0])).toBe(true);
    expect(Object.isFrozen(scene.narration)).toBe(true);
    expect(Object.isFrozen(scene.narration[0])).toBe(true);
    expect(Object.isFrozen(scene.captionRefs)).toBe(true);

    expect(() => { (scene.capturePlan as { sourceIdentity: string }).sourceIdentity = "changed"; })
      .toThrow(TypeError);
    expect(() => { (scene.narration[0] as { atMillis: number }).atMillis = 1; }).toThrow(TypeError);
    expect(() => { (scene.captionRefs as string[]).push("captions/changed@v1"); }).toThrow(TypeError);
    expect(() => { (plan.sceneRuns as unknown[]).push(scene); }).toThrow(TypeError);
    expect(plan.planIdentity).toBe(identity);
    expect(scene.capturePlan.sourceIdentity).toBe("browser/demo/intro");
    expect(scene.narration[0]!.atMillis).toBe(500);
    expect(scene.captionRefs).toEqual(["captions/intro@v1"]);
  });

  it("a changed scene revision re-plans only that scene's lineage", () => {
    const prior = orchestrateScenario(scenario());
    const next = orchestrateScenario(scenario({
      scenes: [
        { ...scenario().scenes[0]!, sourceRef: { ...scenario().scenes[0]!.sourceRef, sourceVersionRef: "intro@v3" } },
        scenario().scenes[1]!,
      ],
    }));
    const diff = changedSceneLineages(prior, next);
    expect(diff).toEqual({ carried: ["main"], replanned: ["intro"], removed: [] });
    expect(next.sceneRuns[0]!.lineageId).not.toBe(prior.sceneRuns[0]!.lineageId);
    expect(next.sceneRuns[1]!.lineageId).toBe(prior.sceneRuns[1]!.lineageId);
  });

  it.each([
    ["source identity", { sourceRef: { ...scenario().scenes[0]!.sourceRef, sourceIdentity: "browser/demo/replacement" } }],
    ["rights scope", { sourceRef: { ...scenario().scenes[0]!.sourceRef, exactRightsScope: "rights/demo-recording/v2" } }],
    ["narration", { narration: [{ atMillis: 750, trackRef: "narration/intro@v2" }] }],
    ["caption refs", { captionRefs: ["captions/intro@v2"] }],
    ["duration", { durationMillis: 6_000 }],
  ])("replans a scene when its %s changes", (label, change) => {
    const base = scenario();
    const prior = orchestrateScenario(base);
    const next = orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, ...change }, base.scenes[1]!],
    });

    if (label === "source identity") {
      expect(next.sceneRuns[0]!.lineageId).not.toBe(prior.sceneRuns[0]!.lineageId);
    } else {
      expect(next.sceneRuns[0]!.lineageId).toBe(prior.sceneRuns[0]!.lineageId);
    }
    expect(changedSceneLineages(prior, next)).toEqual({ carried: ["main"], replanned: ["intro"], removed: [] });
  });

  it("binds lineage to source kind and identity even when the version label is unchanged", () => {
    const base = scenario();
    const prior = orchestrateScenario(base);
    const changedSource = orchestrateScenario({
      ...base,
      scenes: [{
        ...base.scenes[0]!,
        sourceRef: { ...base.scenes[0]!.sourceRef, kind: "TERMINAL", sourceIdentity: "terminal/demo/intro" },
      }, base.scenes[1]!],
    });

    expect(changedSource.sceneRuns[0]!.sourceRevision).toBe(prior.sceneRuns[0]!.sourceRevision);
    expect(changedSource.sceneRuns[0]!.lineageId).not.toBe(prior.sceneRuns[0]!.lineageId);
    expect(changedSceneLineages(prior, changedSource))
      .toEqual({ carried: ["main"], replanned: ["intro"], removed: [] });
  });

  it("replans when the role bound to a scene actor changes", () => {
    const base = scenario();
    const prior = orchestrateScenario(base);
    const next = orchestrateScenario({
      ...base,
      actors: [{ actorId: "actor-1", role: "narrator" }],
    });
    expect(next.sceneRuns[0]!.actorBindings).toEqual([{ actorId: "actor-1", role: "narrator" }]);
    expect(changedSceneLineages(prior, next)).toEqual({ carried: [], replanned: ["intro", "main"], removed: [] });
  });

  it("changes whole-plan identity when narration changes while keeping per-scene lineage stable", () => {
    const base = scenario();
    const prior = orchestrateScenario(base);
    const next = orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, narration: [{ atMillis: 750, trackRef: "narration/intro@v2" }] }, base.scenes[1]!],
    });
    expect(next.planIdentity).not.toBe(prior.planIdentity);
    expect(next.sceneRuns[0]!.lineageId).toBe(prior.sceneRuns[0]!.lineageId);
    expect(changedSceneLineages(prior, next)).toEqual({
      carried: ["main"], replanned: ["intro"], removed: [],
    });
  });

  it("reports removed scenes so stale scene outputs can be invalidated", () => {
    const prior = orchestrateScenario(scenario());
    const next = orchestrateScenario({ ...scenario(), scenes: [scenario().scenes[0]!] });
    expect(changedSceneLineages(prior, next)).toEqual({
      carried: ["intro"], replanned: [], removed: ["main"],
    });
  });

  it("bounds and validates prior and next plans before computing lineage diffs", () => {
    const plan = orchestrateScenario(scenario());
    const oversized = {
      ...plan,
      sceneRuns: Array.from({ length: 257 }, (_, index) => ({
        ...plan.sceneRuns[0]!, sceneId: `scene-${index}`,
      })),
    } as typeof plan;
    expect(() => changedSceneLineages(oversized, plan))
      .toThrowError(/prior plan exceeds 256 scenes/u);
    expect(() => changedSceneLineages(plan, oversized))
      .toThrowError(/next plan exceeds 256 scenes/u);

    const duplicateScene = {
      ...plan,
      sceneRuns: [plan.sceneRuns[0]!, { ...plan.sceneRuns[1]!, sceneId: "intro" }],
    };
    expect(() => changedSceneLineages(duplicateScene, plan))
      .toThrowError(/prior plan has duplicate sceneId/u);
  });

  it("rejects unresolved actor refs and out-of-bounds narration", () => {
    expect(() => orchestrateScenario(scenario({
      scenes: [{ ...scenario().scenes[0]!, actorRefs: ["ghost"] }],
    }))).toThrowError(ScenarioError);
    expect(() => orchestrateScenario(scenario({
      scenes: [{
        ...scenario().scenes[0]!,
        narration: [{ atMillis: 9_999, trackRef: "t" }],
      }],
    }))).toThrowError(ScenarioError);
  });

  it("requires source admission references before producing a plan", () => {
    const base = scenario();
    const scene = base.scenes[0]!;
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...scene, sourceRef: { ...scene.sourceRef, purposeRef: " " } }, base.scenes[1]!],
    })).toThrowError(/sourceRef\.purposeRef/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...scene, sourceRef: { ...scene.sourceRef, exactRightsScope: " " } }, base.scenes[1]!],
    })).toThrowError(/sourceRef\.exactRightsScope/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...scene, sourceRef: { ...scene.sourceRef, secretsRef: " " } }, base.scenes[1]!],
    })).toThrowError(/sourceRef\.secretsRef/u);
  });

  it("rejects unsupported capture source kinds during planning", () => {
    const base = scenario();
    const scene = base.scenes[0]!;
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{
        ...scene,
        sourceRef: { ...scene.sourceRef, kind: "FIXTURE" },
      }, base.scenes[1]!],
    } as unknown as Scenario)).toThrowError(/supported capture source enum/u);
  });

  it("rejects duplicate scene, actor, and per-scene actor identities", () => {
    const base = scenario();
    expect(() => orchestrateScenario({
      ...base,
      scenes: [base.scenes[0]!, { ...base.scenes[1]!, sceneId: "intro" }],
    })).toThrowError(/duplicate sceneId/u);
    expect(() => orchestrateScenario({
      ...base,
      actors: [{ actorId: "actor-1", role: "presenter" }, { actorId: "actor-1", role: "editor" }],
    })).toThrowError(/duplicate actorId/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, actorRefs: ["actor-1", "actor-1"] }, base.scenes[1]!],
    })).toThrowError(/duplicate actorRef/u);
  });

  it("rejects malformed actor, narration, and caption collections as scenario errors", () => {
    const base = scenario();
    expect(() => orchestrateScenario({
      ...base,
      actors: [null],
    } as unknown as Scenario)).toThrowError(ScenarioError);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, actorRefs: "actor-1" }],
    } as unknown as Scenario)).toThrowError(/actorRefs must be an array/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, narration: [null] }],
    } as unknown as Scenario)).toThrowError(/narration\[0\] must be an object/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, captionRefs: ["captions/intro@v1", " "] }],
    })).toThrowError(/captionRefs\[1\]/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, captionRefs: "captions/intro@v1" }],
    } as unknown as Scenario)).toThrowError(/captionRefs must be an array/u);
  });

  it("bounds scene collections and total serialized plan identity", () => {
    const base = scenario();
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, narration: Array.from({ length: 257 }, () => ({ atMillis: 1, trackRef: "track" })) }],
    })).toThrowError(/narration must contain at most 256/u);
    expect(() => orchestrateScenario({
      ...base,
      scenes: [{ ...base.scenes[0]!, captionRefs: Array.from({ length: 257 }, (_, i) => `caption/${i}`) }],
    })).toThrowError(/captionRefs must contain at most 256/u);
    let laterSceneRead = false;
    const unreadScene = Object.defineProperty({ ...base.scenes[0]! }, "sceneId", {
      get: () => {
        laterSceneRead = true;
        return "unread";
      },
    });
    const oversized = {
      ...base,
      scenes: [
        ...Array.from({ length: 11 }, (_, index) => ({
          ...base.scenes[0]!,
          sceneId: `large-${index}`,
          narration: Array.from({ length: 256 }, () => ({ atMillis: 1, trackRef: "z".repeat(384) })),
        })),
        unreadScene,
      ],
    };
    const stringify = vi.spyOn(JSON, "stringify");
    try {
      expect(() => orchestrateScenario(oversized)).toThrowError(/serialized scenario plan exceeds/u);
      const serializedWholePlan = stringify.mock.calls.some(([value]) =>
        Array.isArray(value) && value.length === 3
        && Array.isArray(value[2]) && value[2].length > 0);
      expect(serializedWholePlan).toBe(false);
      expect(laterSceneRead).toBe(false);
    } finally {
      stringify.mockRestore();
    }
  });
});

describe("recaptureScenario", () => {
  // Deterministic test fixture only; it is not a real host/source capture receipt.
  const frame: CapturedFrame = {
    sourceIdentity: "browser/demo/intro",
    purposeRef: "purpose/demo-recording",
    exactRightsScope: "rights/demo-recording/v1",
    sourceVersionRef: "intro@v2",
    frameClockRef: "clock/demo-host",
    bytes: new Uint8Array([7]),
    capturedAtEpochMillis: 1,
  };

  it("captures admitted scenes only; unadmitted fails closed with no frames", async () => {
    const plan = orchestrateScenario(scenario());
    // This in-memory adapter is a fixture and does not enable a production provider.
    const adapter = { capture: async () => frame };
    // No adapter admitted → zero effects.
    await expect(recaptureScenario(
      plan, { check: () => "NOT_ADMITTED" }, adapter))
      .rejects.toBeInstanceOf(CaptureNotAdmittedError);
    // Selective recapture of a single scene when admitted.
    const single = await recaptureScenario(
      plan, { check: () => "ADMITTED" }, adapter,
      { sceneIds: ["intro"] });
    expect(single).toHaveLength(1);
  });

  it("hands selective recapture to persistence without transferring the caller's frame", async () => {
    const plan = orchestrateScenario(scenario());
    const results = await recaptureScenario(plan, { check: () => "ADMITTED" }, { capture: async () => frame }, {
      sceneIds: ["intro"],
      onCaptured: (run, captured) => {
        expect(run.sceneId).toBe("intro");
        expect(captured.bytes).toEqual(Uint8Array.of(7));
        structuredClone(captured.bytes.buffer, { transfer: [captured.bytes.buffer] });
      },
    });
    expect(results.map((captured) => captured.bytes)).toEqual([Uint8Array.of(7)]);
  });

  it("stops recapture on uncertain persistence without treating it as a denial", async () => {
    const plan = orchestrateScenario(scenario());
    let captureCalls = 0;
    await expect(recaptureScenario(plan, { check: () => "ADMITTED" }, {
      capture: async () => { captureCalls++; return frame; },
    }, {
      onCaptured: () => { throw new CaptureNotAdmittedError("BROWSER", "NOT_ADMITTED"); },
    })).rejects.toMatchObject({ name: "CaptureOutcomeUnknownError", reason: "PERSISTENCE_UNCONFIRMED" });
    expect(captureCalls).toBe(1);
  });

  it.each([Number.NaN, Number.POSITIVE_INFINITY, 0, -1, 1.5, 257])(
    "rejects invalid maxScenes bound %s before eligibility or capture", async (maxScenes) => {
      const plan = orchestrateScenario(scenario());
      let eligibilityCalls = 0;
      let captureCalls = 0;
      const eligibility = { check: () => { eligibilityCalls++; return "ADMITTED" as const; } };
      const adapter = { capture: async () => { captureCalls++; return frame; } };
      await expect(recaptureScenario(plan, eligibility, adapter, { maxScenes }))
        .rejects.toThrow(/maxScenes/u);
      expect(eligibilityCalls).toBe(0);
      expect(captureCalls).toBe(0);
    });

  it.each([
    ["unknown", ["missing-scene"]],
    ["duplicate", ["intro", "intro"]],
  ])("rejects %s scene selectors before any capture", async (_label, sceneIds) => {
    const plan = orchestrateScenario(scenario());
    let eligibilityCalls = 0;
    let captureCalls = 0;
    await expect(recaptureScenario(plan, {
      check: () => { eligibilityCalls++; return "ADMITTED"; },
    }, {
      capture: async () => { captureCalls++; return frame; },
    }, { sceneIds }))
      .rejects.toThrow(ScenarioError);
    expect(eligibilityCalls).toBe(0);
    expect(captureCalls).toBe(0);
  });

  it("preserves selective valid capture in plan order", async () => {
    const plan = orchestrateScenario(scenario());
    const sourceOrder: string[] = [];
    await recaptureScenario(plan, { check: () => "ADMITTED" }, {
      capture: async (request) => {
        sourceOrder.push(request.sourceIdentity);
        return {
          ...frame,
          sourceIdentity: request.sourceIdentity,
          purposeRef: request.purposeRef,
          exactRightsScope: request.exactRightsScope,
          sourceVersionRef: request.sourceVersionRef,
          frameClockRef: request.frameClockRef,
        };
      },
    }, { sceneIds: ["main", "intro"], maxScenes: 2 });
    expect(sourceOrder).toEqual(["browser/demo/intro", "browser/demo/main"]);
  });

  it("recaptures only the changed source scene and retains carried scene lineage", async () => {
    const prior = orchestrateScenario(scenario());
    const next = orchestrateScenario(scenario({
      scenes: [
        { ...scenario().scenes[0]!, sourceRef: { ...scenario().scenes[0]!.sourceRef, sourceVersionRef: "intro@v3" } },
        scenario().scenes[1]!,
      ],
    }));
    const changes = changedSceneLineages(prior, next);
    expect(changes).toEqual({ carried: ["main"], replanned: ["intro"], removed: [] });
    expect(next.sceneRuns.find((run) => run.sceneId === "main")!.lineageId)
      .toBe(prior.sceneRuns.find((run) => run.sceneId === "main")!.lineageId);
    expect(next.sceneRuns.find((run) => run.sceneId === "intro")!.lineageId)
      .not.toBe(prior.sceneRuns.find((run) => run.sceneId === "intro")!.lineageId);

    const admittedRequests: string[] = [];
    const capturedSources: string[] = [];
    const frames = await recaptureScenario(next, {
      check: (request) => {
        admittedRequests.push(request.sourceVersionRef);
        return "ADMITTED";
      },
    }, {
      capture: async (request) => {
        capturedSources.push(request.sourceVersionRef);
        return {
          ...frame,
          sourceIdentity: request.sourceIdentity,
          purposeRef: request.purposeRef,
          exactRightsScope: request.exactRightsScope,
          sourceVersionRef: request.sourceVersionRef,
          frameClockRef: request.frameClockRef,
        };
      },
    }, { sceneIds: changes.replanned, maxScenes: 1 });

    expect(admittedRequests).toEqual(["intro@v3"]);
    expect(capturedSources).toEqual(["intro@v3"]);
    expect(frames).toHaveLength(1);
  });

  it("rejects oversized plans/selectors and malformed plan runs before callbacks", async () => {
    const plan = orchestrateScenario(scenario());
    let eligibilityCalls = 0;
    let captureCalls = 0;
    const eligibility = { check: () => { eligibilityCalls++; return "ADMITTED" as const; } };
    const adapter = { capture: async () => { captureCalls++; return frame; } };
    const oversizedPlan = {
      ...plan,
      sceneRuns: Array.from({ length: 257 }, () => plan.sceneRuns[0]!),
    } as typeof plan;
    await expect(recaptureScenario(oversizedPlan, eligibility, adapter))
      .rejects.toThrow(/exceeds 256 scenes/u);

    const malformedRunPlan = {
      ...plan,
      sceneRuns: [null],
    } as unknown as typeof plan;
    await expect(recaptureScenario(malformedRunPlan, eligibility, adapter))
      .rejects.toThrow(/sceneRuns\[0\] must be an object/u);

    const blankIdentityPlan = {
      ...plan,
      sceneRuns: [{ ...plan.sceneRuns[0]!, sceneId: " " }],
    } as typeof plan;
    await expect(recaptureScenario(blankIdentityPlan, eligibility, adapter))
      .rejects.toThrow(/sceneRuns\[0\]\.sceneId/u);

    await expect(recaptureScenario(plan, eligibility, adapter, {
      sceneIds: Array.from({ length: 257 }, () => "missing"),
    })).rejects.toThrow(/exceeds 256 selectors/u);
    expect(eligibilityCalls).toBe(0);
    expect(captureCalls).toBe(0);
  });
});

describe("recaptureScenario with routed capture adapters", () => {
  const dirs: string[] = [];

  async function tempDir(): Promise<string> {
    const dir = await mkdtemp(join(tmpdir(), "media-recapture-"));
    dirs.push(dir);
    return dir;
  }

  afterEach(async () => {
    await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })));
  });

  function captureRequest(kind: CaptureRequest["kind"], sourceIdentity: string): CaptureRequest {
    return {
      kind,
      sourceIdentity,
      purposeRef: "purpose/recapture-demo",
      exactRightsScope: "rights/recapture-demo/v1",
      sourceVersionRef: `${sourceIdentity}@v1`,
      secretsRef: "secrets/recapture-host",
      frameClockRef: "clock/recapture-host",
    };
  }

  function realScene(sceneId: string, sourceRef: CaptureRequest): Scenario["scenes"][number] {
    return {
      sceneId,
      sourceRef,
      actorRefs: [],
      narration: [],
      captionRefs: [],
      durationMillis: 1_000,
    };
  }

  it("captures file bytes and an injected HTTP response through the routed adapters", async () => {
    const dir = await tempDir();
    const filePayload = new Uint8Array([9, 8, 7, 6, 5]);
    const filePath = join(dir, "scene.bin");
    await writeFile(filePath, filePayload);
    const httpPayload = "http-scene-response-bytes";
    let httpRequests = 0;

    const origin = "http://127.0.0.1";
    const fileRequest = captureRequest("MEDIA_FILE", "media-file:scene-a");
    const httpRequest = captureRequest("HTTP_API", "api:scene-b");
    const plan = orchestrateScenario({
      scenarioId: "real-capture",
      revision: "rev-1",
      actors: [],
      scenes: [realScene("file-scene", fileRequest), realScene("http-scene", httpRequest)],
    });
    expect(plan.dryRunOnly).toBe(true);

    const routed = routedCaptureAdapter({
      MEDIA_FILE: new MediaFileCaptureAdapter({
        resolveSource: (request) => (request.sourceIdentity === "media-file:scene-a"
          ? filePath
          : Promise.reject(new Error("unmapped source"))),
        allowedRoot: dir,
      }),
      HTTP_API: new HttpApiCaptureAdapter({
        resolveEndpoint: () => `${origin}/capture`,
        allowedOrigins: [origin],
        fetchImpl: async (input, init) => {
          httpRequests += 1;
          expect(input).toEqual(new URL(`${origin}/capture`));
          expect(init).toMatchObject({ method: "GET", redirect: "manual", cache: "no-store" });
          return new Response(httpPayload, { status: 200, headers: { "content-type": "application/octet-stream" } });
        },
      }),
    });

    const frames = await recaptureScenario(plan, { check: () => "ADMITTED" }, routed);

    expect(frames).toHaveLength(2);
    expect(frames[0]!.bytes).toEqual(filePayload);
    expect(frames[0]!.sourceIdentity).toBe("media-file:scene-a");
    expect(frames[0]!.sourceVersionRef).toBe("media-file:scene-a@v1");
    expect(frames[0]!.frameClockRef).toBe("clock/recapture-host");
    expect(new TextDecoder().decode(frames[1]!.bytes)).toBe(httpPayload);
    expect(frames[1]!.sourceIdentity).toBe("api:scene-b");
    expect(httpRequests).toBe(1);
  });

  it("denied eligibility performs zero resolver, fetch or file effects", async () => {
    const dir = await tempDir();
    const filePath = join(dir, "scene.bin");
    await writeFile(filePath, "payload");
    let resolveCalls = 0;
    let endpointCalls = 0;
    let fetchCalls = 0;

    const plan = orchestrateScenario({
      scenarioId: "denied-capture",
      revision: "rev-1",
      actors: [],
      scenes: [realScene("file-scene", captureRequest("MEDIA_FILE", "media-file:scene-a"))],
    });
    const routed = routedCaptureAdapter({
      MEDIA_FILE: new MediaFileCaptureAdapter({
        resolveSource: () => {
          resolveCalls += 1;
          return filePath;
        },
      }),
      HTTP_API: new HttpApiCaptureAdapter({
        resolveEndpoint: () => {
          endpointCalls += 1;
          return "https://api.example.com/capture";
        },
        fetchImpl: (async () => {
          fetchCalls += 1;
          throw new Error("must not be called");
        }) as typeof fetch,
      }),
    });

    await expect(recaptureScenario(plan, { check: () => "NOT_ADMITTED" }, routed))
      .rejects.toBeInstanceOf(CaptureNotAdmittedError);
    expect(resolveCalls).toBe(0);
    expect(endpointCalls).toBe(0);
    expect(fetchCalls).toBe(0);
  });

  it("an admitted but unwired kind is unavailable before any provider dispatch", async () => {
    let resolveCalls = 0;
    const plan = orchestrateScenario({
      scenarioId: "unwired-capture",
      revision: "rev-1",
      actors: [],
      scenes: [
        realScene("camera-scene", captureRequest("CAMERA", "camera:scene-a")),
        realScene("file-scene", captureRequest("MEDIA_FILE", "media-file:scene-b")),
      ],
    });
    const routed = routedCaptureAdapter({
      MEDIA_FILE: new MediaFileCaptureAdapter({
        resolveSource: () => {
          resolveCalls += 1;
          return join(tmpdir(), "never-read.bin");
        },
      }),
    });

    await expect(recaptureScenario(plan, { check: () => "ADMITTED" }, routed))
      .rejects.toMatchObject({
        name: "CaptureUnavailableError",
        kind: "CAMERA",
      });
    // The file scene was never reached: routing rejected the unwired kind
    // before its adapter ran, so no provider effect has an unknown outcome.
    expect(resolveCalls).toBe(0);
  });
});
describe("executeScenario", () => {
  const frame: CapturedFrame = {
    sourceIdentity: "browser/demo/intro",
    purposeRef: "purpose/demo-recording",
    exactRightsScope: "rights/demo-recording/v1",
    sourceVersionRef: "intro@v2",
    frameClockRef: "clock/demo-host",
    bytes: new Uint8Array([7]),
    capturedAtEpochMillis: 1,
  };

  it("records a real SHA-256 source digest and per-scene CAPTURED outcomes", async () => {
    const plan = orchestrateScenario(scenario());
    const record = await executeScenario(plan, { check: () => "ADMITTED" }, {
      capture: async (request) => ({
        ...frame,
        sourceIdentity: request.sourceIdentity,
        purposeRef: request.purposeRef,
        exactRightsScope: request.exactRightsScope,
        sourceVersionRef: request.sourceVersionRef,
        frameClockRef: request.frameClockRef,
      }),
    });
    expect(record.attempts).toHaveLength(2);
    for (const attempt of record.attempts) {
      expect(attempt.outcome).toBe("CAPTURED");
      expect(attempt.sourceDigest).toMatch(/^[0-9a-f]{64}$/);
      expect(attempt.capturedBytes).toBe(1);
    }
    const expected = Array.from(
      new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", new Uint8Array([7]).buffer)),
    ).map((b) => b.toString(16).padStart(2, "0")).join("");
    expect(record.attempts[0]!.sourceDigest).toBe(expected);
  });

  it("keeps the original capture digest when persistence detaches the frame buffer", async () => {
    const plan = orchestrateScenario(scenario());
    const record = await executeScenario(plan, { check: () => "ADMITTED" }, {
      capture: async (request) => ({
        ...frame,
        ...request,
        bytes: Uint8Array.of(7),
      }),
    }, {
      sceneIds: ["intro"],
      onCaptured: (_run, captured) => {
        structuredClone(captured.bytes.buffer, { transfer: [captured.bytes.buffer] });
      },
    });

    expect(record.attempts).toEqual([expect.objectContaining({
      outcome: "CAPTURED",
      sourceDigest: "ca358758f6d27e6cf45272937977a748fd88391db679ceda7dc7bf1f005ee879",
      capturedBytes: 1,
    })]);
  });

  it("records NOT_ADMITTED for denied scenes and OUTCOME_UNKNOWN for lost ack — never coerced", async () => {
    const plan = orchestrateScenario(scenario());
    let calls = 0;
    const record = await executeScenario(plan,
      { check: (r) => (r.sourceVersionRef === "intro@v2" ? "NOT_ADMITTED" : "ADMITTED") },
      { capture: async () => { calls += 1; throw new Error("transport lost after dispatch"); } });
    expect(calls).toBe(1);
    expect(record.attempts[0]!.outcome).toBe("NOT_ADMITTED");
    expect(record.attempts[0]!.sourceDigest).toBeNull();
    expect(record.attempts[1]!.outcome).toBe("OUTCOME_UNKNOWN");
    expect(record.attempts[1]!.sourceDigest).toBeNull();
  });

  it("does not mistake a post-capture callback error for a pre-dispatch denial", async () => {
    const plan = orchestrateScenario(scenario());
    let captureCalls = 0;
    const record = await executeScenario(plan, { check: () => "ADMITTED" }, {
      capture: async (request) => {
        captureCalls += 1;
        return {
          ...frame,
          sourceIdentity: request.sourceIdentity,
          purposeRef: request.purposeRef,
          exactRightsScope: request.exactRightsScope,
          sourceVersionRef: request.sourceVersionRef,
          frameClockRef: request.frameClockRef,
        };
      },
    }, {
      sceneIds: ["intro"],
      onCaptured: async () => {
        throw new CaptureNotAdmittedError("BROWSER", "NOT_ADMITTED");
      },
    });

    expect(captureCalls).toBe(1);
    expect(record.attempts).toEqual([expect.objectContaining({
      sceneId: "intro",
      outcome: "OUTCOME_UNKNOWN",
      sourceDigest: null,
      capturedBytes: 0,
    })]);
    expect(selectSceneCaptureWork(plan, plan, record.attempts)).toEqual({
      recapture: ["main"], reuse: [], reconcile: ["intro"],
    });
  });

  it("two identical runs recapture nothing; changed scene alone is selected", async () => {
    const prior = orchestrateScenario(scenario());
    const first = await executeScenario(prior, { check: () => "ADMITTED" }, {
      capture: async (request) => ({
        ...frame,
        sourceIdentity: request.sourceIdentity,
        purposeRef: request.purposeRef,
        exactRightsScope: request.exactRightsScope,
        sourceVersionRef: request.sourceVersionRef,
        frameClockRef: request.frameClockRef,
      }),
    });
    const unchanged = orchestrateScenario(scenario());
    expect(scenesRequiringRecapture(prior, unchanged, first.attempts)).toEqual([]);

    const next = orchestrateScenario(scenario({
      scenes: [
        { ...scenario().scenes[0]!, sourceRef: { ...scenario().scenes[0]!.sourceRef, sourceVersionRef: "intro@v3" } },
        scenario().scenes[1]!,
      ],
    }));
    expect(scenesRequiringRecapture(prior, next, first.attempts)).toEqual(["intro"]);
  });

  it("retains exact source after narration or caption edits", async () => {
    const input = scenario();
    const prior = orchestrateScenario(input);
    const record = await executeScenario(prior, { check: () => "ADMITTED" }, {
      capture: async (request) => ({ ...frame, ...request }),
    });
    const revised = orchestrateScenario(scenario({
      scenes: [
        { ...input.scenes[0]!, narration: [], captionRefs: ["captions/intro@v2"] },
        input.scenes[1]!,
      ],
    }));
    expect(changedSceneLineages(prior, revised).replanned).toEqual(["intro"]);
    expect(selectSceneCaptureWork(prior, revised, record.attempts)).toEqual({
      reuse: ["intro", "main"], recapture: [], reconcile: [],
    });
  });

  it("requires reconciliation of an unknown outcome even when that scene's source changes", async () => {
    const input = scenario();
    const prior = orchestrateScenario(input);
    const record = await executeScenario(prior,
      { check: (request) => request.sourceVersionRef === "intro@v2" ? "ADMITTED" : "NOT_ADMITTED" },
      { capture: async () => { throw new Error("lost acknowledgment"); } });
    const revised = orchestrateScenario(scenario({
      scenes: [
        { ...input.scenes[0]!, sourceRef: { ...input.scenes[0]!.sourceRef, sourceVersionRef: "intro@v3" } },
        input.scenes[1]!,
      ],
    }));
    expect(selectSceneCaptureWork(prior, revised, record.attempts)).toEqual({
      reuse: [], recapture: ["main"], reconcile: ["intro"],
    });
    expect(scenesRequiringRecapture(prior, revised, record.attempts)).toEqual(["main"]);
  });

  it("reruns scenes that were not admitted before dispatch", async () => {
    const prior = orchestrateScenario(scenario());
    const denied = await executeScenario(prior, { check: () => "NOT_ADMITTED" }, {
      capture: async () => frame,
    });
    const next = orchestrateScenario(scenario());
    expect(scenesRequiringRecapture(prior, next, denied.attempts)).toEqual(["intro", "main"]);
  });

  it("rejects oversized selectors and unknown sceneIds before any capture", async () => {
    const plan = orchestrateScenario(scenario());
    let calls = 0;
    const adapter = { capture: async () => { calls += 1; return frame; } };
    await expect(executeScenario(plan, { check: () => "ADMITTED" }, adapter,
      { sceneIds: ["nope"] })).rejects.toBeInstanceOf(ScenarioError);
    await expect(executeScenario(plan, { check: () => "ADMITTED" }, adapter,
      { maxScenes: 1 })).rejects.toBeInstanceOf(ScenarioError);
    expect(calls).toBe(0);
  });
});

describe("final render canonical job submission", () => {
  const digest = (digit: string) => `sha256:${digit.repeat(64)}`;
  const input = (overrides: Record<string, unknown> = {}) => ({
    requestId: "render-intent:demo-v1",
    authenticatedContext: { tenantId: "tenant-render", principalId: "principal-render" },
    resolvedPlan: { planId: "plan-demo", fingerprint: digest("a") },
    explicitConfirmation: {
      confirmed: true as const,
      targetRef: {
        objectType: "media.domain.resolved-plan" as const,
        identity: { tenantId: "tenant-render", planId: "plan-demo" },
      },
      effectDigest: digest("b"),
    },
    sourceSnapshot: {
      snapshotId: "snapshot-demo-v1",
      artifactVersionRefs: [
        { objectType: "media.domain.artifact-version" as const,
          identity: { tenantId: "tenant-render", artifactId: "artifact-a", versionId: "version-a" } },
        { objectType: "media.domain.artifact-version" as const,
          identity: { tenantId: "tenant-render", artifactId: "artifact-b", versionId: "version-b" } },
      ],
      snapshotDigest: digest("c"),
      projectBacked: true,
      projectRevisionRef: {
        objectType: "media.domain.project-revision" as const,
        identity: { tenantId: "tenant-render", projectId: "project-demo", revisionId: "revision-demo-v1" },
      },
    },
    profile: {
      profileRef: "media.render-profile.final.v1",
      profileVersion: "1.0.0",
      profileVersionRef: "render-profile-version:demo-v1",
      configurationDigest: digest("d"),
    },
    deadline: { maximumDurationMs: 120_000 },
    resourceBudget: {
      maximumInputBytes: 100_000_000,
      maximumOutputBytes: 200_000_000,
      maximumAttempts: 1,
      maximumCostUnits: 0,
    },
    purpose: "recording production",
    purposeRef: "purpose:recording-production-v1",
    ...overrides,
  });
  const acknowledgedAdmission = (submission: ReturnType<typeof createFinalRenderJobSubmission>) => {
    const durableAdmissionReceipt = {
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      outcome: "REQUEST_ACKNOWLEDGED",
      requestId: submission.requestId,
      requestFingerprint: digest("e"),
      jobId: "logical-job-demo",
      canonicalStatus: "QUEUED",
      observationLocation: {
        operationRef: "media.operation-slice.inspect-job",
        jobId: "logical-job-demo",
        observedAt: "2026-12-01T12:00:00Z",
      },
      replayDisposition: "NEW_LOGICAL_REQUEST",
      acceptedAt: "2026-12-01T12:00:00Z",
    };
    return {
      operationRef: "media.operation.action.submit-render",
      operationVersion: 1,
      outcome: "REQUEST_ACKNOWLEDGED",
      requestId: submission.requestId,
      requestFingerprint: digest("e"),
      logicalJobId: "logical-job-demo",
      canonicalStatus: "QUEUED",
      sourceSnapshotDigest: submission.directRequestFields.sourceSnapshot.snapshotDigest,
      renderProfileRef: submission.directRequestFields.renderProfileRef,
      renderProfileVersionRef: submission.profile.profileVersionRef,
      durableAdmissionReceipt,
    };
  };

  it("builds an immutable stable job.submit.v1 request with six exact target fields", () => {
    const first = createFinalRenderJobSubmission(input());
    const replay = createFinalRenderJobSubmission(input());

    expect(replay).toEqual(first);
    expect(first).toMatchObject({
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      capabilityRef: "media.job.submit",
      targetOperationRef: "media.operation.action.submit-render",
      targetOperationVersion: 1,
      requestId: "render-intent:demo-v1",
      parameters: {},
      fallbackPolicy: { mode: "DENY", alternatives: [] },
      profile: {
        profileRef: "media.render-profile.final.v1",
        profileVersion: "1.0.0",
        profileVersionRef: "render-profile-version:demo-v1",
        configurationDigest: digest("d"),
      },
    });
    expect(Object.keys(first.directRequestFields)).toEqual([
      "exactTargetRefs", "admittedOperationRef", "explicitConfirmation", "sourceSnapshot",
      "renderProfileRef", "destinationOptions",
    ]);
    expect(first.directRequestFields.exactTargetRefs).toEqual([{
      objectType: "media.domain.resolved-plan",
      identity: { tenantId: "tenant-render", planId: "plan-demo" },
      exactVersion: { planId: "plan-demo", fingerprint: digest("a") },
    }]);
    expect(first.directRequestFields.sourceSnapshot.artifactVersionRefs.map((reference) => reference.identity.artifactId))
      .toEqual(["artifact-a", "artifact-b"]);
    expect(first.typedInputs).toEqual(first.directRequestFields.sourceSnapshot.artifactVersionRefs);
    expect(first.typedInputs.map((reference) => reference.identity.versionId))
      .toEqual(["version-a", "version-b"]);
    expect(first.typedInputs).toBe(first.directRequestFields.sourceSnapshot.artifactVersionRefs);
    expect(first.directRequestFields.explicitConfirmation.targetRef.identity)
      .toEqual(first.directRequestFields.exactTargetRefs[0]!.identity);
    expect(first.directRequestFields.destinationOptions).toEqual([]);
    expect(Object.hasOwn(first, "tenantId")).toBe(false);
    expect(Object.hasOwn(first, "principalId")).toBe(false);
    expect(Object.hasOwn(first, "canonicalPayloadDigest")).toBe(false);
    expect(Object.isFrozen(first)).toBe(true);
    expect(Object.isFrozen(first.directRequestFields.sourceSnapshot.artifactVersionRefs)).toBe(true);
  });

  it("preserves caller source order in both typedInputs and the source snapshot", () => {
    const sourceSnapshot = input().sourceSnapshot;
    const artifactVersionRefs = [...sourceSnapshot.artifactVersionRefs].reverse();

    const submission = createFinalRenderJobSubmission(input({
      sourceSnapshot: { ...sourceSnapshot, artifactVersionRefs },
    }));

    expect(submission.typedInputs).toEqual(artifactVersionRefs);
    expect(submission.directRequestFields.sourceSnapshot.artifactVersionRefs).toEqual(artifactVersionRefs);
    expect(submission.typedInputs.map((reference) => reference.identity.artifactId))
      .toEqual(["artifact-b", "artifact-a"]);
  });

  it("rejects mutation that could make typedInputs differ from the source snapshot", () => {
    const submission = createFinalRenderJobSubmission(input());

    expect(Object.isFrozen(submission.typedInputs)).toBe(true);
    expect(Object.isFrozen(submission.typedInputs[0])).toBe(true);
    expect(Object.isFrozen(submission.typedInputs[0]!.identity)).toBe(true);
    expect(() => (submission.typedInputs as unknown as unknown[]).reverse()).toThrow(TypeError);
    expect(submission.typedInputs).toEqual(submission.directRequestFields.sourceSnapshot.artifactVersionRefs);
  });

  it.each([
    ["confirmation target", {
      explicitConfirmation: {
        confirmed: true,
        targetRef: { objectType: "media.domain.resolved-plan", identity: { tenantId: "tenant-render", planId: "other-plan" } },
        effectDigest: digest("b"),
      },
    }],
    ["cross-tenant source", {
      sourceSnapshot: {
        ...input().sourceSnapshot,
        artifactVersionRefs: [{ objectType: "media.domain.artifact-version", identity: {
          tenantId: "tenant-other", artifactId: "artifact-a", versionId: "version-a",
        } }],
      },
    }],
    ["cross-tenant project revision", {
      sourceSnapshot: {
        ...input().sourceSnapshot,
        projectRevisionRef: {
          objectType: "media.domain.project-revision",
          identity: { tenantId: "tenant-other", projectId: "project-demo", revisionId: "revision-demo-v1" },
        },
      },
    }],
    ["unbacked project revision", {
      sourceSnapshot: { ...input().sourceSnapshot, projectBacked: false },
    }],
  ])("rejects a mismatched %s before submission", (_label, override) => {
    expect(() => createFinalRenderJobSubmission(input(override)))
      .toThrowError(ScenarioError);
  });

  it("returns only durable admission and does not invoke any render effect", async () => {
    const submission = createFinalRenderJobSubmission(input());
    const admission = acknowledgedAdmission(submission);
    const submitJob = vi.fn(async () => admission);

    const result = await submitFinalRenderJob(input(), { submitJob });

    expect(submitJob).toHaveBeenCalledOnce();
    expect(submitJob).toHaveBeenCalledWith(submission, undefined);
    expect(result).toMatchObject({
      outcome: "REQUEST_ACKNOWLEDGED",
      requestId: submission.requestId,
      requestFingerprint: digest("e"),
      logicalJobId: "logical-job-demo",
      canonicalStatus: "QUEUED",
      sourceSnapshotDigest: submission.directRequestFields.sourceSnapshot.snapshotDigest,
      renderProfileRef: submission.profile.profileRef,
      renderProfileVersionRef: submission.profile.profileVersionRef,
      durableAdmissionReceipt: admission.durableAdmissionReceipt,
    });
    expect(Object.hasOwn(result, "artifact")).toBe(false);
  });

  it("preserves UNKNOWN when the nested durable receipt is missing or mismatched", async () => {
    const submission = createFinalRenderJobSubmission(input());
    const mismatchedRequest = acknowledgedAdmission(submission);
    mismatchedRequest.durableAdmissionReceipt.requestId = "different-request";
    const mismatchedFingerprint = acknowledgedAdmission(submission);
    mismatchedFingerprint.durableAdmissionReceipt.requestFingerprint = digest("f");
    const mismatchedJob = acknowledgedAdmission(submission);
    mismatchedJob.durableAdmissionReceipt.jobId = "different-job";
    const missing = { ...acknowledgedAdmission(submission) } as Record<string, unknown>;
    delete missing.durableAdmissionReceipt;

    for (const response of [mismatchedRequest, mismatchedFingerprint, mismatchedJob, missing]) {
      const submitJob = vi.fn(async () => response);
      const result = await submitFinalRenderJob(input(), { submitJob });

      expect(result).toMatchObject({
        outcome: "OUTCOME_UNKNOWN",
        requestId: submission.requestId,
        automaticRetryAllowed: false,
      });
      if (result.outcome !== "OUTCOME_UNKNOWN") throw new Error("expected unknown submit outcome");
      expect(result.submission).toEqual(submission);
    }
  });

  it("keeps a canonical UNKNOWN_OUTCOME receipt on the same request identity", async () => {
    const submitJob = vi.fn(async () => ({
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      outcome: "UNKNOWN_OUTCOME",
      requestId: "render-intent:demo-v1",
      requestFingerprint: digest("e"),
      observedAt: "2026-12-01T12:00:00Z",
      uncertaintyReason: "acceptance receipt unavailable",
    }));

    const result = await submitFinalRenderJob(input(), { submitJob });

    expect(submitJob).toHaveBeenCalledOnce();
    expect(result).toMatchObject({
      outcome: "OUTCOME_UNKNOWN",
      requestId: "render-intent:demo-v1",
      requestFingerprint: digest("e"),
      automaticRetryAllowed: false,
      reason: "acceptance receipt unavailable",
    });
    if (result.outcome !== "OUTCOME_UNKNOWN") throw new Error("expected unknown submit outcome");
    expect(result.submission.requestId).toBe("render-intent:demo-v1");
  });

  it("does not strip a bare runtime fingerprint into the prefixed public receipt form", async () => {
    const submission = createFinalRenderJobSubmission(input());
    const admission = acknowledgedAdmission(submission);
    admission.durableAdmissionReceipt.requestFingerprint = "e".repeat(64);
    const submitJob = vi.fn(async () => admission);

    const result = await submitFinalRenderJob(input(), { submitJob });

    expect(result).toMatchObject({
      outcome: "OUTCOME_UNKNOWN",
      requestId: "render-intent:demo-v1",
      automaticRetryAllowed: false,
    });
    if (result.outcome !== "OUTCOME_UNKNOWN") throw new Error("expected unknown submit outcome");
    expect(result.submission.requestId).toBe("render-intent:demo-v1");
  });

  it("maps a canonical rejection to NOT_ADMITTED without changing request identity", async () => {
    const submitJob = vi.fn(async () => ({
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      outcome: "REJECTED",
      requestId: "render-intent:demo-v1",
      requestFingerprint: digest("e"),
      observedAt: "2026-12-01T12:00:00Z",
      error: { code: "ACCESS_DENIED" },
    }));

    const result = await submitFinalRenderJob(input(), { submitJob });

    expect(submitJob).toHaveBeenCalledOnce();
    expect(result).toMatchObject({
      outcome: "NOT_ADMITTED",
      requestId: "render-intent:demo-v1",
      requestFingerprint: digest("e"),
      reason: "ACCESS_DENIED",
    });
  });

  it("preserves the exact request identity and returns UNKNOWN after an ambiguous submit", async () => {
    const submitJob = vi.fn(async () => {
      throw new MediaOperationAmbiguousError("/api/v2/jobs", new Error("lost acknowledgement"));
    });

    const result = await submitFinalRenderJob(input(), { submitJob });

    expect(submitJob).toHaveBeenCalledOnce();
    expect(result).toMatchObject({
      outcome: "OUTCOME_UNKNOWN",
      requestId: "render-intent:demo-v1",
      automaticRetryAllowed: false,
      reason: expect.stringContaining("reconcile this exact request"),
    });
    if (result.outcome !== "OUTCOME_UNKNOWN") throw new Error("expected unknown submit outcome");
    expect(result.submission).toEqual(createFinalRenderJobSubmission(input()));
    expect(result.submission.requestId).toBe("render-intent:demo-v1");
  });
});

describe("deprecated publishFinalRender", () => {
  it("fails closed before authority, codec, or upload effects", async () => {
    const request = {
      renderId: "render/demo/v1",
      plan: orchestrateScenario(scenario()),
      frameRate: { numerator: 30, denominator: 1 },
      variableFrameRate: false,
      timeBase: { numerator: 1, denominator: 90_000 },
      durationTicks: 1_350_000,
      captions: [],
      creditRefs: [],
      fileName: "demo.mp4",
      retention: "PT720H",
      classification: "INTERNAL" as const,
    };
    const admission = {
      admit: vi.fn(async () => ({ status: "ADMITTED" as const, decisionRefs: ["rights/demo/v1"] })),
    };
    const muxer = { muxAndVerify: vi.fn(async () => { throw new Error("must not run"); }) };
    const client = {
      createUploadSession: vi.fn(),
      uploadPart: vi.fn(),
      completeUploadSession: vi.fn(),
    };
    const artifactClient = client as unknown as NonNullable<Parameters<typeof publishFinalRender>[3]>;

    await expect(publishFinalRender(request, admission, muxer, artifactClient)).resolves.toMatchObject({
      outcome: "NOT_ADMITTED",
      reason: expect.stringContaining("canonical render job"),
    });
    expect(admission.admit).not.toHaveBeenCalled();
    expect(muxer.muxAndVerify).not.toHaveBeenCalled();
    expect(client.createUploadSession).not.toHaveBeenCalled();
    expect(client.uploadPart).not.toHaveBeenCalled();
    expect(client.completeUploadSession).not.toHaveBeenCalled();
  });
});
