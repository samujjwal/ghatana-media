import assert from "node:assert/strict";
import test from "node:test";
import { createDevDeliveryClient } from "../src/dev-delivery-client.ts";

const identity = { requestId: "request-1", artifactId: "artifact-1", artifactVersionId: "av1_export", destinationId: "dev-http-receiver" };
const unknown = {
  scope: "DEV_ONLY", ...identity, artifactDigest: "sha256:" + "a".repeat(64), status: "OUTCOME_UNKNOWN", ackState: "UNKNOWN",
  acknowledgedBytes: 0, destinationReceivedBytes: null, destinationConfirmed: false, destinationReceiptRef: null,
  failure: null, observedAt: null, replayed: true,
};
const clientFor = () => createDevDeliveryClient({ origin: "http://127.0.0.1:8090", bearerToken: () => "fixture-token" });

test("a lost export response reads the exact ledger identity without repeating delivery", async (t) => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    requests.push([init.method, new URL(url).pathname]);
    if (init.method === "POST") throw new Error("response lost");
    return Response.json(unknown);
  });
  const result = await clientFor().exportArtifact(identity);
  assert.equal(result.view.ackState, "UNKNOWN");
  assert.deepEqual(requests, [["POST", "/dev/v1/exports"], ["GET", "/dev/v1/exports/request-1"]]);
});

test("a lost resume response cannot recover a different digest or repeat the mutation", async (t) => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    requests.push([init.method, new URL(url).pathname]);
    if (init.method === "POST") return new Response("unavailable", { status: 503 });
    return Response.json(requests.length === 1 ? unknown : { ...unknown, artifactDigest: "sha256:" + "b".repeat(64) });
  });
  await assert.rejects(clientFor().reconcile(identity.requestId, true, identity), { code: "OUTCOME_UNKNOWN" });
  assert.deepEqual(requests, [["GET", "/dev/v1/exports/request-1"], ["POST", "/dev/v1/exports/request-1/reconcile"],
    ["GET", "/dev/v1/exports/request-1"]]);
});

test("a lost response with no matching ledger entry remains unknown", async (t) => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (_url, init) => {
    requests.push(init.method);
    if (init.method === "POST") throw new Error("response lost");
    return Response.json({ ...unknown, destinationId: "another-destination" });
  });
  await assert.rejects(clientFor().exportArtifact(identity), { code: "OUTCOME_UNKNOWN" });
  assert.deepEqual(requests, ["POST", "GET"]);
});

test("resume accepts only an acknowledgment with the preflight artifact digest", async (t) => {
  const view = {
    scope: "DEV_ONLY", requestId: "request-1", artifactId: "artifact-1", artifactVersionId: "av1_export",
    artifactDigest: "sha256:" + "a".repeat(64), destinationId: "dev-http-receiver",
    status: "OUTCOME_UNKNOWN", ackState: "UNKNOWN", acknowledgedBytes: 0, destinationReceivedBytes: null,
    destinationConfirmed: false, destinationReceiptRef: null, failure: null, observedAt: null, replayed: true,
  };
  const delivered = {
    ...view, status: "DESTINATION_CONFIRMED", ackState: "DELIVERED", acknowledgedBytes: 123,
    destinationConfirmed: true, destinationReceiptRef: "receipt-1",
  };
  let acknowledgement = { ...delivered, artifactDigest: "sha256:" + "b".repeat(64) };
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    requests.push([init.method, new URL(url).pathname]);
    return Response.json(init.method === "GET" ? view : acknowledgement);
  });
  const client = createDevDeliveryClient({ origin: "http://127.0.0.1:8090", bearerToken: () => "fixture-token" });

  await assert.rejects(client.reconcile(view.requestId, true), { code: "OUTCOME_UNKNOWN", httpStatus: 200 });
  assert.deepEqual(requests, [
    ["GET", "/dev/v1/exports/request-1"],
    ["POST", "/dev/v1/exports/request-1/reconcile"],
  ]);
  acknowledgement = delivered;
  const result = await client.reconcile(view.requestId, true);
  assert.deepEqual(result.view, delivered);
});
