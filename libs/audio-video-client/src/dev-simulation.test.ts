import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import {
  MediaDevOnlySimulationClient,
  type DevSimulationRequest,
  type DevSimulationScenario,
} from "./dev-simulation.js";

const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const pngSha = createHash("sha256").update(pngBytes).digest("hex");
const scenarioSha = "a".repeat(64);
const resultVersionId = "av1_simulation_result";
const plotVersionId = "av1_simulation_plot:1";
const digestVersionAliases = [
  ["sha256-prefixed digest", `sha256:${"c".repeat(64)}`],
  ["bare digest", "d".repeat(64)],
] as const;

function simulationResponse(overrides: Record<string, unknown> = {}) {
  return {
    schema: "media.dev.simulation.v1",
    scope: "DEV_ONLY",
    simulationId: "simulation-1",
    outcome: "COMPLETED",
    result: {
      schema: "media.dev.simulation-result.v1",
      scope: "DEV_ONLY",
      outcome: "COMPLETED",
      requestId: "request-1",
      scenarioSha256: scenarioSha,
      productionEligible: false,
    },
    resultArtifact: {
      artifactId: "simulation-1",
      artifactVersionId: resultVersionId,
      contentType: "application/json",
      sizeBytes: 100,
      sha256: "b".repeat(64),
      artifactPath: "/api/v1/artifacts/simulation-1",
    },
    plotArtifact: {
      artifactId: "plot-1",
      artifactVersionId: plotVersionId,
      contentType: "image/png",
      sizeBytes: pngBytes.length,
      sha256: pngSha,
      artifactPath: "/api/v1/artifacts/plot-1",
    },
    lineage: {
      simulationSchema: "media.dev.simulation.v1",
      scope: "DEV_ONLY",
      kind: "SIMULATION_RESULT",
      requestId: "request-1",
      scenarioSha256: scenarioSha,
      outcome: "COMPLETED",
      inputs: [{ model: "spring" }],
      siblings: { plot: { artifactId: "plot-1", artifactVersionId: plotVersionId, sha256: pngSha } },
      evidenceClass: "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE",
      productionEligible: false,
    },
    replayed: false,
    note: "DEV_ONLY simulated model output; never a measurement or production claim",
    ...overrides,
  };
}

function config(fetchImpl: typeof fetch, baseUrl = "http://127.0.0.1:8080") {
  return {
    baseUrl,
    tenantId: "tenant-1",
    defaultHeaders: { "X-Principal-Id": "principal-1" },
    getAccessToken: () => "dev-token",
    fetchImpl,
  };
}

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function springScenario(): DevSimulationScenario {
  return {
    model: {
      type: "DAMPED_SPRING",
      mass: { value: 0.5, unit: "kg" },
      springConstant: { value: 200, unit: "N/m" },
      damping: { value: 0, unit: "kg/s" },
    },
    initial: {
      position: { value: 0.1, unit: "m" },
      velocity: { value: 0.3, unit: "m/s" },
    },
    solver: {
      duration: { value: 2, unit: "s" },
      maxStep: { value: 0.05, unit: "s" },
      minStep: { value: 1e-5, unit: "s" },
      positionTolerance: { value: 1e-9, unit: "m" },
      velocityTolerance: { value: 1e-9, unit: "m/s" },
      maxAcceptedSteps: 5000,
      maxIterations: 100000,
      mode: "ADAPTIVE",
    },
    render: { plot: true, video: false },
  };
}

function newtonScenario(): DevSimulationScenario {
  return {
    model: {
      type: "NEWTON_CONSTANT_FORCE",
      mass: { value: 2000, unit: "g" },
      force: { value: 6000, unit: "mN" },
    },
    initial: {
      position: { value: 0, unit: "m" },
      velocity: { value: 0, unit: "m/s" },
    },
    solver: {
      duration: { value: 2000, unit: "ms" },
      maxStep: { value: 0.5, unit: "s" },
      minStep: { value: 1e-4, unit: "s" },
      positionTolerance: { value: 1e-9, unit: "m" },
      velocityTolerance: { value: 1e-9, unit: "m/s" },
      maxAcceptedSteps: 1000,
      maxIterations: 100000,
      mode: "ADAPTIVE",
    },
    render: { plot: true, video: false },
  };
}

