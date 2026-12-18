/**
 * DEV_ONLY live capture page (J-29). A synthetic WebAudio oscillator (no microphone) is captured by an AudioWorklet,
 * cut into 960-sample (20 ms at 48 kHz) PCM16 frames, and streamed to /dev/v1/live-sessions with a sequence number, an
 * exact PTS in samples and a CRC-32 per frame. The page keeps every frame until the host acknowledges it, resumes from the
 * host's acknowledged prefix after a network error, and treats a typed terminal answer (revoked, expired, aborted,
 * unknown) as the end of the session: it stops capturing and never reports a stored result it did not receive. After the
 * host has stored the stream the page reads the stored WAV back and compares it byte for byte with what it sent.
 */
import { describeContentFailure, readVerifiedContent } from "@audio-video/ui/screens";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { appendCapturedSamples, FRAME_SAMPLES, trailingSamplesOmittedMessage } from "./dev-live-frameizer.mjs";
import { withLiveRequestDeadline } from "./dev-live-request-deadline.mjs";
import { configureDevOidcConnection } from "./dev-oidc-connection";
import type { OidcSession } from "./oidc-login";

const origin = window.location.origin;
const RATE = 48_000;
const FRAME_BYTES = FRAME_SAMPLES * 2;
const MAX_BATCH_FRAMES = 40;
const SEND_INTERVAL_MS = 200;
const REQUEST_TIMEOUT_MS = 10_000;

const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const field = (selector: string): HTMLElement => {
  const node = document.querySelector<HTMLElement>(selector);
  if (!node) throw new Error(`Missing page element: ${selector}`);
  return node;
};

let connection: { accessToken: () => string | Promise<string>; controller: AbortController; maxSessionFrames: number | null } | null = null;
let oidcSession: OidcSession | null = null;
const loginButton = byId<HTMLButtonElement>("oidc-login");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const connectionStatus = byId<HTMLParagraphElement>("connection-status");
const panel = byId<HTMLElement>("live-panel");
const liveForm = byId<HTMLFormElement>("live-form");
const startButton = byId<HTMLButtonElement>("live-start");
const stopButton = byId<HTMLButtonElement>("live-stop");
const abortButton = byId<HTMLButtonElement>("live-abort");
const statusLine = byId<HTMLParagraphElement>("live-status");
const failureBox = byId<HTMLDivElement>("live-failure");
const resultBox = byId<HTMLElement>("live-result");

const crcTable = (() => {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n += 1) {
    let c = n;
    for (let k = 0; k < 8; k += 1) c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c >>> 0;
  }
  return table;
})();
const crc32 = (bytes: Uint8Array): number => {
  let c = 0xffffffff;
  for (let i = 0; i < bytes.length; i += 1) c = crcTable[(c ^ bytes[i]!) & 0xff]! ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
};
const hex = (buffer: ArrayBuffer): string => [...new Uint8Array(buffer)].map((b) => b.toString(16).padStart(2, "0")).join("");
const sleep = (ms: number): Promise<void> => new Promise((resolve) => window.setTimeout(resolve, ms));

interface HostError { readonly status: number; readonly code: string; readonly message: string; }
class HostFailure extends Error {
  constructor(readonly info: HostError) { super(info.message); }
}

async function call(method: "GET" | "POST", path: string, body?: BodyInit, contentType?: string, extra?: Record<string, string>): Promise<{ status: number; json: any }> {
  const owner = connection;
  if (!owner) throw new HostFailure({ status: 0, code: "NOT_CONNECTED", message: "Sign in with the configured identity provider first." });
  return withLiveRequestDeadline(owner.controller.signal, REQUEST_TIMEOUT_MS, async (signal) => {
    const token = await owner.accessToken();
    signal.throwIfAborted();
    if (!token) throw new HostFailure({ status: 0, code: "NOT_CONNECTED", message: "The signed-in identity is no longer active." });
    const headers: Record<string, string> = { Authorization: `Bearer ${token}`, Accept: "application/json", ...extra };
    if (contentType) headers["Content-Type"] = contentType;
    const response = await fetch(`${origin}${path}`, {
      method, headers, body, credentials: "omit", redirect: "error", cache: "no-store", signal,
    });
    let json: any = null;
    try { json = await response.json(); } catch { signal.throwIfAborted(); }
    if (!response.ok) {
      throw new HostFailure({ status: response.status, code: json?.error?.code ?? "HTTP_ERROR", message: json?.error?.message ?? `The host answered ${response.status}.` });
    }
    return { status: response.status, json };
  });
}

