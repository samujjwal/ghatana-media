import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

const root = resolve(new URL("..", import.meta.url).pathname);
const { parse } = createRequire(resolve(root, "../ghatana-tools/package.json"))("yaml");

const runtime = readFileSync(resolve(root, "runtime-contracts/src/main/java/com/ghatana/media/runtime/MediaRuntimeContracts.java"), "utf8");
const runtimeRoot = resolve(root, "runtime-contracts/src/main/java/com/ghatana/media/runtime");
const jobView = readFileSync(resolve(runtimeRoot, "MediaJobView.java"), "utf8");
const projection = readFileSync(resolve(runtimeRoot, "MediaLifecycleProjection.java"), "utf8");
const handler = readFileSync(resolve(root, "launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java"), "utf8");
const openApi = parse(readFileSync(resolve(root, "contracts/openapi/media.yaml"), "utf8"));

function responseSchema(path, method, status) {
  return openApi.paths[path][method].responses[String(status)].content["application/json"].schema;
}

test("ProcessingJob HTTP schema mirrors the serialized runtime record without claiming canonical equivalence", () => {
  const recordFields = jobView.match(/public record MediaJobView\(([\s\S]*?)\)\s*\{/u)?.[1]
    .split("\n")
    .map((line) => line.trim().replace(/,$/u, ""))
    .filter(Boolean)
    .map((line) => {
      const match = line.match(/^(.+?)\s+(\w+)$/u);
      assert.ok(match, `unexpected ProcessingJob record field declaration: ${line}`);
      return { type: match[1], name: match[2] };
    });
  assert.ok(recordFields?.length, "serialized MediaJobView record is present");
  const runtimeValues = runtime.match(/public enum JobStatus \{([^}]+)\}/u)?.[1]
    .split(",").map((value) => value.trim());
  const runtimeJobTypes = runtime.match(/public enum JobType \{([^}]+)\}/u)?.[1]
    .split(",").map((value) => value.trim());
  assert.ok(runtimeValues?.length, "runtime JobStatus enum is present");
  assert.ok(runtimeJobTypes?.length, "runtime JobType enum is present");

  const schema = openApi.components.schemas.ProcessingJob;
  assert.deepEqual(Object.keys(schema.properties), recordFields.map(({ name }) => name), "OpenAPI describes each record field in source order");
  for (const { type, name } of recordFields) {
    const property = schema.properties[name];
    if (type === "String") {
      assert.deepEqual(property.type, ["providerId", "failureCode"].includes(name) ? ["string", "null"] : "string", name);
    } else if (type === "JobType" || type === "JobStatus" || type === "LogicalJobStatus") {
      assert.equal(property.type, "string", name);
    } else if (type === "Instant") {
      assert.deepEqual(property.type, ["startedAt", "completedAt"].includes(name) ? ["string", "null"] : "string", name);
      assert.equal(property.format, "date-time", name);
    } else if (type === "Map<String, Object>") {
      assert.equal(property.type, "object", name);
      assert.equal(property.additionalProperties, true, name);
    } else if (type === "long") {
      assert.equal(property.type, "integer", name);
      assert.equal(property.format, "int64", name);
      assert.equal(property.minimum, 1, name);
    } else {
      assert.fail(`unreviewed ProcessingJob field type: ${type} ${name}`);
    }
  }
  assert.match(handler, /json\(exchange, 200, runtime\.projectJobView\(job\)\)/u);
  assert.deepEqual(schema.properties.logicalStatus.enum,
    projection.match(/public enum LogicalJobStatus \{([^}]+)\}/u)[1].split(",").map(value => value.trim()));
  assert.deepEqual(schema.properties.jobType.enum, runtimeJobTypes);
  assert.deepEqual(schema.properties.status.enum, runtimeValues);
  assert.match(schema.description, /observed transport contract, not a canonical/u);
  assert.match(schema.properties.status.description, /equivalence remains unresolved/u);
  assert.ok(schema.additionalProperties, "the status observation does not narrow unrelated legacy response fields");

  assert.deepEqual(responseSchema("/api/v1/jobs", "post", 202), { $ref: "#/components/schemas/ProcessingJob" });
  assert.deepEqual(
    responseSchema("/api/v1/jobs", "get", 200).properties.jobs.items,
    { $ref: "#/components/schemas/ProcessingJob" },
  );
  assert.deepEqual(responseSchema("/api/v1/jobs/{jobId}", "get", 200), { $ref: "#/components/schemas/ProcessingJob" });
  assert.deepEqual(responseSchema("/api/v1/jobs/{jobId}/cancel", "post", 200), { $ref: "#/components/schemas/JobCancellationResponse" });
  assert.deepEqual(responseSchema("/api/v1/jobs/{jobId}/cancel", "post", 202), { $ref: "#/components/schemas/JobCancellationResponse" });
  const cancellationRoute = openApi.paths["/api/v1/jobs/{jobId}/cancel"].post;
  assert.ok(cancellationRoute.parameters.some((parameter) =>
    parameter.$ref === "#/components/parameters/IdempotencyKeyHeader"));
  assert.equal(cancellationRoute["x-ghatana-idempotency"].required, true);
  assert.equal(cancellationRoute["x-ghatana-idempotency"].scopeTemplate, "tenantId|principalId|jobId|requestId");
  assert.deepEqual(openApi.components.schemas.JobCancellationRequest.required,
    ["requestId", "expectedJobVersion"]);
  assert.equal(openApi.components.schemas.JobCancellationResponse.properties.automaticRetryAllowed.const, false);

  const platformOperation = openApi.components.schemas.PlatformOperation;
  assert.ok(!platformOperation.properties.state.enum.includes("OUTCOME_UNKNOWN"),
    "the separate PlatformOperation enum remains distinct until its owner mapping is decided");
});

