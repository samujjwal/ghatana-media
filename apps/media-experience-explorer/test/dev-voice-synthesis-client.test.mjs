import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import test from "node:test";
import vm from "node:vm";

const require = createRequire(import.meta.url);
const ts = require("typescript");
const sourcePath = resolve(import.meta.dirname, "../src/dev-voice-synthesis-client.ts");
const REQUEST_ID = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;

function voiceWav(samples) {
  const wav = Buffer.alloc(44 + samples * 2);
  wav.write("RIFF", 0);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(24000, 24);
  wav.writeUInt32LE(48000, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(samples * 2, 40);
  return wav;
}

const sha256 = (bytes) => createHash("sha256").update(bytes).digest("hex");
const AUDIO_SHA = sha256(voiceWav(24000));

class FakeVoiceError extends Error {
  constructor(code, status, message) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

class FakeTimelineError extends Error {
  constructor(code, status, message) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

async function loadClient(targetFailure, requests) {
  let failed = false;
  const failOnce = (operation) => {
    if (!failed && targetFailure === operation) {
      failed = true;
      throw new FakeTimelineError("OUTCOME_UNKNOWN", 0, "The host committed but the response was lost.");
    }
  };
  class FakeTimelineClient {
    constructor() {}
    async getContext() {
      return { tenantId: "tenant-1", selectedAuthorizedWorkspaceId: "workspace-1" };
    }
    async createProject(request) {
      requests.createProject.push({ ...request });
      failOnce("createProject");
      return { project: { projectId: "project-1" }, initialRevision: { revisionId: "revision-0" } };
    }
    async createTimeline(projectId, request) {
      requests.createTimeline.push({ projectId, ...request });
      failOnce("createTimeline");
      return { revision: { revisionId: "revision-1" } };
    }
    async editTimeline(projectId, timelineId, request) {
      requests.editTimeline.push({ projectId, timelineId, ...request });
      failOnce("editTimeline");
      const prior = requests.timelines?.[0]?.graph.clips ?? [];
      const next = request.edits.find((edit) => edit.type === "putClip").clip;
      requests.timelines = [{ semanticVersionId: "semantic-2", graph: {
        timelineId, scenes: [{ sceneId: "scene-voice", order: 0 }], clips: [...prior, next], tracks: [{ trackId: "audio-voice", sceneId: "scene-voice", kind: "AUDIO", order: 0 }],
      } }];
      requests.revision = { tenantId: "tenant-1", projectId, revisionId: "revision-2",
        parentRevisionId: request.expectedHeadRevisionId, timelines: requests.timelines };
      return { revision: requests.revision };
    }
    async getRevision(projectId, revisionId) {
      (requests.reads ??= []).push({ projectId, revisionId });
      failOnce("getRevision");
      return { revision: requests.adjustRead ? requests.adjustRead(requests.revision) : requests.revision };
    }
    async getProject(projectId) {
      return {
        project: { projectId },
        currentRevision: { revisionId: "revision-2", timelines: requests.timelines ?? [] },
      };
    }
  }

  const output = ts.transpileModule(await readFile(sourcePath, "utf8"), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const voiceModule = ts.transpileModule(await readFile(resolve(import.meta.dirname,
    "../../../libs/audio-video-ui/src/screens/devVoiceSynthesis.ts"), "utf8"), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const voiceSandbox = { exports: {}, require: () => ({}) };
  vm.runInNewContext(voiceModule, voiceSandbox);
  const contentModule = ts.transpileModule(await readFile(resolve(import.meta.dirname,
    "../../../libs/audio-video-ui/src/screens/devArtifactContent.ts"), "utf8"), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const contentSandbox = { exports: {}, crypto: globalThis.crypto, Uint8Array };
  vm.runInNewContext(contentModule, contentSandbox);
  const sandbox = {
    exports: {},
    require(specifier) {
      if (specifier === "@audio-video/ui/screens") return {
        DevVoiceHostError: FakeVoiceError, parseVoiceSynthesisView: voiceSandbox.exports.parseVoiceSynthesisView,
        voicePcmSampleCount: voiceSandbox.exports.voicePcmSampleCount,
        DevContentError: contentSandbox.exports.DevContentError, readVerifiedContent: contentSandbox.exports.readVerifiedContent,
      };
      if (specifier === "@audio-video/client/dev-project-timeline") {
        return { MediaDevProjectTimelineClient: FakeTimelineClient, MediaDevProjectTimelineError: FakeTimelineError };
      }
      if (specifier === "./dev-artifact-content-client") return { createDevArtifactContentClient: () => async (request) => {
        (requests.audioReads ??= []).push(request);
        return { status: 200, contentType: "audio/wav", bytes: requests.audioBytes ?? voiceWav(24000) };
      } };
      if (specifier === "./dev-voice-synthesis-stream") return {};
      throw new Error(`Unexpected dependency ${specifier}`);
    },
    crypto: globalThis.crypto,
    TextEncoder,
    Uint8Array,
  };
  vm.runInNewContext(output, sandbox, { filename: sourcePath });
  return sandbox.exports.createDevVoiceSynthesisClient;
}

async function speechFetch(url, init, samples = 24000) {
  assert.equal(init.method, "GET");
  const parsed = new URL(url);
  const id = decodeURIComponent(parsed.pathname.split("/").at(-1));
  assert.ok(parsed.searchParams.get("versionId"), "placement must name the requested immutable version");
  const body = {
    schema: "media.dev.speech-output.v1", scope: "DEV_ONLY", outputId: id,
    artifact: { artifactId: id, artifactVersionId: id === "audio" ? "v1" : "version-1",
      sha256: sha256(voiceWav(samples)), contentType: "audio/wav", sizeBytes: 44 + samples * 2 },
    lineage: { speechSchema: "media.dev.speech-output.v1", scope: "DEV_ONLY", kind: "LOCAL_TTS_AUDIO",
      voice: "stock", locale: "en-US", requestId: "request-1",
      model: { modelId: "model", revision: "revision", weightsSha256: "b".repeat(64),
        manifestSha256: "c".repeat(64), licenseSpdx: "Apache-2.0" },
      audio: { durationMillis: Math.floor(samples * 1000 / 24000), sampleRate: 24000, channels: 1, bitsPerSample: 16, voiceCloning: "NOT_SUPPORTED" } },
  };
  return { ok: true, status: 200, json: async () => body };
}

test("timeline mutation retries replay bounded request ids after ambiguous responses", async () => {
  for (const targetFailure of ["createProject", "createTimeline", "editTimeline"]) {
    const requests = { createProject: [], createTimeline: [], editTimeline: [] };
    const createClient = await loadClient(targetFailure, requests);
    const client = createClient({
      origin: "http://127.0.0.1:4173",
      bearerToken: () => "dev-token",
      fetch: speechFetch,
    });
    const request = {
      clipId: "voice-synthesis-request-1",
      artifactId: "artifact-1",
      artifactVersionId: "version-1",
      sha256: AUDIO_SHA,
      durationMillis: 1000,
      sampleRate: 24000,
    };

    await assert.rejects(client.addToTimeline(request), (error) => error.code === "OUTCOME_UNKNOWN");
    const placement = await client.addToTimeline(request);
    assert.equal(placement.clipId, request.clipId);

    const repeatedIds = [
      requests.createProject.map(({ requestId }) => requestId),
      requests.createTimeline.map(({ requestId }) => requestId),
      requests.editTimeline.map(({ requestId }) => requestId),
    ];
    for (const ids of repeatedIds) {
      for (const requestId of ids) {
        assert.ok(REQUEST_ID.test(requestId), `valid bounded requestId: ${requestId}`);
        assert.ok(requestId.length <= 128);
      }
      if (ids.length > 1) assert.equal(new Set(ids).size, 1, `${targetFailure} retry reuses the same requestId`);
    }

    const firstEditId = requests.editTimeline[0]?.requestId;
    await client.addToTimeline({ ...request, clipId: "voice-synthesis-request-2" });
    assert.notEqual(requests.editTimeline.at(-1)?.requestId, firstEditId, "a different synthesis clip gets its own edit key");
  }
});

test("reopening a voice output sends the selected opaque version", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [] };
  const createClient = await loadClient(null, requests);
  const urls = [];
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: async (url, init) => {
    urls.push(new URL(url));
    return { ok: true, status: 200, json: async () => ({}) };
  } });
  await client.readOutput("audio", "av1_original");
  await client.readOutput("audio");
  assert.equal(urls[0].pathname, "/dev/v1/speech/outputs/audio");
  assert.equal(urls[0].searchParams.get("versionId"), "av1_original");
  assert.equal(urls[1].search, "");
});

test("voice placement replay refuses replaced sources and moved clips without overwriting", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [], timelines: [] };
  const createClient = await loadClient(null, requests);
  const outputReads = [];
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: (url, init) => {
    outputReads.push(new URL(url));
    return speechFetch(url, init);
  } });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: AUDIO_SHA, durationMillis: 1000, sampleRate: 24000 };
  await client.addToTimeline(request);
  assert.ok(outputReads.length > 0);
  assert.ok(outputReads.every((url) => url.pathname === "/dev/v1/speech/outputs/audio"
    && url.searchParams.get("versionId") === "v1"), "placement reopens only the selected immutable voice version");
  const clip = requests.editTimeline[0].edits[2].clip;
  const graph = requests.timelines[0].graph;
  assert.equal((await client.addToTimeline(request)).revisionId, "revision-2");
  for (const changed of [{ trackId: "other" }, { sceneId: "other" },
    { sourceIn: { ...clip.sourceIn, ticks: "3" } }, { storyDuration: { ...clip.storyDuration, ticks: "23" } },
    { sourceOut: { ...clip.sourceOut, rateNumerator: "25" } },
    { source: { ...clip.source, artifactId: "other" } }, { source: { ...clip.source, artifactVersionId: "v2" } }]) {
    graph.clips = [{ ...clip, ...changed }];
    await assert.rejects(client.addToTimeline(request), (error) =>
      error.code === "REVISION_CONFLICT" && error.status === 409);
  }
  assert.equal(requests.editTimeline.length, 1);
});