interface Live {
  sessionId: string;
  consent: { artifactId: string; artifactVersionId: string; scope: string };
  leaseSeconds: number;
  maxSessionFrames: number;
  captureLimitReached: boolean;
  needsReadback: boolean;
  frames: Uint8Array[];
  pending: Int16Array;
  pendingFill: number;
  acked: number;
  offeredThrough: number;
  buffered: number;
  duplicates: number;
  networkErrors: number;
  leaseMillis: number;
  state: string;
  context: AudioContext | null;
  oscillator: OscillatorNode | null;
  timer: number | null;
  sending: boolean;
  ended: boolean;
  closing: boolean;
  endRequested: boolean;
  completedOutputIdentity: string | null;
}
let live: Live | null = null;

const text = (selector: string, value: string): void => { field(selector).textContent = value; };
const render = (): void => {
  if (!live) return;
  text("[data-session-id]", live.sessionId);
  text("[data-state]", live.state);
  text("[data-captured]", String(live.frames.length));
  text("[data-acked]", String(live.acked));
  text("[data-buffered]", String(live.buffered));
  text("[data-duplicates]", String(live.duplicates));
  text("[data-network-errors]", String(live.networkErrors));
  text("[data-lease]", String(live.leaseMillis));
};

const showFailure = (code: string, message: string): void => {
  failureBox.hidden = false;
  failureBox.setAttribute("data-failure-code", code);
  failureBox.textContent = `${code}: ${message}`;
};

const applySession = (current: Live, session: any): void => {
  if (session?.schema !== "media.dev.live-session.v1" || session.scope !== "DEV_ONLY"
    || typeof session.sessionId !== "string" || !/^ls-[a-f0-9]{24}$/u.test(session.sessionId)
    || session.sessionId !== current.sessionId
    || session.consent?.artifactId !== current.consent.artifactId
    || session.consent.artifactVersionId !== current.consent.artifactVersionId
    || session.consent.scope !== current.consent.scope
    || session.format?.sampleRate !== RATE || session.format.channels !== 1
    || session.format.samplesPerFrame !== FRAME_SAMPLES || session.format.startPtsSamples !== 0
    || session.format.leaseSeconds !== current.leaseSeconds
    || !Number.isSafeInteger(session.ackedThroughSequence)
    || session.ackedThroughSequence < current.acked || session.ackedThroughSequence > current.offeredThrough
    || session.nextExpectedSequence !== session.ackedThroughSequence + 1
    || session.framesStored !== session.nextExpectedSequence
    || session.bytesStored !== session.framesStored * FRAME_BYTES
    || !Number.isSafeInteger(session.leaseMillisRemaining) || session.leaseMillisRemaining < 0
    || session.leaseMillisRemaining > current.leaseSeconds * 1000
    || typeof session.leaseExpiresAt !== "string" || !Number.isFinite(Date.parse(session.leaseExpiresAt))) {
    throw new HostFailure({ status: 409, code: "SESSION_READBACK_MISMATCH", message: "The host response does not match this source, session or acknowledged stream." });
  }
  current.state = session.state;
  current.acked = session.ackedThroughSequence;
  current.buffered = Number(session.bufferedFrames);
  current.duplicates = Number(session.duplicateFrames);
  current.leaseMillis = session.leaseMillisRemaining;
  render();
};