test("stream response schemas match the public projection and expose its one-time token as a response value", () => {
  const session = openApi.components.schemas.StreamSession;
  const registration = openApi.components.schemas.StreamSessionRegistration;
  assert.equal(session.additionalProperties, false);
  assert.deepEqual(Object.keys(session.properties), [
    "tenantId", "sessionId", "principalId", "streamKind", "providerId", "state", "lastSequence",
    "bufferedBytes", "maximumBufferedBytes", "reconnectCount", "leaseExpiresAt", "createdAt",
    "updatedAt", "closedAt", "metadata", "version", "acknowledgementRevision", "finality",
  ]);
  assert.ok(!Object.hasOwn(session.properties, "sequenceTokenHash"));
  assert.ok(!Object.hasOwn(session.properties, "inFlightAttemptId"));
  assert.deepEqual(session.properties.state.enum, ["OPEN", "CONNECTED", "DEGRADED", "DRAINING", "CLOSED", "FAILED"]);
  assert.deepEqual(session.properties.finality.enum, ["NONE", "FINAL_ACKNOWLEDGED", "UNKNOWN"]);
  assert.equal(session.properties.maximumBufferedBytes.maximum, 1_073_741_824);
  assert.equal(registration.additionalProperties, false);
  assert.deepEqual(registration.required, ["session", "connectionToken"]);
  assert.equal(registration.properties.connectionToken.writeOnly, undefined);
  assert.match(registration.properties.connectionToken.description, /returned to the authenticated owner/u);
});

test("capture routes retain stream permissions and bounded source result semantics", () => {
  const manifest = JSON.parse(readFileSync(resolve(root, "config/route-manifest.json"), "utf8"));
  const base = "/api/v1/streams";
  const open = base + "/capture";
  const pull = base + "/{sessionId}/capture/{sequence}";
  for (const [path, peer] of [[open, base], [pull, base + "/{sessionId}/frames/{sequence}"]]) {
    const operation = openApi.paths[path].post;
    const route = manifest.routes.find(row => row.id === "POST " + path);
    assert.equal(route.visibility, "authenticated");
    assert.equal(route.operationId, operation.operationId);
    assert.equal(operation["x-ghatana-routeId"], route.id);
    assert.deepEqual(operation["x-ghatana-security"], openApi.paths[peer].post["x-ghatana-security"]);
    assert.ok(operation.responses["503"]);
  }
  const body = openApi.paths[open].post.requestBody.content["application/json"].schema;
  assert.deepEqual(body.allOf[0], openApi.paths[base].post.requestBody.content["application/json"].schema);
  assert.deepEqual(body.allOf[1].properties.streamKind.enum, ["AUDIO", "VIDEO"]);
  assert.deepEqual(responseSchema(open, "post", 201), responseSchema(base, "post", 201));
  const batch = openApi.paths[pull].post;
  assert.equal(batch.requestBody, undefined);
  assert.ok(batch.responses["409"]);
  assert.deepEqual(batch.parameters, openApi.paths[base + "/{sessionId}/frames/{sequence}"].post.parameters.slice(0, 4));
  assert.equal(responseSchema(pull, "post", 200).$ref, "#/components/schemas/StreamCaptureBatchResult");
  const result = openApi.components.schemas.StreamCaptureBatchResult;
  assert.equal(result.additionalProperties, false);
  assert.deepEqual(result.required, ["disposition", "acknowledgedFrames", "lastSourceCursor"]);
  const cursor = new RegExp(result.properties.lastSourceCursor.pattern, "u");
  for (const value of ["-1", "0", "9223372036854775807"]) assert.match(value, cursor);
  for (const value of ["-2", "01", "1.0", "1e2", "+1"]) assert.doesNotMatch(value, cursor);
  for (const kind of ["Audio", "Video"]) {
    const name = kind.toLowerCase();
    const source = readFileSync(resolve(root,
      `modules/${name}-streaming/src/main/java/com/ghatana/${name}/streaming/Grpc${kind}SourceCapture.java`), "utf8");
    const dispositions = source.match(/public enum Disposition\s*\{([^}]+)\}/u)[1].trim().split(/,\s*/u);
    assert.deepEqual(result.properties.disposition.enum, dispositions);
    assert.equal(result.properties.acknowledgedFrames.maximum, Number(source.match(/MAX_BATCH_FRAMES = (\d+);/u)[1]));
  }
});