test("a lost revision read never claims success and exact recovery never reissues the edit", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [] };
  const createClient = await loadClient("getRevision", requests);
  const options = { origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: speechFetch };
  const client = createClient(options);
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: AUDIO_SHA, durationMillis: 1000, sampleRate: 24000 };
  await assert.rejects(client.addToTimeline(request), (error) =>
    error.code === "OUTCOME_UNKNOWN" && /project-1.*revision-2/u.test(error.message));
  const recovered = await createClient(options).readTimelinePlacement(request, "project-1", "revision-2");
  assert.equal(recovered.observedOnly, true);
  assert.equal((await client.addToTimeline(request)).observedOnly, true);
  assert.equal(requests.editTimeline.length, 1);
  assert.equal(requests.createProject.length, 1);
  assert.equal(requests.reads.length, 3);
  for (const changed of [{ tenantId: "other" }, { projectId: "another" }, { revisionId: "stale" },
    { timelines: [...requests.timelines, ...requests.timelines] }]) {
    requests.adjustRead = (revision) => ({ ...revision, ...changed });
    await assert.rejects(client.readTimelinePlacement(request, "project-1", "revision-2"),
      (error) => error.code === "REVISION_CONFLICT");
  }
  assert.equal(requests.editTimeline.length, 1);
});