function requireOpenSession(current: Live, session: any): void {
  applySession(current, session);
  if (current.state !== "OPEN" || current.leaseMillis === 0) {
    const code = current.state === "REVOKED" ? "SESSION_REVOKED"
      : current.state === "EXPIRED" || current.leaseMillis === 0 ? "SESSION_EXPIRED" : "SESSION_NOT_OPEN";
    throw new HostFailure({ status: 410, code, message: "The host has no open lease for this exact stream." });
  }
}

const terminal = async (error: HostFailure): Promise<void> => {
  if (!live) return;
  // A typed terminal outcome: stop capturing, say exactly what the host said, never claim a result.
  live.ended = true;
  live.state = /^SESSION_/u.test(error.info.code) ? error.info.code.replace("SESSION_", "") : error.info.code;
  stopCapture();
  render();
  showFailure(error.info.code, error.info.message);
  statusLine.textContent = error.info.code === "SESSION_READBACK_MISMATCH"
    ? "Streaming stopped because the host response could not be verified."
    : error.info.code === "CAPTURE_UNAVAILABLE" ? "Audio capture could not start."
      : `The host ended this session (${error.info.code}). Nothing was stored.`;
  startButton.disabled = false; stopButton.disabled = true; abortButton.disabled = true;
};

const stopCapture = (): void => {
  if (!live) return;
  if (live.timer !== null) { window.clearInterval(live.timer); live.timer = null; }
  try { live.oscillator?.stop(); } catch { /* already stopped */ }
  void live.context?.close().catch(() => undefined);
  live.oscillator = null; live.context = null;
};

const record = (sequence: number, payload: Uint8Array): Uint8Array => {
  const out = new Uint8Array(24 + payload.length);
  const view = new DataView(out.buffer);
  view.setBigUint64(0, BigInt(sequence));
  view.setBigUint64(8, BigInt(sequence) * BigInt(FRAME_SAMPLES));
  view.setUint32(16, payload.length);
  view.setUint32(20, crc32(payload));
  out.set(payload, 24);
  return out;
};

async function pump(): Promise<void> {
  const current = live;
  if (!current || current.sending || current.ended) return;
  current.sending = true;
  try {
    if (current.needsReadback) {
      const { json } = await call("GET", `/dev/v1/live-sessions/${encodeURIComponent(current.sessionId)}`);
      if (current.ended) return;
      requireOpenSession(current, json);
      current.needsReadback = false;
    }
    const from = current.acked + 1;
    const to = Math.min(current.frames.length, from + MAX_BATCH_FRAMES);
    if (to > from) {
      const parts: Uint8Array[] = [];
      for (let seq = from; seq < to; seq += 1) parts.push(record(seq, current.frames[seq]!));
      const body = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
      let offset = 0;
      for (const part of parts) { body.set(part, offset); offset += part.length; }
      // A lost response may still have committed this batch. Captured frames beyond it have never left this page.
      current.offeredThrough = Math.max(current.offeredThrough, to - 1);
      const { json } = await call("POST", `/dev/v1/live-sessions/${encodeURIComponent(current.sessionId)}/frames`, body, "application/octet-stream");
      if (current.ended) return;
      requireOpenSession(current, json?.session);
    } else {
      const { json } = await call("GET", `/dev/v1/live-sessions/${encodeURIComponent(current.sessionId)}`);
      if (current.ended) return;
      requireOpenSession(current, json);
    }
    statusLine.textContent = current.captureLimitReached
      ? `The host session size limit stopped capture at ${current.frames.length} frames. Select Stop and store to send this bounded prefix.`
      : `Streaming: ${current.frames.length} frames captured, ${current.acked + 1} acknowledged.`;
  } catch (error) {
    if (current.ended) return;
    if (error instanceof HostFailure && error.info.status === 0) { /* not connected */ }
    else if (error instanceof HostFailure && (error.info.status === 429 || error.info.status === 503)) {
      current.needsReadback = true;
      statusLine.textContent = `The host asked this page to slow down (${error.info.code}); retrying from the acknowledged frame.`;
    } else if (error instanceof HostFailure) {
      await terminal(error);
    } else {
      current.networkErrors += 1;
      current.needsReadback = true;
      statusLine.textContent = "The network dropped; checking the original session before sending more frames.";
    }
    render();
  } finally {
    current.sending = false;
  }
}