test("principal-scoped upload, artifact, and job routes declare the principal header", () => {
  const routes = [
    ["/api/v1/artifacts/uploads", "post"],
    ["/api/v1/artifacts/uploads/{uploadId}", "get"],
    ["/api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}", "put"],
    ["/api/v1/artifacts/uploads/{uploadId}/complete", "post"],
    ["/api/v1/artifacts/{artifactId}", "get"],
    ["/api/v1/jobs", "post"],
    ["/api/v1/jobs", "get"],
    ["/api/v1/jobs/{jobId}", "get"],
    ["/api/v1/jobs/{jobId}/cancel", "post"],
  ];
  for (const [path, method] of routes) {
    assert.ok(openApi.paths[path][method].parameters.some(
      (parameter) => parameter.$ref === "#/components/parameters/PrincipalHeader",
    ), `${method.toUpperCase()} ${path} declares PrincipalHeader`);
  }
});

test("upload creation binds required key to tenant, principal, and full payload fingerprint", () => {
  const operation = openApi.paths["/api/v1/artifacts/uploads"].post;
  assert.ok(operation.parameters.some(
    (parameter) => parameter.$ref === "#/components/parameters/IdempotencyKeyHeader",
  ));
  assert.equal(operation["x-ghatana-idempotency"].required, true);
  assert.equal(operation["x-ghatana-idempotency"].payloadHashRequired, true);
  assert.equal(operation["x-ghatana-idempotency"].scopeTemplate, "tenantId|principalId|idempotencyKey");
  assert.equal(operation["x-ghatana-idempotency"].payloadBinding, "canonical-media-upload-request-v1");
  assert.match(openApi.components.parameters.IdempotencyKeyHeader.description, /different payload is rejected/u);
});

test("upload completion replay binds to the persisted request and original artifact", () => {
  const operation = openApi.paths["/api/v1/artifacts/uploads/{uploadId}/complete"].post;
  const contract = operation["x-ghatana-idempotency"];
  assert.equal(contract.scopeTemplate, "tenantId|principalId|uploadId");
  assert.equal(contract.payloadBinding,
    "persisted-upload-request-fingerprint-and-stable-artifact-id");
  assert.equal(contract.legacyOrUncertainState,
    "fail-closed-without-recreating-the-artifact");
  assert.ok(!operation.parameters.some((parameter) =>
    parameter.$ref === "#/components/parameters/IdempotencyKeyHeader"));
});

test("UploadRequest mirrors the runtime body identity fields and requires its principal", () => {
  const record = runtime.match(/public record UploadRequest\(([\s\S]*?)\)\s*\{/u)?.[1];
  assert.ok(record, "runtime UploadRequest record is present");
  const fields = record.split("\n").map((field) => field.trim().replace(/,$/u, "")).filter(Boolean)
    .map((field) => field.match(/^(.+?)\s+(\w+)$/u));
  assert.ok(fields.every(Boolean), "UploadRequest fields have supported record declarations");
  const names = handler.match(/requireExactKeys\(body, Set\.of\(([^)]+)\),\s*"upload request"\)/u)[1]
    .split(",").map(key => JSON.parse(key.trim()));
  assert.deepEqual(fields.map((match) => match[2]), [...names, "absoluteExpiresAt"],
    "fixed absolute expiry is internal and cannot be supplied in the HTTP request");
  const schema = openApi.components.schemas.UploadRequest;
  assert.deepEqual(Object.keys(schema.properties), names, "OpenAPI describes the exact UploadRequest record fields");
  assert.deepEqual(schema.required, names, "all public UploadRequest fields are required on the HTTP request");
  assert.equal(schema.properties.principalId.type, "string");
  assert.deepEqual(schema.properties.classification.enum, ["PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"]);
  assert.match(runtime, /requestedClassification\.equals\(classification\)/u);
  assert.match(runtime, /"PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"/u);
});