describe("MediaDevOnlySimulationClient", () => {
  it("dispatches the exact PXD-252 Newton seed through the DEV_ONLY run route", async () => {
    const request = { requestId: "j14-newton-seed-1", scenario: newtonScenario() };
    const baseline = simulationResponse();
    const body = simulationResponse({
      result: { ...baseline.result, requestId: request.requestId },
      lineage: {
        ...baseline.lineage,
        requestId: request.requestId,
        inputs: [{ model: "NEWTON_CONSTANT_FORCE" }],
      },
    });
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const client = new MediaDevOnlySimulationClient(config(async (input, init) => {
      calls.push({ url: String(input), init: init ?? {} });
      return json(body, 201);
    }));

    await expect(client.runSimulation(request)).resolves.toMatchObject({
      result: { requestId: request.requestId, productionEligible: false },
      lineage: {
        requestId: request.requestId,
        inputs: [{ model: "NEWTON_CONSTANT_FORCE" }],
        evidenceClass: "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE",
        productionEligible: false,
      },
      replayed: false,
    });
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe("http://127.0.0.1:8080/dev/v1/simulations");
    expect(calls[0]?.init.method).toBe("POST");
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual(request);
  });

  it("keeps opaque artifact versions distinct when their content digests match", async () => {
    const sharedSha = "e".repeat(64);
    const firstVersionId = "av1_same_bytes_first";
    const secondVersionId = "av1_same_bytes_second";
    const baseline = simulationResponse();
    const responseFor = (artifactVersionId: string) => simulationResponse({
      resultArtifact: {
        ...baseline.resultArtifact,
        artifactVersionId,
        sha256: sharedSha,
      },
    });

    const first = await new MediaDevOnlySimulationClient(config(async () => json(responseFor(firstVersionId))))
      .getSimulation("simulation-1");
    const second = await new MediaDevOnlySimulationClient(config(async () => json(responseFor(secondVersionId))))
      .getSimulation("simulation-1");

    expect(first.resultArtifact.sha256).toBe(sharedSha);
    expect(second.resultArtifact.sha256).toBe(sharedSha);
    expect(first.resultArtifact.artifactVersionId).toBe(firstVersionId);
    expect(second.resultArtifact.artifactVersionId).toBe(secondVersionId);
    expect(first.resultArtifact.artifactVersionId).not.toBe(second.resultArtifact.artifactVersionId);
  });

  it("binds completed constraint evidence to the normalized declaration and SI limit", async () => {
    const baseline = simulationResponse();
    const declaration = { id: "max-speed", observable: "SPEED", aggregate: "MAX", op: "LE", limitSi: 3 };
    const valid = { ...declaration, observedSi: 2, satisfied: true };
    const readWith = (constraints: unknown) => {
      const body = { ...baseline, result: { ...baseline.result, scenario: { constraints: [declaration] },
        verification: { constraints } } };
      return new MediaDevOnlySimulationClient(config(async () => json(body))).getSimulation("simulation-1");
    };
    await expect(readWith([valid])).resolves.toMatchObject({ result: { verification: { constraints: [valid] } } });
    for (const invalid of [
      [],
      [{ ...valid, observable: "TOTAL_ENERGY" }],
      [{ ...valid, limitSi: 30 }],
      [{ ...valid, observedSi: 4 }],
      [{ ...valid, satisfied: false }],
    ]) {
      await expect(readWith(invalid)).rejects.toThrow(/constraint evidence/u);
    }
  });

  it("returns a constraint abstention and rejects withheld simulation values", async () => {
    const completed = simulationResponse();
    const result = {
      ...completed.result,
      outcome: "ABSTAINED",
      reasons: [{ code: "CONSTRAINT_VIOLATED", path: "constraints.maxAmplitude" }],
    };
    const abstention = {
      ...completed,
      outcome: "ABSTAINED",
      result,
      plotArtifact: undefined,
      lineage: { ...completed.lineage, outcome: "ABSTAINED", siblings: undefined },
    };
    const clientFor = (body: unknown) => new MediaDevOnlySimulationClient(config(async () => json(body)));
    await expect(clientFor(abstention).getSimulation("simulation-1")).resolves.toMatchObject({
      outcome: "ABSTAINED",
      result,
    });
    for (const extraResult of [{ trace: [] }, { observables: {} }, { verification: {} }, { impact: {} },
      { plot: {} }, { reasons: [] }]) {
      await expect(clientFor({ ...abstention, result: { ...result, ...extraResult } })
        .getSimulation("simulation-1")).rejects.toThrow(/withhold simulation outputs/u);
    }
  });

  it.each(digestVersionAliases)("rejects %s as a result or plot artifact version even when its content SHA differs",
    async (_label, versionId) => {
      const baseline = simulationResponse();
      const unrelatedSha = "e".repeat(64);
      const invalidResult = simulationResponse({
        resultArtifact: { ...baseline.resultArtifact, artifactVersionId: versionId, sha256: unrelatedSha },
      });
      await expect(new MediaDevOnlySimulationClient(config(async () => json(invalidResult)))
        .getSimulation("simulation-1")).rejects.toThrow(/does not identify its exact application\/json version/u);

      const invalidPlot = simulationResponse({
        plotArtifact: { ...baseline.plotArtifact, artifactVersionId: versionId, sha256: unrelatedSha },
        lineage: {
          ...baseline.lineage,
          siblings: { plot: { artifactId: "plot-1", artifactVersionId: versionId, sha256: unrelatedSha } },
        },
      });
      await expect(new MediaDevOnlySimulationClient(config(async () => json(invalidPlot)))
        .getSimulation("simulation-1")).rejects.toThrow(/does not identify its exact image\/png version/u);
    });

  it("dispatches a DEV_ONLY scenario once and binds result and lineage to the caller requestId", async () => {
    const request = { requestId: "caller:simulation-1", scenario: springScenario() };
    const baseline = simulationResponse();
    const body = simulationResponse({
      result: { ...baseline.result, requestId: request.requestId },
      lineage: { ...baseline.lineage, requestId: request.requestId },
    });
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const client = new MediaDevOnlySimulationClient(config(async (input, init) => {
      calls.push({ url: String(input), init: init ?? {} });
      return json(body, 201);
    }));

    await expect(client.runSimulation(request)).resolves.toMatchObject({
      result: { requestId: request.requestId, productionEligible: false },
      lineage: {
        requestId: request.requestId,
        evidenceClass: "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE",
        productionEligible: false,
      },
      replayed: false,
    });
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe("http://127.0.0.1:8080/dev/v1/simulations");
    expect(calls[0]?.init.method).toBe("POST");
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual(request);
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get("Content-Type")).toBe("application/json");
    expect(headers.get("Authorization")).toBe("Bearer dev-token");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
  });

  it("returns the durable replay acknowledgement without dispatching a retry", async () => {
    const request = { requestId: "replay:simulation-1", scenario: springScenario() };
    const baseline = simulationResponse();
    const body = simulationResponse({
      result: { ...baseline.result, requestId: request.requestId },
      lineage: { ...baseline.lineage, requestId: request.requestId },
      replayed: true,
    });
    let calls = 0;
    const client = new MediaDevOnlySimulationClient(config(async () => {
      calls++;
      return json(body, 200);
    }));

    await expect(client.runSimulation(request)).resolves.toMatchObject({
      result: { requestId: request.requestId },
      lineage: { requestId: request.requestId },
      replayed: true,
    });
    expect(calls).toBe(1);
  });

  it("preserves a known scenario refusal as definitive and does not retry", async () => {
    let calls = 0;
    const client = new MediaDevOnlySimulationClient(config(async () => {
      calls++;
      return json({
        code: "SIMULATION_SCENARIO_INVALID",
        message: "The DEV_ONLY simulation scenario is invalid",
        correlationId: "correlation-1",
        retryable: false,
        category: "VALIDATION",
      }, 422);
    }));

    const unsupported = springScenario();
    const request: DevSimulationRequest = {
      requestId: "refused-1",
      scenario: { ...unsupported, model: { ...unsupported.model, type: "UNSUPPORTED_MODEL" } },
    };
    await expect(client.runSimulation(request))
      .rejects.toMatchObject({ name: "MediaClientError", statusCode: 422 });
    expect(calls).toBe(1);
  });

  it("rejects a missing required root field before dispatch", async () => {
    let calls = 0;
    const client = new MediaDevOnlySimulationClient(config(async () => {
      calls++;
      return json(simulationResponse());
    }));
    const missingSolver: Record<string, unknown> = { ...springScenario() };
    delete missingSolver.solver;
    const request = {
      requestId: "missing-solver-1",
      scenario: missingSolver,
    } as unknown as DevSimulationRequest;

    await expect(client.runSimulation(request)).rejects.toThrow(/requires model, initial, and solver/u);
    expect(calls).toBe(0);
  });

  it("reports mismatched result or lineage requestId as ambiguous with the exact submitted identity", async () => {
    const requestId = "caller:exact-request-1";
    const baseline = simulationResponse();
    const invalidBodies = [
      simulationResponse(),
      simulationResponse({
        result: { ...baseline.result, requestId },
        // The lineage remains bound to request-1 instead of the submitted request.
      }),
    ];
    for (const body of invalidBodies) {
      let calls = 0;
      const client = new MediaDevOnlySimulationClient(config(async () => {
        calls++;
        return json(body, 201);
      }));

      await expect(client.runSimulation({ requestId, scenario: springScenario() }))
        .rejects.toMatchObject({
          name: "MediaOperationAmbiguousError",
          requestId,
          path: "/dev/v1/simulations",
        });
      expect(calls).toBe(1);
    }
  });

  it("reports a lost acknowledgement as ambiguous and never automatically retries", async () => {
    const requestId = "caller:lost-ack-1";
    const request = { requestId, scenario: springScenario() };
    let calls = 0;
    const client = new MediaDevOnlySimulationClient(config(async () => {
      calls++;
      throw new Error("connection reset after dispatch");
    }));

    const outcome = client.runSimulation(request);
    request.requestId = "mutated-after-dispatch";
    await expect(outcome)
      .rejects.toMatchObject({
        name: "MediaOperationAmbiguousError",
        requestId,
        path: "/dev/v1/simulations",
      });
    expect(calls).toBe(1);
  });

  it("reads the source-bound simulation and exact-version PNG plot bytes", async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const client = new MediaDevOnlySimulationClient(config(async (input, init) => {
      calls.push({ url: String(input), init: init ?? {} });
      if (String(input).endsWith("/simulations/simulation-1")) return json(simulationResponse());
      return new Response(pngBytes, { status: 200, headers: { "Content-Type": "image/png", "Content-Length": String(pngBytes.length) } });
    }));

    const simulation = await client.getSimulation("simulation-1");
    expect(simulation.lineage).toMatchObject({
      scenarioSha256: scenarioSha,
      evidenceClass: "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE",
      productionEligible: false,
      siblings: { plot: { artifactId: "plot-1", artifactVersionId: plotVersionId } },
    });
    await expect(client.readPlotContent(simulation)).resolves.toEqual(pngBytes);
    expect(calls.map(({ url }) => url)).toEqual([
      "http://127.0.0.1:8080/dev/v1/simulations/simulation-1",
      `http://127.0.0.1:8080/dev/v1/artifacts/plot-1/content?versionId=${encodeURIComponent(plotVersionId)}`,
    ]);
    const headers = new Headers(calls[1]?.init.headers);
    expect(headers.get("If-Match")).toBe(`sha256:${pngSha}`);
    expect(headers.get("Accept")).toBe("image/png");
    expect(headers.get("Authorization")).toBe("Bearer dev-token");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
  });

  it("preserves a registered MP4 sibling only when its immutable lineage matches", async () => {
    const videoSha = "c".repeat(64);
    const videoVersionId = "av1_simulation_video";
    const body = simulationResponse({
      videoArtifact: {
        artifactId: "video-1",
        artifactVersionId: videoVersionId,
        contentType: "video/mp4",
        sizeBytes: 128,
        sha256: videoSha,
        artifactPath: "/api/v1/artifacts/video-1",
      },
      lineage: {
        ...simulationResponse().lineage,
        siblings: {
          plot: { artifactId: "plot-1", artifactVersionId: plotVersionId, sha256: pngSha },
          video: { artifactId: "video-1", artifactVersionId: videoVersionId, sha256: videoSha },
        },
      },
    });
    const client = new MediaDevOnlySimulationClient(config(async () => json(body)));
    await expect(client.getSimulation("simulation-1")).resolves.toMatchObject({
      videoArtifact: { artifactId: "video-1", artifactVersionId: videoVersionId, contentType: "video/mp4" },
    });

    const mismatched = {
      ...body,
      lineage: {
        ...body.lineage as Record<string, unknown>,
        siblings: {
          ...(body.lineage as Record<string, unknown>).siblings as Record<string, unknown>,
          video: { artifactId: "video-1", artifactVersionId: "av1_simulation_video_other", sha256: videoSha },
        },
      },
    };
    await expect(new MediaDevOnlySimulationClient(config(async () => json(mismatched)))
      .getSimulation("simulation-1")).rejects.toThrow(/exact result sibling versions/u);
  });

  it("preserves the server's typed stale-version conflict", async () => {
    const client = new MediaDevOnlySimulationClient(config(async (input) => {
      if (String(input).endsWith("/simulations/simulation-1")) return json(simulationResponse());
      return json({
        code: "ARTIFACT_VERSION_MISMATCH",
        message: "The artifact's immutable version does not match the expected version",
        correlationId: "correlation-1",
        retryable: false,
        category: "CONFLICT",
      }, 412);
    }));
    const simulation = await client.getSimulation("simulation-1");
    await expect(client.readPlotContent(simulation)).rejects.toMatchObject({
      statusCode: 412,
      detail: { code: "ARTIFACT_VERSION_MISMATCH" },
    });
  });

  it("rejects a plot sibling whose persisted version differs from the returned PNG", async () => {
    const client = new MediaDevOnlySimulationClient(config(async () => json(simulationResponse({
      lineage: {
        ...simulationResponse().lineage,
        siblings: { plot: { artifactId: "plot-1", artifactVersionId: "av1_simulation_plot_other", sha256: pngSha } },
      },
    }))));
    await expect(client.getSimulation("simulation-1")).rejects.toThrow(/exact result sibling versions/u);
  });

  it("rejects PNG bytes whose digest differs from the immutable version", async () => {
    const wrongBytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7]);
    const client = new MediaDevOnlySimulationClient(config(async (input) => {
      if (String(input).endsWith("/simulations/simulation-1")) return json(simulationResponse());
      return new Response(wrongBytes, { status: 200, headers: { "Content-Type": "image/png", "Content-Length": String(wrongBytes.length) } });
    }));
    const simulation = await client.getSimulation("simulation-1");
    await expect(client.readPlotContent(simulation)).rejects.toThrow(/digest does not match/u);
  });

  it("denies plots above the caller's size limit before requesting bytes", async () => {
    let contentReads = 0;
    const client = new MediaDevOnlySimulationClient(config(async (input) => {
      if (String(input).endsWith("/simulations/simulation-1")) return json(simulationResponse());
      contentReads++;
      return new Response(pngBytes, { status: 200, headers: { "Content-Type": "image/png" } });
    }));
    const simulation = await client.getSimulation("simulation-1");
    await expect(client.readPlotContent(simulation, pngBytes.length - 1)).rejects.toThrow(/over the .* client limit/u);
    expect(contentReads).toBe(0);
  });

  it("rejects projectless or production-eligible lineage and requires loopback principal scope", async () => {
    const badSource = new MediaDevOnlySimulationClient(config(async () => json(simulationResponse({
      lineage: { ...simulationResponse().lineage, productionEligible: true },
    }))));
    await expect(badSource.getSimulation("simulation-1")).rejects.toThrow(/identity, lineage, or evidence scope/u);
    expect(() => new MediaDevOnlySimulationClient(config(async () => new Response(), "https://media.example.test")))
      .toThrow(/loopback/u);
    expect(() => new MediaDevOnlySimulationClient({
      baseUrl: "http://localhost:8080", tenantId: "tenant-1", getAccessToken: () => "dev-token",
    })).toThrow(/X-Principal-Id/u);
  });
});