async function startCapture(): Promise<void> {
  const owner = connection;
  if (!owner || panel.hidden || startButton.disabled) return;
  failureBox.hidden = true; failureBox.textContent = ""; failureBox.removeAttribute("data-failure-code");
  resultBox.hidden = true;
  const consentId = byId<HTMLInputElement>("live-consent-id").value.trim();
  const consentVersion = byId<HTMLInputElement>("live-consent-version").value.trim();
  if (!consentId || !consentVersion) {
    showFailure("LIVE_REQUEST_INVALID", "A consent subject artifact id and version are required. Nothing was started.");
    byId<HTMLInputElement>(consentId ? "live-consent-version" : "live-consent-id").focus();
    return;
  }
  if (owner.maxSessionFrames === null) {
    showFailure("SESSION_LIMIT_UNAVAILABLE", "The host did not provide a valid session size limit. Nothing was started.");
    startButton.disabled = false;
    return;
  }
  const frequency = Number(byId<HTMLInputElement>("live-frequency").value);
  const lease = Number(byId<HTMLInputElement>("live-lease").value);
  const consent = { artifactId: consentId, artifactVersionId: consentVersion, scope: byId<HTMLSelectElement>("live-scope").value };
  startButton.disabled = true;
  statusLine.textContent = "Opening the session…";
  let created: any;
  try {
    ({ json: created } = await call("POST", "/dev/v1/live-sessions", JSON.stringify({
      requestId: `explorer-live-${crypto.randomUUID()}`,
      consent,
      format: { sampleRate: RATE, channels: 1, samplesPerFrame: FRAME_SAMPLES },
      startPtsSamples: 0, reorderWindowFrames: 16, leaseSeconds: lease,
    }), "application/json"));
  } catch (error) {
    if (connection !== owner) return;
    startButton.disabled = false;
    if (error instanceof HostFailure) { showFailure(error.info.code, error.info.message); statusLine.textContent = "The host did not open a session."; }
    else showFailure("TRANSPORT_ERROR", "The local Media host did not answer.");
    failureBox.focus();
    return;
  }
  if (connection !== owner) return;
  live = { sessionId: created?.sessionId, consent, leaseSeconds: lease, maxSessionFrames: owner.maxSessionFrames,
    captureLimitReached: false, needsReadback: false, frames: [], pending: new Int16Array(FRAME_SAMPLES), pendingFill: 0, acked: -1, offeredThrough: -1, buffered: 0, duplicates: 0,
    networkErrors: 0, leaseMillis: 0, state: "OPEN", context: null, oscillator: null, timer: null, sending: false, ended: false, closing: false, endRequested: false, completedOutputIdentity: null };
  const current = live;
  try {
    requireOpenSession(current, created);
  } catch (error) {
    if (error instanceof HostFailure) await terminal(error);
    return;
  }
  const context = new AudioContext({ sampleRate: RATE, latencyHint: "interactive" });
  current.context = context;
  try {
    await context.resume();
    if (live !== current) return;
    await context.audioWorklet.addModule(new URL("./dev-live-capture-worklet.js", import.meta.url).href);
  } catch {
    if (live === current) {
      await terminal(new HostFailure({ status: 0, code: "CAPTURE_UNAVAILABLE", message: "Audio capture could not start." }));
    }
    return;
  }
  if (live !== current) return;
  const oscillator = context.createOscillator();
  oscillator.type = "sine";
  oscillator.frequency.value = frequency;
  const gain = context.createGain();
  gain.gain.value = 0.5;
  const capture = new AudioWorkletNode(context, "live-capture", { numberOfInputs: 1, numberOfOutputs: 1 });
  const mute = context.createGain();
  mute.gain.value = 0;
  oscillator.connect(gain).connect(capture).connect(mute).connect(context.destination);
  capture.port.onmessage = (event: MessageEvent<Float32Array>): void => {
    if (current.ended || current.closing) return;
    const batch = appendCapturedSamples(current.pending, current.pendingFill, event.data,
      current.maxSessionFrames - current.frames.length);
    current.frames.push(...batch.frames);
    current.pendingFill = batch.pendingFill;
    if (batch.limitReached) {
      current.captureLimitReached = true;
      current.closing = true;
      stopCapture();
      statusLine.textContent = `The host session size limit stopped capture at ${current.frames.length} frames. Select Stop and store to send this bounded prefix.`;
    }
  };
  current.context = context; current.oscillator = oscillator;
  oscillator.start();
  current.timer = window.setInterval(() => { void pump(); }, SEND_INTERVAL_MS);
  stopButton.disabled = false; abortButton.disabled = false;
  statusLine.textContent = "Capturing a synthetic tone and streaming.";
}

