import test from "node:test";
import assert from "node:assert/strict";
import { withLiveRequestDeadline } from "../src/dev-live-request-deadline.mjs";

test("live requests time out even when the transport ignores cancellation", async () => {
  let requestSignal;
  await assert.rejects(withLiveRequestDeadline(new AbortController().signal, 20, (signal) => {
    requestSignal = signal;
    return new Promise(() => {});
  }), /timed out/u);
  assert.equal(requestSignal.aborted, true);
});

test("owner cancellation ends a pending request and prevents work after an early abort", async () => {
  const owner = new AbortController();
  let requestSignal;
  const pending = withLiveRequestDeadline(owner.signal, 1_000, (signal) => {
    requestSignal = signal;
    return new Promise(() => {});
  });
  await Promise.resolve();
  owner.abort(new Error("signed out"));
  await assert.rejects(pending, /signed out/u);
  assert.equal(requestSignal.aborted, true);
  let called = false;
  await assert.rejects(withLiveRequestDeadline(owner.signal, 1_000, async () => {
    called = true;
  }), /signed out/u);
  assert.equal(called, false);
});

test("completed live requests return their result without later abort", async () => {
  let requestSignal;
  const result = await withLiveRequestDeadline(new AbortController().signal, 20, async (signal) => {
    requestSignal = signal;
    return "acknowledged";
  });
  assert.equal(result, "acknowledged");
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.equal(requestSignal.aborted, false);
});