test("a mismatched persisted graph after edit is unknown and mismatched timing never mutates", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [],
    adjustRead: (revision) => ({ ...revision, timelines: [] }) };
  const createClient = await loadClient(null, requests);
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: speechFetch });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: AUDIO_SHA, durationMillis: 1000, sampleRate: 24000 };
  await assert.rejects(client.addToTimeline({ ...request, durationMillis: 40 }), (error) => error.code === "REVISION_CONFLICT");
  assert.equal(requests.createProject.length, 0);
  await assert.rejects(client.addToTimeline(request), (error) => error.code === "OUTCOME_UNKNOWN");
  assert.equal(requests.editTimeline.length, 1);
});

test("voice placement and saved-revision checks reject changed source metadata before project access", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [] };
  const createClient = await loadClient(null, requests);
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: speechFetch });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: AUDIO_SHA, durationMillis: 1000, sampleRate: 24000 };
  for (const changed of [{ artifactVersionId: "v2" }, { sha256: "b".repeat(64) },
    { durationMillis: 999 }, { sampleRate: 48000 }]) {
    const invalid = { ...request, ...changed };
    await assert.rejects(client.addToTimeline(invalid), (error) => error.code === "REVISION_CONFLICT");
    await assert.rejects(client.readTimelinePlacement(invalid, "project-1", "revision-2"),
      (error) => error.code === "REVISION_CONFLICT");
  }
  assert.equal(requests.createProject.length, 0);
  assert.equal(requests.editTimeline.length, 0);
  assert.equal(requests.reads, undefined);
});

test("voice placement preserves every verified PCM sample across consecutive clips", async () => {
  const samples = 24013;
  const audioBytes = voiceWav(samples);
  const requests = { createProject: [], createTimeline: [], editTimeline: [], audioBytes };
  const createClient = await loadClient(null, requests);
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token",
    fetch: (url, init) => speechFetch(url, init, samples) });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: sha256(audioBytes), durationMillis: 1000, sampleRate: 24000 };
  await client.addToTimeline(request);
  await client.addToTimeline({ ...request, clipId: "clip-2" });
  const first = requests.editTimeline[0].edits[2].clip;
  const second = requests.editTimeline[1].edits[0].clip;
  assert.equal(first.sourceOut.ticks, String(samples));
  assert.equal(first.sourceOut.rateNumerator, "24000");
  assert.equal(first.storyDuration.ticks, String(samples));
  assert.equal(second.storyStart.ticks, String(samples));
  assert.equal(second.storyStart.rateNumerator, "24000");
  assert.equal((await client.readTimelinePlacement(request, "project-1", "revision-2")).observedOnly, true);
  assert.ok(requests.audioReads.every((read) => read.sha256 === request.sha256 && read.artifactVersionId === "v1"));
});

