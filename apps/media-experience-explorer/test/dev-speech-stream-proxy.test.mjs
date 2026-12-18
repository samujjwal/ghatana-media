import assert from "node:assert/strict";
import test from "node:test";
import { isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

test("only exact speech streaming operations are proxied", () => {
  for (const path of [
    "/dev/v1/speech/syntheses/replay",
    "/dev/v1/speech/syntheses/stream",
    "/dev/v1/speech/syntheses/stream/replay",
    "/dev/v1/speech/transcriptions/stream/open",
    "/dev/v1/speech/transcriptions/stream",
  ]) {
    assert.equal(isAllowedDevProjectProxyRequest("POST", path), true, path);
    for (const [method, url] of [["GET", path], ["POST", path + "/extra"], ["POST", path + "?x=1"],
      ["DELETE", path], ["POST", path + "%2Fother"]]) {
      assert.equal(isAllowedDevProjectProxyRequest(method, url), false, method + " " + url);
    }
  }
  assert.equal(isAllowedDevProjectProxyRequest("POST", "/dev/v1/speech/transcriptions/stream/replay"), false);
});

test("Vite forwards the bounded speech stream without broadening routes", async () => {
  const { createServer } = await import("node:http");
  const { fileURLToPath } = await import("node:url");
  const { createServer: createViteServer } = await import("vite");
  const seen = [];
  const upstream = createServer(async (request, response) => {
    let body = "";
    for await (const chunk of request) body += chunk;
    seen.push({ method: request.method, path: request.url, authorization: request.headers.authorization, body });
    response.writeHead(200, { "Content-Type": "application/x-ndjson" });
    response.write('{"event":"ack","scope":"DEV_ONLY","sequence":0}\n');
    setImmediate(() => response.end('{"event":"error","code":"RIGHTS_DECISION_STALE","status":403}\n'));
  });
  await new Promise((resolve) => upstream.listen(0, "127.0.0.1", resolve));
  const oldPort = process.env.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT;
  process.env.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT = String(upstream.address().port);
  let vite;
  try {
    vite = await createViteServer({ configFile: fileURLToPath(new URL("../vite.config.mjs", import.meta.url)),
      server: { host: "127.0.0.1", port: 0, strictPort: false }, logLevel: "silent" });
    await vite.listen();
    const origin = "http://127.0.0.1:" + vite.httpServer.address().port;
    const path = "/dev/v1/speech/transcriptions/stream";
    const result = await fetch(origin + path, { method: "POST", headers: { Authorization: "Bearer test-only" }, body: '{"streamId":"s1"}' });
    assert.equal(result.status, 200);
    assert.match(result.headers.get("content-type"), /^application\/x-ndjson/u);
    assert.deepEqual((await result.text()).trim().split("\n").map((line) => JSON.parse(line).event), ["ack", "error"]);
    assert.equal((await fetch(origin + path + "/other", { method: "POST" })).status, 404);
    assert.deepEqual(seen, [{ method: "POST", path, authorization: "Bearer test-only", body: '{"streamId":"s1"}' }]);
  } finally {
    await vite?.close();
    await new Promise((resolve) => upstream.close(resolve));
    if (oldPort === undefined) delete process.env.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT;
    else process.env.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT = oldPort;
  }
});
