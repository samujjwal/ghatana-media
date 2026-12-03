import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { MediaHttpTransport } from "@audio-video/client/http-core";

const { path, body } = JSON.parse(readFileSync(0, "utf8"));
const method = body === undefined ? "GET" : "POST";
assert.ok(method === "GET" ? path === "/dev/v1/providers/catalog"
  : ["/dev/v1/vision/analyses", "/dev/v1/vision/tracks"].includes(path));
const { MEDIA_TEST_BASE_URL: baseUrl, MEDIA_TEST_TENANT: tenantId, MEDIA_TEST_TOKEN: token } = process.env;
assert.ok(baseUrl && tenantId && token);
const target = new URL(path, baseUrl);
assert.equal(target.hostname, "127.0.0.1");
let dispatchCount = 0;
const transport = new MediaHttpTransport({
  baseUrl, tenantId, getAccessToken: () => token, requestTimeoutMs: 110_000,
  fetchImpl: (url, init) => {
    assert.equal(String(url), target.href);
    assert.equal(init.method, method);
    assert.equal(++dispatchCount, 1, "a provider fault must not trigger a second dispatch or fallback");
    return fetch(url, init);
  },
});
const read = async (response) => ({ status: response.status, body: await response.json() });
const result = body === undefined
  ? await read(await transport.fetchRaw(target.href, { method }))
  : await transport.fetchRawMutation(target.href, { method, body: JSON.stringify(body) }, { "Content-Type": "application/json" }, read);
assert.equal(dispatchCount, 1);
process.stdout.write(JSON.stringify(result));
