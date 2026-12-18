import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import { execFile } from "node:child_process";
import { mkdtemp, open, readFile, rename, rm, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { promisify } from "node:util";

const exec = promisify(execFile);
const sha256 = bytes => createHash("sha256").update(bytes).digest("hex");

// Persist the intent before dispatch. An interrupted or ambiguous dispatch is never repeated.
export async function saveJ18State(path, state) {
  const temporary = path + "." + randomUUID() + ".tmp";
  try {
    const file = await open(temporary, "wx", 0o600);
    try {
      await file.writeFile(JSON.stringify(state, null, 2) + "\n");
      await file.sync();
    } finally { await file.close(); }
    await rename(temporary, path);
    const directory = await open(dirname(path), "r");
    try { await directory.sync(); } finally { await directory.close(); }
  } finally { await unlink(temporary).catch(() => {}); }
}

export async function submitJ18Once(path, expected, submit, retryDenied = false, requireFresh = false) {
  const lockPath = path + ".submit-lock";
  const lock = await open(lockPath, "wx", 0o600);
  try {
    const state = JSON.parse(await readFile(path, "utf8"));
    for (const [key, value] of Object.entries(expected)) assert.equal(state[key], value);
    if (requireFresh) {
      assert.ok(!state.submissionIntent && !state.admission, "A fresh submission is required for scoped verification");
    }
    if (state.admission?.outcome === "REQUEST_ACKNOWLEDGED") return state.admission;
    if (retryDenied) {
      assert.equal(state.admission?.outcome, "NOT_ADMITTED", "Only a definite refusal can be retried");
      assert.equal(state.admission.requestId, state.requestId);
      assert.match(state.admission.reason ?? "", /^WORKLOAD_DELEGATION_DENIED:/);
      assert.equal(state.submissionIntent?.effectDigest, state.preparation.effectDigest);
      assert.ok(!state.priorRefusals?.length, "A denied submission has already been retried");
      state.priorRefusals = [{ admission: state.admission, intent: state.submissionIntent }];
      delete state.admission;
      delete state.submissionIntent;
    }
    assert.ok(!state.submissionIntent && !state.admission, "Prior submission requires reconciliation");
    state.submissionIntent = { requestId: state.requestId, effectDigest: state.preparation.effectDigest };
    await saveJ18State(path, state);
    state.admission = await submit(state.preparation);
    await saveJ18State(path, state);
    return state.admission;
  } finally {
    await lock.close();
    await unlink(lockPath);
  }
}

/** Observe an ambiguous submission without replaying or changing its durable client state. */
export async function reconcileJ18ReadOnly(state, canonical) {
  const intent = state.submissionIntent;
  const preparation = state.preparation;
  assert.ok(intent && preparation && intent.requestId === state.requestId
    && intent.effectDigest === preparation.effectDigest, "An exact saved submission intent is required");
  const list = await canonical.listJobs({ limit: 1000 });
  const matches = list.jobs.filter(job => job.requestId === intent.requestId);
  if (matches.length !== 1) return { outcome: "UNKNOWN", reason: "No unique job in the observed bounded page" };
  const job = await canonical.getJobByRequest(matches[0].jobId, intent.requestId);
  assert.equal(job.requestId, intent.requestId);
  assert.match(job.requestFingerprint, /^sha256:[0-9a-f]{64}$/u);
  const readback = await canonical.getFinalRenderJobReadback(job.jobId, job.requestId, job.requestFingerprint);
  // These are observation joins only. Publication still requires assertJ18Published against the saved preparation.
  const observed = { logicalJobId: job.jobId, requestId: job.requestId, requestFingerprint: job.requestFingerprint,
    sourceSnapshotDigest: preparation.sourceSnapshot.snapshotDigest, renderProfileRef: preparation.profile.profileRef };
  return { outcome: "OBSERVED", readback, observed };
}

export function assertJ18Published(readback, ack, binding, preparation) {
  assert.equal(readback.outcome, "OBSERVED");
  assert.equal(readback.readObservation?.effectFinality, "PUBLISHED");
  const result = readback.j18MultitrackRenderResult;
  assert.ok(result);
  assert.equal(result.requestId, ack.requestId);
  assert.equal(result.logicalJobId, ack.logicalJobId);
  assert.equal(result.sourceSnapshotDigest, ack.sourceSnapshotDigest);
  assert.equal(result.renderProfileRef, ack.renderProfileRef);
  assert.deepEqual(result.projectRevisionRef, { tenantId: binding.tenantId, projectId: binding.projectId,
    revisionId: binding.revisionId });
  assert.deepEqual(result.timelineRef, { tenantId: binding.tenantId, projectId: binding.projectId,
    timelineId: binding.timelineId, semanticVersionId: binding.timelineVersion });
  assert.deepEqual(result.exactSourceVersionRefs, preparation.sourceSnapshot.artifactVersionRefs.map(ref => ref.identity));
  assert.equal(result.companionArtifacts?.length, 1);
  return result;
}

/** Independently decode the exact downloaded bytes before treating them as a finished master. */
export async function verifyJ18Master(directory, video, captions, result, captionSource, graphicSource) {
  assert.equal(sha256(video), result.contentDigest);
  assert.equal(sha256(captions), result.companionArtifacts[0].contentDigest);
  const vtt = Buffer.from(captions).toString("utf8");
  assert.ok(vtt.startsWith("WEBVTT"));
  const time = value => value.split(":").length === 2 ? `00:${value}` : value;
  const cues = text => [...text.matchAll(/((?:\d{2}:)?\d{2}:\d{2}\.\d{3})\s+-->\s+((?:\d{2}:)?\d{2}:\d{2}\.\d{3})[^\n]*\n([^\n]+)/gu)]
    .map(([, start, end, text]) => [time(start), time(end), text.trim()]);
  assert.ok(cues(vtt).length > 0);
  assert.deepEqual(cues(vtt), cues(Buffer.from(captionSource).toString("utf8")));
  const file = join(directory, "master.mp4");
  assert.equal(sha256(await readFile(file)), sha256(video), "The decoded file must be the downloaded master");
  const options = { timeout: 60000, maxBuffer: 1024 * 1024 };
  const { stdout } = await exec("ffprobe", ["-v", "error", "-count_frames", "-show_streams", "-show_format", "-of", "json", file], options);
  const probe = JSON.parse(stdout);
  const videoStreams = probe.streams.filter(stream => stream.codec_type === "video");
  const audioStreams = probe.streams.filter(stream => stream.codec_type === "audio");
  const subtitleStreams = probe.streams.filter(stream => stream.codec_type === "subtitle");
  assert.equal(videoStreams.length, 1);
  assert.equal(audioStreams.length, 1);
  assert.equal(subtitleStreams.length, 1);
  assert.equal(videoStreams[0].codec_name, "h264");
  assert.equal(videoStreams[0].width, 640);
  assert.equal(videoStreams[0].height, 360);
  assert.equal(videoStreams[0].avg_frame_rate, "25/1");
  assert.equal(Number(videoStreams[0].nb_read_frames), 200);
  assert.equal(videoStreams[0].pix_fmt, "yuv420p");
  assert.equal(videoStreams[0].color_range, "tv");
  for (const field of ["color_space", "color_primaries", "color_transfer"]) {
    assert.equal(videoStreams[0][field], "bt709", `Unexpected video ${field}`);
  }
  assert.equal(audioStreams[0].codec_name, "aac");
  assert.equal(audioStreams[0].sample_rate, "48000");
  assert.equal(audioStreams[0].channels, 2);
  assert.equal(subtitleStreams[0].codec_name, "mov_text");
  assert.ok(Math.abs(Number(probe.format.duration) - 8) <= 0.12);
  await exec("ffmpeg", ["-v", "error", "-xerror", "-i", file, "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"], options);
  const { stdout: muxedCaptions } = await exec("ffmpeg", ["-v", "error", "-i", file, "-map", "0:s:0", "-f", "webvtt", "-"], options);
  assert.deepEqual(cues(muxedCaptions), cues(vtt), "Muxed captions must match the exact companion cues");
  await verifyJ18CreditOverlay(file, graphicSource, options);
  return { videoSha256: sha256(video), captionsSha256: sha256(captions), frames: 200, durationSeconds: Number(probe.format.duration) };
}

/** Compare the decoded frame with the exact cataloged graphic at its committed position and time. */
async function verifyJ18CreditOverlay(master, graphicSource, options) {
  assert.ok(Buffer.isBuffer(graphicSource) && graphicSource.length >= 24, "Exact graphic source is required");
  assert.equal(graphicSource.subarray(0, 8).toString("hex"), "89504e470d0a1a0a");
  assert.equal(graphicSource.readUInt32BE(16), 600);
  assert.equal(graphicSource.readUInt32BE(20), 68);
  const scratch = await mkdtemp(join(tmpdir(), "j18-credit-check-"));
  try {
    const source = join(scratch, "credit.png");
    await writeFile(source, graphicSource, { mode: 0o600 });
    const raw = async (args, format) => (await exec("ffmpeg", ["-v", "error", "-threads", "1", ...args,
      "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", format, "-"], { ...options, encoding: "buffer" })).stdout;
    const graphic = await raw(["-i", source], "rgba");
    const frame = await raw(["-ss", "3", "-i", master], "rgb24");
    assert.equal(graphic.length, 600 * 68 * 4);
    assert.equal(frame.length, 640 * 360 * 3);
    const luma = (r, g, b) => 0.2126 * r + 0.7152 * g + 0.0722 * b;
    let text = 0, panel = 0, textCount = 0, panelCount = 0;
    const white = (i) => graphic[i] === 255 && graphic[i + 1] === 255 && graphic[i + 2] === 255 && graphic[i + 3] === 255;
    for (let y = 1; y < 67; y++) for (let x = 1; x < 599; x++) {
      const i = (y * 600 + x) * 4;
      const j = ((y + 100) * 640 + x + 20) * 3;
      const value = luma(frame[j], frame[j + 1], frame[j + 2]);
      if (white(i) && white(i - 4) && white(i + 4) && white(i - 2400) && white(i + 2400)) {
        text += value; textCount++;
      } else if (graphic[i] === 14 && graphic[i + 1] === 29 && graphic[i + 2] === 44 && graphic[i + 3] === 238) {
        panel += value; panelCount++;
      }
    }
    assert.ok(textCount > 100 && panelCount > 10000, "Expected generated credit geometry was not found");
    assert.ok(text / textCount - panel / panelCount > 100, "Decoded master is missing the source-matched credit contrast");
  } finally {
    await rm(scratch, { recursive: true, force: true });
  }
}