async function stopAndStore(): Promise<void> {
  const current = live;
  const owner = connection;
  if (!owner || !current || current.ended) return;
  stopButton.disabled = true; abortButton.disabled = true;
  failureBox.hidden = true;
  const omittedTail = trailingSamplesOmittedMessage(current.pendingFill);
  current.closing = true;
  stopCapture();
  statusLine.textContent = `Sending remaining full frames; ${omittedTail}.`;
  const last = current.frames.length - 1;
  const deadline = Date.now() + 60_000;
  while (!current.ended && (current.needsReadback || current.acked < last) && Date.now() < deadline) { await pump(); await sleep(50); }
  if (current.ended) return;
  if (current.needsReadback || current.acked < last) {
    showFailure("STREAM_INCOMPLETE", "The host did not acknowledge every frame in time. Nothing was stored.");
    stopButton.disabled = false;
    return;
  }
  statusLine.textContent = "Ending the stream…";
  try {
    const sessionPath = `/dev/v1/live-sessions/${encodeURIComponent(current.sessionId)}`;
    let json;
    if (current.endRequested) {
      ({ json } = await call("GET", sessionPath));
      if (live !== current) return;
      applySession(current, json);
      if (current.state === "OPEN") requireOpenSession(current, json);
      else if ((current.state !== "FINALIZING" && current.state !== "COMPLETED") || json.finalSequence !== last) {
        throw new HostFailure({ status: 409, code: "SESSION_READBACK_MISMATCH", message: "The stored end does not match this capture." });
      }
    }
    if (current.state !== "COMPLETED") {
      current.endRequested = true;
      ({ json } = await call("POST", `${sessionPath}/eos`, JSON.stringify({ finalSequence: last }), "application/json"));
    }
    if (live !== current) return;
    applySession(current, json);
    if (current.state !== "COMPLETED" || json.finalSequence !== last) {
      showFailure("OUTCOME_UNKNOWN", "The host did not confirm a completed stream.");
      stopButton.disabled = false;
      return;
    }
    current.ended = true;
    const sent = new Uint8Array(current.frames.length * FRAME_BYTES);
    current.frames.forEach((frame, index) => sent.set(frame, index * FRAME_BYTES));
    const sentSha = hex(await crypto.subtle.digest("SHA-256", sent));
    if (live !== current) return;
    const wavRef = json.outputs?.wav;
    const indexRef = json.outputs?.ptsIndex;
    if (wavRef?.contentType !== "audio/wav" || !Number.isSafeInteger(wavRef.sizeBytes)
      || wavRef.sizeBytes < 44 + sent.length || indexRef?.contentType !== "application/json"
      || !Number.isSafeInteger(indexRef.sizeBytes) || indexRef.sizeBytes <= 0 || json.outputs.pcmSha256 !== sentSha
      || json.outputs.frameCount !== current.frames.length) {
      showFailure("STREAM_OUTPUT_MISMATCH", "The host's recorded output metadata does not match this capture.");
      startButton.disabled = false;
      return;
    }
    const outputIdentity = JSON.stringify([wavRef, indexRef].map((ref) => [
      ref.artifactId, ref.artifactVersionId, ref.sha256, ref.contentType, ref.sizeBytes,
    ]));
    if (current.completedOutputIdentity !== null && current.completedOutputIdentity !== outputIdentity) {
      showFailure("STREAM_OUTPUT_MISMATCH", "The completed session now refers to different output versions.");
      startButton.disabled = false;
      return;
    }
    current.completedOutputIdentity = outputIdentity;
    let wav: Uint8Array;
    let index;
    try {
      const outputReader = { readArtifactContent: createDevArtifactContentClient({
        origin, bearerToken: () => connection === owner ? owner.accessToken() : "",
      }) };
      const [audio, timestamps] = await Promise.all([
        readVerifiedContent(outputReader, wavRef, { maxBytes: sent.length + 4096 }),
        readVerifiedContent(outputReader, indexRef, { maxBytes: current.frames.length * 128 + 4096 }),
      ]);
      wav = audio.bytes;
      index = JSON.parse(new TextDecoder().decode(timestamps.bytes));
    } catch (error) {
      if (live !== current) return;
      const failure = describeContentFailure(error);
      if (failure.code === "TRANSPORT_ERROR") {
        current.ended = false;
        showFailure(failure.code, "Output verification was interrupted. Select Stop and store again to read the same completed session.");
        stopButton.disabled = false;
      } else {
        showFailure(failure.code, failure.text);
        startButton.disabled = false;
      }
      return;
    }
    if (live !== current) return;
    const wavHeader = new DataView(wav.buffer, wav.byteOffset, 44);
    const stored = wav.subarray(44, 44 + sent.length);
    const same = wavHeader.getUint32(36, true) === 0x61746164
      && wavHeader.getUint32(40, true) === sent.length
      && stored.every((value, offset) => value === sent[offset])
      && index?.schema === "media.dev.live-pts-index.v1" && index.scope === "DEV_ONLY"
      && index.sessionId === current.sessionId && index.pcmSha256 === sentSha && index.wavSha256 === wavRef.sha256
      && index.timebase?.numerator === 1 && index.timebase.denominator === RATE
      && index.frameCount === current.frames.length && index.startPtsSamples === 0
      && Array.isArray(index.frames) && index.frames.length === current.frames.length
      && current.frames.every((frame, sequence) => {
        const position = index.frames[sequence];
        return position?.sequence === sequence && position.ptsSamples === sequence * FRAME_SAMPLES
          && position.samples === FRAME_SAMPLES && position.crc32 === crc32(frame);
      });
    if (!same) {
      showFailure("STREAM_OUTPUT_MISMATCH", "The verified WAV or frame timing index does not match this capture.");
      startButton.disabled = false;
      return;
    }
    text("[data-wav-id]", wavRef.artifactId);
    text("[data-index-id]", indexRef.artifactId);
    text("[data-stored-frames]", String(json.outputs.frameCount));
    text("[data-host-sha]", json.outputs.pcmSha256);
    text("[data-sent-sha256]", sentSha);
    text("[data-verified]", `yes (${sent.length / 2} full-frame samples); ${omittedTail}`);
    resultBox.hidden = false;
    byId<HTMLElement>("live-result-heading").focus();
    statusLine.textContent = `Stored. The stored audio equals the complete frames sent; ${omittedTail}.`;
    startButton.disabled = false;
  } catch (error) {
    if (live !== current) return;
    if (error instanceof HostFailure && error.info.status !== 429 && error.info.status !== 503) await terminal(error);
    else {
      showFailure("OUTCOME_UNKNOWN", "Select Stop and store again to check the same session before retrying.");
      stopButton.disabled = false;
    }
  }
}

