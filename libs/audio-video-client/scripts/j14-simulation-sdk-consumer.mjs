import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { MediaDevOnlySimulationClient } from "@audio-video/client/dev-simulation";

const required = (name) => {
  const value = process.env[name];
  if (!value) throw new Error(`Missing test-only environment value: ${name}`);
  return value;
};

const request = JSON.parse(readFileSync(0, "utf8"));
const client = new MediaDevOnlySimulationClient({
  baseUrl: required("MEDIA_DEV_SIMULATION_BASE_URL"),
  tenantId: required("MEDIA_DEV_SIMULATION_TENANT_ID"),
  defaultHeaders: { "X-Principal-Id": required("MEDIA_DEV_SIMULATION_PRINCIPAL_ID") },
  getAccessToken: () => required("MEDIA_DEV_SIMULATION_TOKEN"),
});

const run = await client.runSimulation(request);
const readback = await client.getSimulation(run.simulationId);
const plotBytes = await client.readPlotContent(run);
const plotReadbackSha256 = createHash("sha256").update(plotBytes).digest("hex");
const runPlot = run.plotArtifact;
const readbackPlot = readback.plotArtifact;

if (readback.simulationId !== run.simulationId
  || readback.resultArtifact.artifactVersionId !== run.resultArtifact.artifactVersionId
  || readback.resultArtifact.sha256 !== run.resultArtifact.sha256
  || !runPlot || !readbackPlot
  || readbackPlot.artifactVersionId !== runPlot.artifactVersionId
  || readback.lineage.siblings?.plot?.artifactVersionId !== runPlot.artifactVersionId
  || readbackPlot.sha256 !== runPlot.sha256
  || plotReadbackSha256 !== runPlot.sha256) {
  throw new Error("SDK result or exact-version plot readback did not match the hosted run.");
}

process.stdout.write(JSON.stringify({ run, readback, plotReadbackSha256 }));