test("unverified or malformed WAV data cannot change the timeline", async () => {
  const valid = voiceWav(24000);
  const malformed = Buffer.from(valid);
  malformed.writeUInt32LE(48000, 24);
  for (const [audioBytes, expectedSha, errorCode] of [
    [malformed, sha256(malformed), "INVALID_SOURCE_AUDIO"],
    [malformed, sha256(valid), "CONTENT_DIGEST_MISMATCH"],
  ]) {
    const requests = { createProject: [], createTimeline: [], editTimeline: [], audioBytes };
    const createClient = await loadClient(null, requests);
    const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: speechFetch });
    // The second case exercises a host that claims a digest different from the returned bytes.
    const fetch = async (url, init) => {
      const response = await speechFetch(url, init);
      const body = await response.json();
      body.artifact.sha256 = expectedSha;
      return { ...response, json: async () => body };
    };
    const verifiedClient = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch });
    const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
      sha256: expectedSha, durationMillis: 1000, sampleRate: 24000 };
    await assert.rejects(verifiedClient.addToTimeline(request), (error) => error.code === errorCode);
    assert.equal(requests.createProject.length, 0);
    assert.equal(requests.editTimeline.length, 0);
    assert.equal(client.projectId(), null);
  }
});

test("legacy exact frame placements remain readable while truncated ones are refused", async () => {
  const requests = { createProject: [], createTimeline: [], editTimeline: [] };
  const createClient = await loadClient(null, requests);
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch: speechFetch });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: AUDIO_SHA, durationMillis: 1000, sampleRate: 24000 };
  await client.addToTimeline(request);
  const graph = requests.timelines[0].graph;
  const original = graph.clips[0];
  graph.clips = [{ ...original,
    sourceIn: { ...original.sourceIn, ticks: "0", rateNumerator: "24" },
    sourceOut: { ...original.sourceOut, ticks: "24", rateNumerator: "24" },
    storyDuration: { ...original.storyDuration, ticks: "24", rateNumerator: "24" },
    storyStart: { ...original.storyStart, ticks: "0", rateNumerator: "24" } }];
  assert.equal((await client.readTimelinePlacement(request, "project-1", "revision-2")).observedOnly, true);
  graph.clips[0] = { ...graph.clips[0], sourceOut: { ...graph.clips[0].sourceOut, ticks: "23" } };
  await assert.rejects(client.readTimelinePlacement(request, "project-1", "revision-2"),
    (error) => error.code === "REVISION_CONFLICT");
});

test("a verified WAV with RIFF metadata uses PCM frames and rejects inconsistent lineage", async () => {
  const wav = voiceWav(24000);
  const metadata = Buffer.from([0x4a, 0x55, 0x4e, 0x4b, 3, 0, 0, 0, 1, 2, 3, 0]);
  const withMetadata = Buffer.concat([wav.subarray(0, 36), metadata, wav.subarray(36)]);
  withMetadata.writeUInt32LE(withMetadata.length - 8, 4);
  const requests = { createProject: [], createTimeline: [], editTimeline: [], audioBytes: withMetadata };
  const createClient = await loadClient(null, requests);
  let durationMillis = 1000;
  const fetch = async (url, init) => {
    const response = await speechFetch(url, init);
    const body = await response.json();
    body.artifact.sha256 = sha256(withMetadata);
    body.artifact.sizeBytes = withMetadata.length;
    body.lineage.audio.durationMillis = durationMillis;
    return { ...response, json: async () => body };
  };
  const client = createClient({ origin: "http://127.0.0.1:4173", bearerToken: () => "token", fetch });
  const request = { clipId: "clip-1", artifactId: "audio", artifactVersionId: "v1",
    sha256: sha256(withMetadata), durationMillis: 1000, sampleRate: 24000 };
  durationMillis = 999;
  await assert.rejects(client.addToTimeline({ ...request, durationMillis }), (error) => error.code === "REVISION_CONFLICT");
  assert.equal(requests.createProject.length, 0);
  durationMillis = 1000;
  await client.addToTimeline(request);
  assert.equal(requests.editTimeline[0].edits[2].clip.sourceOut.ticks, "24000");
});