async function abort(): Promise<void> {
  const current = live;
  if (!current || current.ended) return;
  stopCapture();
  current.ended = true;
  try {
    const { json } = await call("POST", `/dev/v1/live-sessions/${encodeURIComponent(current.sessionId)}/abort`);
    if (live !== current) return;
    applySession(current, json);
    if (current.state !== "ABORTED") {
      showFailure("OUTCOME_UNKNOWN", "The host did not confirm the stream was discarded.");
    } else {
      statusLine.textContent = "Aborted. The received audio was discarded and nothing was stored.";
    }
  } catch (error) {
    if (live !== current) return;
    if (error instanceof HostFailure) showFailure(error.info.code, error.info.message);
  }
  startButton.disabled = false; stopButton.disabled = true; abortButton.disabled = true;
}

const resetLiveView = (): void => {
  panel.hidden = true;
  startButton.disabled = false; stopButton.disabled = true; abortButton.disabled = true;
  failureBox.hidden = true; failureBox.textContent = ""; failureBox.removeAttribute("data-failure-code");
  resultBox.hidden = true; statusLine.textContent = "Idle.";
  text("[data-session-id]", "none"); text("[data-state]", "none"); text("[data-lease]", "none");
  text("[data-acked]", "-1");
  for (const key of ["captured", "buffered", "duplicates", "network-errors"]) text(`[data-${key}]`, "0");
  byId<HTMLInputElement>("live-consent-id").value = "";
  byId<HTMLInputElement>("live-consent-version").value = "";
};

