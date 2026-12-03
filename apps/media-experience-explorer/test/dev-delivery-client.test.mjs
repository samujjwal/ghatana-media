import assert from "node:assert/strict";
import test from "node:test";
import { createDevDeliveryClient } from "../src/dev-delivery-client.ts";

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