function disconnect(message: string): void {
  connection?.controller.abort();
  connection = null;
  oidcSession = null;
  if (live) live.ended = true;
  stopCapture();
  live = null;
  disconnectButton.disabled = true;
  resetLiveView();
  connectionStatus.textContent = message;
}

const auth = configureDevOidcConnection({
  loginButton,
  status: connectionStatus,
  onSession: async (session) => {
    oidcSession = session;
    const owner = { accessToken: () => auth.accessTokenFor(session), controller: new AbortController(), maxSessionFrames: null as number | null };
    connection = owner;
    disconnectButton.disabled = false;
    connectionStatus.textContent = "Validating DEV_ONLY identity…";
    try {
      const { json } = await call("GET", "/dev/v1/live-sessions/status");
      if (connection !== owner) return;
      if (json?.scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY status.");
      const maxSessionBytes = json?.limits?.maxSessionBytes;
      if (!Number.isSafeInteger(maxSessionBytes) || maxSessionBytes < FRAME_BYTES) {
        throw new TypeError("Host returned an invalid live-session size limit.");
      }
      owner.maxSessionFrames = Math.floor(maxSessionBytes / FRAME_BYTES);
      connectionStatus.textContent = `Connected to local DEV_ONLY host. Frames of ${json.limits.samplesPerFrame[0]}..${json.limits.samplesPerFrame[1]} samples, lease up to ${json.limits.leaseSeconds[1]} s.`;
      panel.hidden = false;
    } catch (error) {
      if (connection !== owner) return;
      connection = null; oidcSession = null; owner.controller.abort(); disconnectButton.disabled = true;
      throw error instanceof HostFailure && (error.info.status === 401 || error.info.status === 403)
        ? new Error("DEV_ONLY identity was denied.") : new Error("Unable to connect to the DEV_ONLY host.");
    }
  },
  onExpired: () => disconnect("Signed-in access token expired. The live capture was stopped; sign in again."),
});

disconnectButton.addEventListener("click", () => {
  auth.clear();
  disconnect("Disconnected. The in-memory OIDC session was cleared.");
  if (!loginButton.hidden) loginButton.focus();
});
liveForm.addEventListener("submit", (event) => { event.preventDefault(); void startCapture(); });
stopButton.addEventListener("click", () => { void stopAndStore(); });
abortButton.addEventListener("click", () => { void abort(); });
window.addEventListener("beforeunload", () => { auth.clear(); disconnect("Disconnected."); });
