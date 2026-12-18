/**
 * Host-wired CAMERA capture adapter. Browser/device access is injected through
 * explicit ports; this module never calls navigator.mediaDevices itself.
 * Fresh exact-source/purpose consent is checked before opening a device and
 * again around every asynchronous frame read. Device frames are detached,
 * bounded and timestamped on an injected epoch clock.
 */
import {
  MAX_CAPTURED_FRAME_BYTES,
  type CameraAudioSampleTime,
  type CameraPositiveRational,
  type CameraCaptureMetadata,
  type CameraClockMappingUncertainty,
  type CameraDiscontinuity,
  type CameraSignal,
  type CameraSourcePresentationTime,
  type CaptureAdapterEligibility,
  type CaptureRequest,
  type CapturedFrame,
  type CaptureSourceAdapter,
} from "./capture-adapters.js";
import { PositiveRationalSchema, SignedInt64DecimalSchema, VersionRefSchema } from "@audio-video/types/production";

export type CameraPermissionDisposition = "GRANTED" | "DENIED" | "REVOKED" | "UNKNOWN";

export interface CameraPermissionDecision {
  readonly disposition: CameraPermissionDisposition;
  readonly sourceIdentity: string;
  readonly purposeRef: string;
  readonly exactRightsScope: string;
  readonly sourceVersionRef: string;
  readonly allowedSignals?: readonly CameraSignal[];
  readonly selectedSignals?: readonly CameraSignal[];
  readonly syncPolicyRef?: string;
  readonly codecProfileRef?: string;
  readonly decisionRef: string;
  readonly checkedAtEpochMillis: number;
  readonly expiresAtEpochMillis: number;
}

/** Trusted policy/consent read port. It must return evidence from the owning authority. */
export interface CameraConsentPort {
  checkFresh(request: CaptureRequest, nowEpochMillis: number): Promise<CameraPermissionDecision>;
  /** Notify on revocation/expiry; return an idempotent listener removal function. */
  subscribe(request: CaptureRequest, onChange: (disposition: CameraPermissionDisposition) => void): () => void;
}

export interface CameraTrack {
  /** Synchronously revalidate the live host binding after a consent await. */
  assertCurrentSource?(): void;
  /** One encoded/raw frame; null means end of stream. Must observe abort when possible. */
  nextFrame(signal: AbortSignal): Promise<Uint8Array | CameraFrameRead | null>;
  /** Exact host-reported source, signal, codec and source-clock declaration. Missing is unavailable. */
  readonly sourceMetadata?: CameraTrackSourceMetadata | null;
  /** Stop every camera/media track owned by this source. */
  stopTracks(): Promise<void> | void;
}

export interface CameraTrackSourceMetadata {
  readonly sourceIdentity: string;
  readonly sourceVersionRef: string;
  readonly allowedSignals: readonly CameraSignal[];
  readonly selectedSignals: readonly CameraSignal[];
  readonly syncPolicyRef: string;
  readonly codecDisposition: "AVAILABLE" | "UNSUPPORTED" | "UNKNOWN";
  readonly codecProfileRef?: string;
  readonly codecId?: string;
  readonly mimeType?: string;
  readonly width?: number;
  readonly height?: number;
  readonly sourceClockRef?: string | null;
  readonly sourceStreamRef?: string | null;
  readonly sourceOriginRef?: string | null;
  readonly sourceTimeBase?: CameraPositiveRational | null;
}

export interface CameraFrameRead {
  readonly bytes: Uint8Array;
  /** Source presentation ticks supplied by the source; never derived from the host capture clock. */
  readonly presentationTicks?: string;
  readonly discontinuity?: CameraDiscontinuity;
  /** Source-provided audio sample clock for a synchronized multiplexed camera read. */
  readonly audioSample?: CameraAudioSampleObservation;
}

export interface CameraAudioSampleObservation {
  readonly sampleIndex: string;
  readonly sampleRate: CameraPositiveRational;
  readonly sourceStreamRef: string;
}

/** Host implementation may use getUserMedia or a native camera bridge. */
export interface CameraMediaDevicePort {
  open(request: CaptureRequest, signal: AbortSignal): Promise<CameraTrack>;
}

export type CameraHostPermissionDisposition = "GRANTED" | "DENIED" | "REVOKED" | "UNKNOWN";

/** Browser host permission is separate from Media consent and must be supplied explicitly. */
export interface CameraHostPermissionPort {
  check(request: CaptureRequest): Promise<CameraHostPermissionDisposition>;
  subscribe(request: CaptureRequest,
    onChange: (disposition: CameraHostPermissionDisposition) => void): () => void;
}

/** A browser device selection bound to the exact requested source. */
export interface BrowserCameraDevice {
  /** Recheck the selected device revision and its pinned presentation timeline. */
  assertCurrentSource?(): void;
  readonly sourceIdentity: string;
  readonly sourceVersionRef: string;
  readFrame(signal: AbortSignal): Promise<Uint8Array | null>;
  /** Read bytes and their original presentation timestamp as one observation. */
  readTimedFrame?(signal: AbortSignal): Promise<{ bytes: Uint8Array; presentationTicks: string } | null>;
  stop(): Promise<void> | void;
}

export interface BrowserCameraDevicePort {
  openExact(request: CaptureRequest, signal: AbortSignal): Promise<BrowserCameraDevice>;
}

/** Codec binding is explicit; encoded bytes and declarations come from this port. */
export interface BrowserCameraCodecBinding {
  readonly sourceMetadata: CameraTrackSourceMetadata;
  encode(frame: Uint8Array, signal: AbortSignal): Promise<CameraFrameRead>;
  close(): Promise<void> | void;
}

export interface BrowserCameraCodecPort {
  bind(request: CaptureRequest, device: BrowserCameraDevice,
    signal: AbortSignal): Promise<BrowserCameraCodecBinding>;
}

/**
 * Browser-host bridge for a device selector and encoder supplied by the host.
 * It does not call getUserMedia or activate a camera itself. Host permission is
 * checked before device open and observed until the returned track is stopped.
 */
export class BrowserCameraMediaDevicePort implements CameraMediaDevicePort {
  public constructor(private readonly permission: CameraHostPermissionPort,
    private readonly devices: BrowserCameraDevicePort,
    private readonly codecs: BrowserCameraCodecPort) {
    if (typeof permission?.check !== "function" || typeof permission?.subscribe !== "function"
      || typeof devices?.openExact !== "function" || typeof codecs?.bind !== "function") {
      throw new TypeError("explicit host permission, browser device and codec ports are required");
    }
  }

  public async open(request: CaptureRequest, signal: AbortSignal): Promise<CameraTrack> {
    let hostPermissionFailure: CameraCaptureError | null = null;
    const assertHostPermission = async (): Promise<void> => {
      if (hostPermissionFailure) throw hostPermissionFailure;
      if (signal.aborted) throw fail("SESSION_CLOSED", "camera host open was cancelled");
      let disposition: CameraHostPermissionDisposition;
      try {
        disposition = await this.permission.check(request);
      } catch {
        throw fail("PERMISSION_MISSING", "browser camera permission evidence is unavailable");
      }
      if (hostPermissionFailure) throw hostPermissionFailure;
      if (signal.aborted) throw fail("SESSION_CLOSED", "camera host open was cancelled");
      if (disposition === "UNKNOWN") throw fail("PERMISSION_UNKNOWN", "browser camera permission is unknown");
      if (disposition === "REVOKED") throw fail("CONSENT_REVOKED", "browser camera permission was revoked");
      if (disposition !== "GRANTED") throw fail("PERMISSION_DENIED", "browser camera permission does not authorize capture");
    };

    await assertHostPermission();
    let device: BrowserCameraDevice | null = null;
    let codec: BrowserCameraCodecBinding | null = null;
    let unsubscribe: (() => void) | null = null;
    let stopOpenedTrack: (() => Promise<void>) | null = null;
    let deviceStopPromise: Promise<void> | null = null;
    const stopDevice = (): Promise<void> => {
      if (deviceStopPromise !== null) return deviceStopPromise;
      const openedDevice = device;
      if (openedDevice === null) return Promise.resolve();
      deviceStopPromise = Promise.resolve().then(() => openedDevice.stop());
      return deviceStopPromise;
    };
    const hostController = new AbortController();
    const abortHost = () => hostController.abort();
    signal.addEventListener("abort", abortHost, { once: true });
    try {
      try {
        unsubscribe = this.permission.subscribe(request, (disposition) => {
          if (disposition !== "GRANTED") {
            hostPermissionFailure = disposition === "UNKNOWN"
              ? fail("PERMISSION_UNKNOWN", "browser camera permission became unknown")
              : disposition === "DENIED"
                ? fail("PERMISSION_DENIED", "browser camera permission was denied")
                : fail("CONSENT_REVOKED", "browser camera permission was revoked");
            hostController.abort();
            void stopOpenedTrack?.().catch(() => undefined);
          }
        });
        if (typeof unsubscribe !== "function") {
          unsubscribe = null;
          throw fail("PERMISSION_MISSING", "browser camera permission monitoring is unavailable");
        }
      } catch {
        // Without a live permission-state subscription we cannot safely keep a
        // camera open after the initial check. Sanitize host details and fail
        // before opening the device or binding an encoder.
        throw fail("PERMISSION_MISSING", "browser camera permission monitoring is unavailable");
      }
      await assertHostPermission();
      device = await this.devices.openExact(request, hostController.signal);
      // Permission may be revoked while an injected codec takes time to bind.
      // Publish device cleanup as soon as the source is open so revocation can
      // release the camera immediately, even before a CameraTrack is returned.
      stopOpenedTrack = stopDevice;
      if (hostPermissionFailure) throw hostPermissionFailure;
      if (!device || device.sourceIdentity !== request.sourceIdentity
        || device.sourceVersionRef !== request.sourceVersionRef) {
        throw fail("SOURCE_METADATA_UNAVAILABLE", "browser selected a different camera source revision");
      }
      if (hostController.signal.aborted) throw fail("CONSENT_REVOKED", "browser camera permission changed during device open");
      // Permissions API subscription setup is asynchronous in browsers. Recheck
      // after device startup so a permission change during that gap cannot reach
      // the encoder before the change listener is installed.
      await assertHostPermission();
      codec = await this.codecs.bind(request, device, hostController.signal);
      // Some host codec ports cannot cancel bind immediately; a permission
      // event during that await still prevents the track from escaping.
      if (hostPermissionFailure) throw hostPermissionFailure;
      await assertHostPermission();
      if (!codec || !codec.sourceMetadata) {
        throw fail("CODEC_UNAVAILABLE", "browser camera encoder binding is unavailable");
      }
      const boundDevice = device;
      const boundCodec = codec;
      let stopped = false;
      let stopPromise: Promise<void> | null = null;
      const stopTracks = (): Promise<void> => {
        if (stopPromise !== null) return stopPromise;
        stopped = true;
        // Preserve the first close outcome so repeated callers cannot turn a
        // failed host cleanup into an apparent successful close. Memoize
        // before any host cleanup operation can throw synchronously.
        stopPromise = Promise.resolve().then(async () => {
          let failed = false;
          try { hostController.abort(); } catch { failed = true; }
          try { signal.removeEventListener("abort", abortHost); } catch { failed = true; }
          try { unsubscribe?.(); } catch { failed = true; }
          unsubscribe = null;
          // A codec bridge can stall while closing. Release the physical
          // device independently so it cannot remain active during that wait.
          const cleanup = await Promise.allSettled([
            stopDevice(),
            Promise.resolve().then(() => boundCodec.close()),
          ]);
          if (cleanup.some((result) => result.status === "rejected")) failed = true;
          if (failed) throw new Error("camera stream cleanup failed");
        });
        return stopPromise;
      };
      stopOpenedTrack = stopTracks;
      return {
        sourceMetadata: boundCodec.sourceMetadata,
        assertCurrentSource() {
          if (hostPermissionFailure) throw hostPermissionFailure;
          if (stopped || hostController.signal.aborted) {
            throw fail("SESSION_CLOSED", "browser camera capture was cancelled");
          }
          try { boundDevice.assertCurrentSource?.(); } catch {
            throw fail("DEVICE_UNAVAILABLE", "browser camera source or timeline changed");
          }
        },
        async nextFrame(frameSignal) {
          if (hostPermissionFailure) throw hostPermissionFailure;
          if (stopped || hostController.signal.aborted || frameSignal.aborted) {
            throw fail("SESSION_CLOSED", "browser camera capture was cancelled");
          }
          await assertHostPermission();
          let raw: Uint8Array | null;
          let presentationTicks: string | undefined;
          try {
            if (boundDevice.readTimedFrame) {
              const observed = await awaitHostOrAbort(boundDevice.readTimedFrame(hostController.signal), hostController.signal);
              raw = observed?.bytes ?? null;
              presentationTicks = observed?.presentationTicks;
              if (observed && !SignedInt64DecimalSchema.safeParse(presentationTicks).success) {
                throw fail("PTS_INVALID", "browser camera source timestamp is invalid");
              }
            } else {
              raw = await awaitHostOrAbort(boundDevice.readFrame(hostController.signal), hostController.signal);
            }
          } catch (error) {
            if (frameSignal.aborted) throw fail("SESSION_CLOSED", "browser camera read was cancelled");
            if (hostPermissionFailure) throw hostPermissionFailure;
            if (hostController.signal.aborted) throw fail("CONSENT_REVOKED", "browser camera permission changed during frame read");
            throw error;
          }
          if (hostPermissionFailure) throw hostPermissionFailure;
          if (raw === null) return null;
          let detachedRaw: Uint8Array;
          try {
            detachedRaw = snapshotCameraBytes(raw, MAX_CAPTURED_FRAME_BYTES);
          } catch {
            // Enforce the host frame ceiling before codec work can duplicate or
            // expand an untrusted device buffer. The session applies its
            // configured (possibly tighter) bound to the encoded result too.
            throw fail("FRAME_INVALID", "browser camera frame is empty or exceeds its byte bound");
          }
          let encoded: CameraFrameRead;
          try {
            encoded = await awaitHostOrAbort(boundCodec.encode(detachedRaw, hostController.signal), hostController.signal);
          } catch (error) {
            if (frameSignal.aborted) throw fail("SESSION_CLOSED", "browser camera encoding was cancelled");
            if (hostPermissionFailure) throw hostPermissionFailure;
            if (hostController.signal.aborted) throw fail("CONSENT_REVOKED", "browser camera permission changed during frame encoding");
            throw error;
          }
          if (hostPermissionFailure) throw hostPermissionFailure;
          await assertHostPermission();
          if (stopped || hostController.signal.aborted || frameSignal.aborted) {
            throw fail("CONSENT_REVOKED", "browser camera permission changed during frame encoding");
          }
          if (presentationTicks === undefined) return encoded;
          if (encoded.presentationTicks !== undefined && encoded.presentationTicks !== presentationTicks) {
            throw fail("PTS_INVALID", "browser codec changed the observed frame timestamp");
          }
          return { ...encoded, presentationTicks };
        },
        stopTracks,
      };
    } catch (error) {
      try { signal.removeEventListener("abort", abortHost); } catch { /* continue cleanup */ }
      try { unsubscribe?.(); } catch { /* continue cleanup */ }
      unsubscribe = null;
      try { hostController.abort(); } catch { /* continue cleanup */ }
      await Promise.allSettled([
        Promise.resolve().then(() => codec?.close()),
        stopDevice(),
      ]);
      throw hostPermissionFailure ?? error;
    }
  }
}

export interface CameraFrameClockPort {
  nowEpochMillis(): number;
  /** Start a new unique PTS epoch for a newly opened source/device. */
  beginEpoch(request: CaptureRequest): string;
  /** Monotonic frame PTS within the supplied epoch, in nanoseconds. */
  readPtsNanos(epochRef: string): bigint | number;
}

export interface CameraCaptureAdapterOptions {
  /** Additional host admission gate for live sessions, including switches and each frame. */
  readonly eligibility?: CaptureAdapterEligibility;
  readonly mediaDevices: CameraMediaDevicePort;
  readonly consent: CameraConsentPort;
  readonly frameClock: CameraFrameClockPort;
  readonly maxConsentAgeMillis?: number;
  readonly maxFrameBytes?: number;
  readonly maxFrames?: number;
  readonly maxSessionMillis?: number;
}

const MAX_CONSENT_AGE_MILLIS = 60_000;
const DEFAULT_CONSENT_AGE_MILLIS = 5_000;
const MAX_FRAMES = 60_000;
const DEFAULT_FRAMES = 30_000;
const MAX_SESSION_MILLIS = 3_600_000;
const DEFAULT_SESSION_MILLIS = 300_000;
const MAX_CAMERA_SESSION_BYTES = MAX_CAPTURED_FRAME_BYTES;
const MAX_HOST_CAPTURE_PTS_NANOS = (1n << 63n) - 1n;
/** Internal memory-safety ceiling for active plus queued frame requests. */
const MAX_OUTSTANDING_CAMERA_FRAME_READS = 8;

export type CameraCaptureErrorCode =
  | "INVALID_REQUEST"
  | "PERMISSION_MISSING"
  | "PERMISSION_DENIED"
  | "PERMISSION_STALE"
  | "PERMISSION_UNKNOWN"
  | "PERMISSION_MISMATCH"
  | "CONSENT_REVOKED"
  | "DEVICE_UNAVAILABLE"
  | "SOURCE_METADATA_UNAVAILABLE"
  | "CODEC_UNSUPPORTED"
  | "CODEC_UNAVAILABLE"
  | "SIGNAL_UNSUPPORTED"
  | "FRAME_INVALID"
  | "FRAME_LIMIT"
  | "FRAME_QUEUE_LIMIT"
  | "PTS_INVALID"
  | "DEVICE_SWITCHED"
  | "SESSION_CLOSED";

export class CameraCaptureError extends Error {
  public constructor(public readonly code: CameraCaptureErrorCode, message: string) {
    super(message);
    this.name = "CameraCaptureError";
  }
}

export interface CameraCapturedFrame extends CapturedFrame {
  readonly sourceIdentity: string;
  readonly purposeRef: string;
  readonly exactRightsScope: string;
  readonly sourceVersionRef: string;
  readonly frameClockRef: string;
  readonly epochRef: string;
  /** Host monotonic capture-clock ticks; distinct from source presentation ticks below. */
  readonly ptsNanos: bigint;
  readonly sourcePresentationTime: CameraSourcePresentationTime;
  readonly audioSampleTime: CameraAudioSampleTime;
  readonly cameraMetadata: CameraCaptureMetadata;
}

function fail(code: CameraCaptureErrorCode, message: string): CameraCaptureError {
  return new CameraCaptureError(code, message);
}

const typedArrayByteLengthGetter = Object.getOwnPropertyDescriptor(
  Object.getPrototypeOf(Uint8Array.prototype), "byteLength",
)?.get;

/** Snapshot bytes using typed-array internals rather than provider-overridable properties/iteration. */
function snapshotCameraBytes(value: unknown, maximumBytes: number): Uint8Array {
  if (!(value instanceof Uint8Array) || typedArrayByteLengthGetter === undefined) {
    throw fail("FRAME_INVALID", "camera frame is not a supported byte array");
  }
  let byteLength: number;
  try {
    byteLength = typedArrayByteLengthGetter.call(value) as number;
  } catch {
    throw fail("FRAME_INVALID", "camera frame byte storage is unavailable");
  }
  if (!Number.isSafeInteger(byteLength) || byteLength < 1 || byteLength > maximumBytes) {
    throw fail("FRAME_INVALID", "camera frame is empty or exceeds its byte bound");
  }
  const snapshot = new Uint8Array(byteLength);
  try {
    // TypedArray#set reads provider indexed storage directly and does not
    // dispatch through an overridden byteLength property or Symbol.iterator.
    Uint8Array.prototype.set.call(snapshot, value);
  } catch {
    throw fail("FRAME_INVALID", "camera frame byte storage could not be copied");
  }
  return snapshot;
}

function snapshotRequest(request: CaptureRequest): CaptureRequest {
  if (!request || typeof request !== "object" || request.kind !== "CAMERA") {
    throw fail("INVALID_REQUEST", "camera request kind must be CAMERA");
  }
  const fields = [request.sourceIdentity, request.purposeRef, request.exactRightsScope,
    request.sourceVersionRef, request.secretsRef, request.frameClockRef];
  if (fields.some((field) => typeof field !== "string" || field.trim().length === 0
    || field !== field.trim() || field.length > 384)) {
    throw fail("INVALID_REQUEST", "camera request requires canonical source, purpose, rights, version, secret and clock refs");
  }
  return Object.freeze({ ...request });
}

function abortError(): CameraCaptureError {
  return fail("CONSENT_REVOKED", "camera consent changed during frame capture; frame discarded");
}

function awaitOrAbort<T>(operation: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(abortError());
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(abortError());
    signal.addEventListener("abort", onAbort, { once: true });
    operation.then(resolve, reject).finally(() => signal.removeEventListener("abort", onAbort));
  });
}

/** Stop waiting when a host permission change aborts an operation that ignores its signal. */
function awaitHostOrAbort<T>(operation: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(fail("SESSION_CLOSED", "browser camera operation was cancelled"));
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(fail("SESSION_CLOSED", "browser camera operation was cancelled"));
    signal.addEventListener("abort", onAbort, { once: true });
    operation.then(resolve, reject).finally(() => signal.removeEventListener("abort", onAbort));
  });
}

function toPts(value: bigint | number): bigint {
  if (typeof value === "bigint") {
    if (value < 0n || value > MAX_HOST_CAPTURE_PTS_NANOS) {
      throw fail("PTS_INVALID", "camera PTS must fit a non-negative signed int64");
    }
    return value;
  }
  if (!Number.isSafeInteger(value) || value < 0) {
    throw fail("PTS_INVALID", "camera PTS must be a non-negative safe integer or bigint");
  }
  return BigInt(value);
}

function versionRef(value: unknown, label: string): string {
  const parsed = VersionRefSchema.safeParse(value);
  if (!parsed.success) throw fail("SOURCE_METADATA_UNAVAILABLE", `camera ${label} reference is missing or malformed`);
  return parsed.data;
}

function nullableVersionRef(value: unknown): string | null {
  if (value === undefined || value === null || value === "") return null;
  return versionRef(value, "source clock identity");
}

function boundedText(value: unknown, maximum: number, label: string): string {
  if (typeof value !== "string" || value.trim().length === 0 || value !== value.trim()
    || value.length > maximum || /[\u0000-\u001f\u007f]/u.test(value)) {
    throw fail("SOURCE_METADATA_UNAVAILABLE", `camera ${label} is missing or malformed`);
  }
  return value;
}

function normalizedSignals(value: unknown): CameraSignal[] | null {
  if (!Array.isArray(value) || value.length < 1 || value.length > 2
    || value.some((signal) => signal !== "VIDEO" && signal !== "AUDIO")
    || new Set(value).size !== value.length) return null;
  return [...value].sort((left, right) => left.localeCompare(right)) as CameraSignal[];
}

function sameSignals(actual: readonly CameraSignal[] | undefined, expected: readonly CameraSignal[]): boolean {
  const normalized = normalizedSignals(actual);
  return normalized !== null && normalized.length === expected.length
    && normalized.every((signal, index) => signal === expected[index]);
}

export class CameraCaptureAdapter implements CaptureSourceAdapter {
  public readonly kind = "CAMERA" as const;
  private readonly options: CameraCaptureAdapterOptions;
  private readonly maxConsentAgeMillis: number;
  private readonly maxFrameBytes: number;
  private readonly maxFrames: number;
  private readonly maxSessionMillis: number;
  private activeSession: CameraCaptureSession | null = null;
  /** Ensure overlapping opens cannot both pass the prior-session close check. */
  private sessionOpenTail: Promise<void> = Promise.resolve();

  public constructor(options: CameraCaptureAdapterOptions) {
    if (!options || typeof options.mediaDevices?.open !== "function"
      || typeof options.consent?.checkFresh !== "function"
      || typeof options.consent?.subscribe !== "function"
      || typeof options.frameClock?.nowEpochMillis !== "function"
      || typeof options.frameClock?.beginEpoch !== "function"
      || typeof options.frameClock?.readPtsNanos !== "function") {
      throw new TypeError("media-device, consent and frame-clock ports are required");
    }
    const eligibility = options.eligibility;
    if (eligibility !== undefined && typeof eligibility?.check !== "function") {
      throw new TypeError("camera eligibility must expose an admission check");
    }
    this.options = Object.freeze({ ...options, eligibility: eligibility === undefined ? undefined
      : Object.freeze({ check: eligibility.check.bind(eligibility) }) });
    this.maxConsentAgeMillis = options.maxConsentAgeMillis ?? DEFAULT_CONSENT_AGE_MILLIS;
    if (!Number.isSafeInteger(this.maxConsentAgeMillis) || this.maxConsentAgeMillis < 1
      || this.maxConsentAgeMillis > MAX_CONSENT_AGE_MILLIS) {
      throw new TypeError(`maxConsentAgeMillis must be 1..${MAX_CONSENT_AGE_MILLIS}`);
    }
    this.maxFrameBytes = options.maxFrameBytes ?? MAX_CAPTURED_FRAME_BYTES;
    if (!Number.isSafeInteger(this.maxFrameBytes) || this.maxFrameBytes < 1
      || this.maxFrameBytes > MAX_CAPTURED_FRAME_BYTES) {
      throw new TypeError(`maxFrameBytes must be 1..${MAX_CAPTURED_FRAME_BYTES}`);
    }
    this.maxFrames = options.maxFrames ?? DEFAULT_FRAMES;
    if (!Number.isSafeInteger(this.maxFrames) || this.maxFrames < 1 || this.maxFrames > MAX_FRAMES) {
      throw new TypeError(`maxFrames must be 1..${MAX_FRAMES}`);
    }
    this.maxSessionMillis = options.maxSessionMillis ?? DEFAULT_SESSION_MILLIS;
    if (!Number.isSafeInteger(this.maxSessionMillis) || this.maxSessionMillis < 1
      || this.maxSessionMillis > MAX_SESSION_MILLIS) {
      throw new TypeError(`maxSessionMillis must be 1..${MAX_SESSION_MILLIS}`);
    }
  }

  /** Start a bounded live session after fresh exact permission is confirmed. */
  public async openSession(request: CaptureRequest): Promise<CameraCaptureSession> {
    const bound = snapshotRequest(request);
    const opening = this.sessionOpenTail.then(() => this.openSessionExclusive(bound));
    this.sessionOpenTail = opening.then(() => undefined, () => undefined);
    return opening;
  }

  private async openSessionExclusive(bound: CaptureRequest): Promise<CameraCaptureSession> {
    await this.activeSession?.close();
    const session = new CameraCaptureSession(this.options, bound, {
      maxConsentAgeMillis: this.maxConsentAgeMillis,
      maxFrameBytes: this.maxFrameBytes,
      maxFrames: this.maxFrames,
      maxSessionMillis: this.maxSessionMillis,
      onClose: (closed) => { if (this.activeSession === closed) this.activeSession = null; },
    });
    this.activeSession = session;
    try {
      await session.open();
    } catch (error) {
      if (this.activeSession === session) this.activeSession = null;
      throw error;
    }
    return session;
  }

  /** Adapt one live frame to the shared capture SPI; no frame bytes escape on denial/revoke. */
  public async capture(request: CaptureRequest): Promise<CameraCapturedFrame> {
    const session = await this.openSession(request);
    try {
      const frame = await session.nextFrame();
      await session.close();
      return Object.freeze({ ...frame, bytes: Uint8Array.from(frame.bytes) });
    } catch (error) {
      // Keep the capture/permission outcome primary while still attempting
      // teardown. A caller that explicitly closes the session can observe a
      // cached teardown failure afterward.
      try { await session.close(); } catch { /* preserve the capture failure */ }
      throw error;
    }
  }

  public async close(): Promise<void> {
    await this.activeSession?.close();
  }
}

export interface CameraCaptureSessionLimits {
  readonly maxConsentAgeMillis: number;
  readonly maxFrameBytes: number;
  readonly maxFrames: number;
  readonly maxSessionMillis: number;
  readonly onClose: (session: CameraCaptureSession) => void;
}

export class CameraCaptureSession {
  private request: CaptureRequest;
  private readonly options: CameraCaptureAdapterOptions;
  private readonly limits: CameraCaptureSessionLimits;
  private track: CameraTrack | null = null;
  private stopPromise: Promise<void> | null = null;
  private closePromise: Promise<void> | null = null;
  private controller: AbortController | null = null;
  private unsubscribe: (() => void) | null = null;
  private revoked = false;
  private permissionFailure: CameraCaptureError | null = null;
  private switching = false;
  private closed = false;
  private stopped = true;
  private epochRef = "";
  private lastPts: bigint | null = null;
  private lastSourcePts: bigint | null = null;
  private sourceMetadata: CameraCaptureMetadata | null = null;
  private frames = 0;
  private bytes = 0;
  private readonly startedAt: number;
  private lastObservedEpochMillis: number | null = null;
  private readonly seenEpochRefs = new Set<string>();
  /** Serialize reads so concurrent callers cannot overrun frame/byte/session bounds. */
  private frameReadTail: Promise<void> = Promise.resolve();
  private outstandingFrameReads = 0;
  /** Bind queued frame requests to the exact source active when each call arrived. */
  private sourceGeneration = 0;

  public constructor(options: CameraCaptureAdapterOptions, request: CaptureRequest,
    limits: CameraCaptureSessionLimits) {
    this.options = options;
    this.request = request;
    this.limits = limits;
    this.startedAt = this.readTrustedEpochMillis();
  }

  public async open(): Promise<void> {
    await this.replaceSource(this.request, false);
  }

  public nextFrame(): Promise<CameraCapturedFrame> {
    if (this.closed) return Promise.reject(fail("SESSION_CLOSED", "camera capture session is not active"));
    if (this.switching) {
      return Promise.reject(fail("DEVICE_SWITCHED", "camera frame request arrived during device switch"));
    }
    if (this.outstandingFrameReads >= MAX_OUTSTANDING_CAMERA_FRAME_READS) {
      return Promise.reject(fail("FRAME_QUEUE_LIMIT", "camera frame request queue reached its internal safety bound"));
    }
    this.outstandingFrameReads += 1;
    const requestedGeneration = this.sourceGeneration;
    const operation = this.frameReadTail.then(() => this.readNextFrame(requestedGeneration));
    this.frameReadTail = operation.then(() => {
      this.outstandingFrameReads -= 1;
    }, () => {
      this.outstandingFrameReads -= 1;
    });
    return operation;
  }

  private async readNextFrame(requestedGeneration: number): Promise<CameraCapturedFrame> {
    if (requestedGeneration !== this.sourceGeneration || this.switching) {
      throw fail("DEVICE_SWITCHED", "queued camera frame was discarded after its source changed");
    }
    if (this.closed) {
      throw fail("SESSION_CLOSED", "camera capture session is not active");
    }
    // A permission callback stops and clears the track immediately. Preserve its
    // typed denial/revocation outcome for later callers instead of misreporting the
    // absent track as an ordinary session close.
    if (this.permissionFailure) throw this.permissionFailure;
    if (this.revoked) throw abortError();
    if (this.track === null || this.controller === null) {
      throw fail("SESSION_CLOSED", "camera capture session is not active");
    }
    const track = this.track;
    const controller = this.controller;
    if (this.controller.signal.aborted) {
      throw this.switching
        ? fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch")
        : fail("SESSION_CLOSED", "camera session was stopped before the frame completed");
    }
    let nowEpochMillis: number;
    try {
      nowEpochMillis = this.readTrustedEpochMillis();
    } catch (error) {
      return this.closePreservingFailure(error);
    }
    if (this.frames >= this.limits.maxFrames
      || nowEpochMillis - this.startedAt >= this.limits.maxSessionMillis) {
      return this.closePreservingFailure(fail("FRAME_LIMIT", "camera session exceeded its bounded frame or duration limit"));
    }
    try {
      await this.assertFreshPermission(this.request);
    } catch (error) {
      if (this.revoked) {
        return this.closePreservingFailure(this.permissionFailure ?? abortError());
      }
      if (this.switching) {
        throw fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch");
      }
      return this.closePreservingFailure(error);
    }
    if (this.permissionFailure) throw this.permissionFailure;
    if (this.revoked) throw abortError();
    if (controller.signal.aborted || this.closed) {
      throw this.switching
        ? fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch")
        : fail("SESSION_CLOSED", "camera session stopped before frame completion");
    }
    let raw: Uint8Array | CameraFrameRead | null;
    try {
      raw = await awaitOrAbort(track.nextFrame(controller.signal), controller.signal);
    } catch (error) {
      if (this.revoked) {
        return this.closePreservingFailure(this.permissionFailure ?? abortError());
      }
      if (controller.signal.aborted && this.switching) {
        throw fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch");
      }
      if (controller.signal.aborted || this.closed) {
        throw fail("SESSION_CLOSED", "camera session stopped before frame completion");
      }
      if (error instanceof CameraCaptureError) {
        return this.closePreservingFailure(error);
      }
      return this.closePreservingFailure(fail("DEVICE_UNAVAILABLE", "camera frame read failed; provider details were omitted"));
    }
    if (this.permissionFailure) throw this.permissionFailure;
    if (this.revoked) throw abortError();
    if (controller.signal.aborted || this.closed) {
      throw this.switching
        ? fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch")
        : fail("SESSION_CLOSED", "camera session stopped before frame completion");
    }
    if (raw === null) {
      return this.closePreservingFailure(fail("DEVICE_UNAVAILABLE", "camera source ended before a frame was produced"));
    }
    const suppliedFrameRead = raw instanceof Uint8Array ? { bytes: raw } : raw;
    let frameBytes: Uint8Array;
    try {
      frameBytes = snapshotCameraBytes(suppliedFrameRead?.bytes, this.limits.maxFrameBytes);
    } catch {
      return this.closePreservingFailure(fail("FRAME_INVALID", "camera frame is empty or exceeds its byte bound"));
    }
    // Host ports may reuse mutable buffers and metadata while a fresh permission
    // read is pending. Detach the complete observation before that await so one
    // admitted frame cannot be relabeled or have its bytes replaced afterward.
    const frameRead: CameraFrameRead = {
      bytes: frameBytes,
      ...(suppliedFrameRead.presentationTicks === undefined
        ? {} : { presentationTicks: suppliedFrameRead.presentationTicks }),
      ...(suppliedFrameRead.discontinuity === undefined
        ? {} : { discontinuity: Object.freeze({ ...suppliedFrameRead.discontinuity }) }),
      ...(suppliedFrameRead.audioSample === undefined ? {} : {
        audioSample: Object.freeze({
          ...suppliedFrameRead.audioSample,
          sampleRate: Object.freeze({ ...suppliedFrameRead.audioSample.sampleRate }),
        }),
      }),
    };
    // Re-read exact permission after the await. A revoked/stale decision still
    // rejects before this detached frame can be returned to the caller.
    let frameDecision: CameraPermissionDecision;
    try {
      frameDecision = await this.assertFreshPermission(this.request);
    } catch (error) {
      if (this.revoked) {
        return this.closePreservingFailure(this.permissionFailure ?? abortError());
      }
      if (this.switching) {
        throw fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch");
      }
      return this.closePreservingFailure(error);
    }
    if (this.permissionFailure) throw this.permissionFailure;
    if (this.revoked) throw abortError();
    if (controller.signal.aborted || this.closed) {
      throw this.switching
        ? fail("DEVICE_SWITCHED", "in-flight camera frame was discarded during device switch")
        : fail("SESSION_CLOSED", "camera session stopped before frame completion");
    }
    let ptsNanos: bigint;
    try {
      ptsNanos = toPts(this.options.frameClock.readPtsNanos(this.epochRef));
    } catch (error) {
      return this.closePreservingFailure(error instanceof CameraCaptureError
        ? error : fail("PTS_INVALID", "camera frame clock returned an invalid timestamp"));
    }
    if (this.lastPts !== null && ptsNanos <= this.lastPts) {
      return this.closePreservingFailure(fail("PTS_INVALID", "camera PTS must strictly increase within each source epoch"));
    }
    if (this.bytes + frameRead.bytes.byteLength > MAX_CAMERA_SESSION_BYTES) {
      return this.closePreservingFailure(fail("FRAME_LIMIT", "camera session exceeded its aggregate byte budget"));
    }
    let sourcePresentationTime: CameraSourcePresentationTime;
    let audioSampleTime: CameraAudioSampleTime;
    try {
      sourcePresentationTime = this.sourcePresentationTime(frameRead);
      audioSampleTime = this.audioSampleTime(frameRead);
    } catch (error) {
      return this.closePreservingFailure(error);
    }
    let capturedAtEpochMillis: number;
    try {
      capturedAtEpochMillis = this.readTrustedEpochMillis();
    } catch (error) {
      return this.closePreservingFailure(error);
    }
    if (capturedAtEpochMillis - this.startedAt >= this.limits.maxSessionMillis) {
      return this.closePreservingFailure(fail("FRAME_LIMIT", "camera session exceeded its bounded frame or duration limit"));
    }
    // The host can lose the selected track or its presentation epoch while
    // Media consent is pending. No further await may separate this check from publication.
    try {
      track.assertCurrentSource?.();
    } catch (error) {
      return this.closePreservingFailure(error instanceof CameraCaptureError
        ? error : fail("DEVICE_UNAVAILABLE", "camera source binding unavailable"));
    }
    // frameRead.bytes was detached before the permission await and has no
    // provider-owned alias, so returning it preserves the exact bounded bytes.
    const detached = frameRead.bytes;
    this.lastPts = ptsNanos;
    this.frames += 1;
    this.bytes += detached.byteLength;
    const cameraMetadata = Object.freeze({
      ...this.sourceMetadata!,
      permissionDecisionRef: frameDecision.decisionRef,
      captureEpochRef: this.epochRef,
      captureClockRef: this.request.frameClockRef,
      hostCapturePtsNanos: ptsNanos.toString(),
    });
    return Object.freeze({
      sourceIdentity: this.request.sourceIdentity,
      purposeRef: this.request.purposeRef,
      exactRightsScope: this.request.exactRightsScope,
      sourceVersionRef: this.request.sourceVersionRef,
      frameClockRef: this.request.frameClockRef,
      epochRef: this.epochRef,
      ptsNanos,
      sourcePresentationTime,
      audioSampleTime,
      cameraMetadata,
      bytes: detached,
      capturedAtEpochMillis,
    });
  }

  /** Rebind to another exact source only after old camera tracks have stopped. */
  public async switchDevice(request: CaptureRequest): Promise<void> {
    if (this.closed) throw fail("SESSION_CLOSED", "camera capture session is closed");
    if (this.switching) throw fail("DEVICE_SWITCHED", "a camera device switch is already in progress");
    const nextRequest = snapshotRequest(request);
    if (nextRequest.sourceIdentity === this.request.sourceIdentity
      && nextRequest.sourceVersionRef === this.request.sourceVersionRef) {
      throw fail("INVALID_REQUEST", "device switch must select a different exact source revision");
    }
    // A switch changes the source epoch, while the session's resource budget
    // remains shared across every device selected during this session.
    try { this.assertSessionBudget(); }
    catch (error) { return this.closePreservingFailure(error); }
    this.switching = true;
    // Invalidate both the active read and reads queued behind it. The latter
    // could otherwise resume against the replacement track after this switch
    // opens it successfully.
    this.sourceGeneration += 1;
    try {
      await this.stopCurrentSource();
      if (this.closed) {
        throw fail("SESSION_CLOSED", "camera capture session closed during device switch");
      }
      this.request = nextRequest;
      this.revoked = false;
      this.permissionFailure = null;
      this.lastPts = null;
      this.lastSourcePts = null;
      this.sourceMetadata = null;
      await this.replaceSource(nextRequest, true);
    } catch (error) {
      if (error instanceof CameraCaptureError && (error.code === "FRAME_LIMIT" || error.code === "PERMISSION_STALE")) {
        return this.closePreservingFailure(error);
      }
      throw error;
    } finally {
      this.switching = false;
    }
  }

  public async close(): Promise<void> {
    if (this.closePromise !== null) return this.closePromise;
    this.closed = true;
    this.closePromise = Promise.resolve()
      .then(() => this.stopCurrentSource())
      .finally(() => this.limits.onClose(this));
    return this.closePromise;
  }

  /** Close during a failing operation without masking its typed primary outcome. */
  private async closePreservingFailure<T>(error: T): Promise<never> {
    try { await this.close(); } catch { /* retain the original operation failure */ }
    throw error;
  }

  private async replaceSource(request: CaptureRequest, switching: boolean): Promise<void> {
    const controller = new AbortController();
    this.controller = controller;
    this.revoked = false;
    this.permissionFailure = null;
    try {
      await this.checkPermission(request, controller.signal);
      try {
        const unsubscribe = this.options.consent.subscribe(request, (disposition) => {
          // Unsubscription cannot retract a notification already queued by an
          // authority. Ignore callbacks from a prior source generation so a
          // delayed old-device revocation cannot abort/stop the replacement.
          if (this.controller !== controller || this.closed) return;
          if (disposition !== "GRANTED") {
            this.revoked = true;
            this.permissionFailure = disposition === "DENIED"
              ? fail("PERMISSION_DENIED", "current camera permission was denied")
              : disposition === "UNKNOWN"
                ? fail("PERMISSION_UNKNOWN", "current camera permission became unknown")
                : abortError();
            controller.abort();
            void this.stopCurrentTrack().catch(() => undefined);
          }
        });
        if (typeof unsubscribe !== "function") {
          throw fail("PERMISSION_MISSING", "camera permission monitoring is unavailable");
        }
        this.unsubscribe = unsubscribe;
      } catch (error) {
        if (error instanceof CameraCaptureError) throw error;
        throw fail("PERMISSION_MISSING", "camera permission monitoring is unavailable");
      }
      // The check is repeated after listener installation and immediately
      // before media-device open to close the authorization/start race.
      await this.assertFreshPermission(request);
      if (this.permissionFailure) throw this.permissionFailure;
      if (this.revoked || controller.signal.aborted) throw abortError();
      this.assertSessionBudget();
      const opening = this.options.mediaDevices.open(request, controller.signal);
      // A host may resolve open late despite an abort. If that happens after
      // revocation/switch, release the returned device tracks immediately.
      void opening.then((lateTrack) => {
        if (controller.signal.aborted && lateTrack
          && typeof lateTrack.stopTracks === "function") {
          return Promise.resolve().then(() => lateTrack.stopTracks()).catch(() => undefined);
        }
        return undefined;
      }, () => undefined);
      const track = await awaitOrAbort(opening, controller.signal);
      if (!track || typeof track.nextFrame !== "function" || typeof track.stopTracks !== "function") {
        throw fail("DEVICE_UNAVAILABLE", "camera host returned an invalid track port");
      }
      this.track = track;
      this.stopPromise = null;
      this.stopped = false;
      this.sourceMetadata = this.validateSourceMetadata(request, track.sourceMetadata);
      if (this.revoked || controller.signal.aborted) {
        try { await this.stopCurrentTrack(); } catch { /* preserve permission/cancellation outcome */ }
        throw this.permissionFailure ?? abortError();
      }
      const sourcePermission = await this.assertFreshPermission(request);
      this.assertSessionBudget();
      track.assertCurrentSource?.();
      this.sourceMetadata = Object.freeze({ ...this.sourceMetadata, permissionDecisionRef: sourcePermission.decisionRef });
      this.epochRef = this.options.frameClock.beginEpoch(request);
      if (typeof this.epochRef !== "string" || this.epochRef.trim().length === 0) {
        try { await this.stopCurrentSource(); } catch { /* preserve the invalid-clock outcome */ }
        throw fail("PTS_INVALID", "frame clock did not create a source epoch");
      }
      if (this.seenEpochRefs.has(this.epochRef)) {
        try { await this.stopCurrentSource(); } catch { /* preserve the invalid-clock outcome */ }
        throw fail("PTS_INVALID", "frame clock reused a source epoch");
      }
      this.seenEpochRefs.add(this.epochRef);
    } catch (error) {
      try { await this.stopCurrentSource(); } catch { /* retain the primary open/permission failure */ }
      if (this.permissionFailure) throw this.permissionFailure;
      if (this.revoked) throw abortError();
      if (this.switching && !switching) throw fail("DEVICE_SWITCHED", "camera device open was cancelled during device switch");
      if (this.closed) throw fail("SESSION_CLOSED", "camera session was closed while opening the device");
      if (error instanceof CameraCaptureError) throw error;
      throw fail("DEVICE_UNAVAILABLE", switching
        ? "camera device switch could not open the newly authorized source"
        : "camera device could not be opened after fresh permission");
    }
  }

  private async checkPermission(request: CaptureRequest,
    signal?: AbortSignal): Promise<CameraPermissionDecision> {
    const now = this.readTrustedEpochMillis();
    let decision: CameraPermissionDecision;
    try {
      const pending = this.options.consent.checkFresh(request, now);
      const observed = signal === undefined ? await pending : await awaitOrAbort(pending, signal);
      // Never let the host relabel a checked decision while the frame is being finalized.
      decision = Object.freeze({ ...observed,
        ...(observed.allowedSignals && { allowedSignals: Object.freeze([...observed.allowedSignals]) }),
        ...(observed.selectedSignals && { selectedSignals: Object.freeze([...observed.selectedSignals]) }),
      });
    } catch (error) {
      if (error instanceof CameraCaptureError) throw error;
      throw fail("PERMISSION_MISSING", "fresh camera permission evidence is unavailable");
    }
    // The authority may have observed the request after the initiating clock tick.
    this.validateDecision(request, decision, this.readTrustedEpochMillis());
    return decision;
  }

  private async assertFreshPermission(request: CaptureRequest): Promise<CameraPermissionDecision> {
    const decision = await this.checkPermission(request, this.controller?.signal);
    const now = this.readTrustedEpochMillis();
    this.validateDecision(request, decision, now);
    if (this.permissionFailure) throw this.permissionFailure;
    if (this.revoked || decision.disposition === "REVOKED") throw abortError();
    if (decision.disposition === "UNKNOWN") {
      throw fail("PERMISSION_UNKNOWN", "current camera permission is unknown");
    }
    if (decision.disposition !== "GRANTED") {
      throw fail("PERMISSION_DENIED", "current camera permission does not authorize capture");
    }
    const eligibility = this.options.eligibility;
    if (eligibility !== undefined) {
      let admission;
      try { admission = eligibility.check(request); }
      catch { throw fail("PERMISSION_UNKNOWN", "camera source admission unavailable"); }
      if (admission !== "ADMITTED") {
        throw fail(admission === "NOT_ADMITTED" ? "PERMISSION_DENIED" : "PERMISSION_UNKNOWN",
          "camera source is not admitted");
      }
    }
    return decision;
  }

  private readTrustedEpochMillis(): number {
    let now: number;
    try {
      now = this.options.frameClock.nowEpochMillis();
    } catch {
      throw fail("PERMISSION_STALE", "trusted camera clock is unavailable");
    }
    if (!Number.isSafeInteger(now) || now < 0
      || (this.lastObservedEpochMillis !== null && now < this.lastObservedEpochMillis)) {
      throw fail("PERMISSION_STALE", "trusted camera clock is invalid or moved backwards");
    }
    this.lastObservedEpochMillis = now;
    return now;
  }

  private assertSessionBudget(): void {
    const now = this.readTrustedEpochMillis();
    if (this.frames >= this.limits.maxFrames || this.bytes >= MAX_CAMERA_SESSION_BYTES
      || now - this.startedAt >= this.limits.maxSessionMillis) {
      throw fail("FRAME_LIMIT", "camera session exceeded its bounded frame or duration limit");
    }
  }

  private validateSourceMetadata(request: CaptureRequest,
    metadata: CameraTrackSourceMetadata | null | undefined): CameraCaptureMetadata {
    if (!metadata || typeof metadata !== "object") {
      throw fail("SOURCE_METADATA_UNAVAILABLE", "camera host did not provide exact source and codec metadata");
    }
    if (metadata.sourceIdentity !== request.sourceIdentity || metadata.sourceVersionRef !== request.sourceVersionRef) {
      throw fail("SOURCE_METADATA_UNAVAILABLE", "camera host returned metadata for another source revision");
    }
    if (metadata.codecDisposition === "UNSUPPORTED") {
      throw fail("CODEC_UNSUPPORTED", "selected camera codec profile is unsupported");
    }
    if (metadata.codecDisposition !== "AVAILABLE") {
      throw fail("CODEC_UNAVAILABLE", "camera codec availability is unknown");
    }
    const allowedSignals = normalizedSignals(metadata.allowedSignals);
    const selectedSignals = normalizedSignals(metadata.selectedSignals);
    if (!allowedSignals || !selectedSignals || selectedSignals.length === 0
      || !selectedSignals.includes("VIDEO") || selectedSignals.some((signal) => !allowedSignals.includes(signal))) {
      throw fail("SIGNAL_UNSUPPORTED", "camera source did not declare a supported selected signal subset");
    }
    const codecProfileRef = versionRef(metadata.codecProfileRef, "codec profile");
    const syncPolicyRef = versionRef(metadata.syncPolicyRef, "sync policy");
    const codecId = versionRef(metadata.codecId, "codec identity");
    const mimeType = boundedText(metadata.mimeType, 128, "codec MIME type");
    const width = metadata.width;
    const height = metadata.height;
    if (typeof width !== "number" || !Number.isSafeInteger(width) || width < 1 || width > 16_384
      || typeof height !== "number" || !Number.isSafeInteger(height) || height < 1 || height > 16_384) {
      throw fail("SOURCE_METADATA_UNAVAILABLE", "camera host did not declare bounded encoded dimensions");
    }
    const sourceClockRef = nullableVersionRef(metadata.sourceClockRef);
    const sourceStreamRef = nullableVersionRef(metadata.sourceStreamRef);
    const sourceOriginRef = nullableVersionRef(metadata.sourceOriginRef);
    let sourceTimeBase: CameraPositiveRational | null = null;
    if (metadata.sourceTimeBase !== undefined && metadata.sourceTimeBase !== null) {
      const parsed = PositiveRationalSchema.safeParse(metadata.sourceTimeBase);
      if (!parsed.success) throw fail("SOURCE_METADATA_UNAVAILABLE", "camera source time base is malformed");
      sourceTimeBase = parsed.data;
    }
    const clockMappings: readonly CameraClockMappingUncertainty[] = Object.freeze([
      "AUDIO_SAMPLE", "STORY", "SIMULATION", "WALL_CLOCK",
    ].map((destinationDomain) => Object.freeze({
      sourceDomain: "SOURCE_VIDEO_PRESENTATION" as const,
      destinationDomain: destinationDomain as CameraClockMappingUncertainty["destinationDomain"],
      disposition: "UNKNOWN" as const,
      reason: "NO_QUALIFIED_CLOCK_ALIGNMENT" as const,
    })));
    return Object.freeze({
      captureEpochRef: "",
      captureClockRef: request.frameClockRef,
      hostCapturePtsNanos: "",
      sourceIdentity: metadata.sourceIdentity,
      sourceVersionRef: metadata.sourceVersionRef,
      permissionDecisionRef: "pending-source-permission-readback",
      allowedSignals: Object.freeze(allowedSignals),
      selectedSignals: Object.freeze(selectedSignals),
      syncPolicyRef,
      codecDisposition: "AVAILABLE" as const,
      codecProfileRef,
      codecId,
      mimeType,
      width,
      height,
      sourceClockRef,
      sourceStreamRef,
      sourceOriginRef,
      sourceTimeBase,
      clockMappings,
    });
  }

  private sourcePresentationTime(frameRead: CameraFrameRead): CameraSourcePresentationTime {
    const metadata = this.sourceMetadata;
    // Missing source clock metadata makes a valid timestamp unusable, but it
    // must not disguise a malformed timestamp that the host did supply.
    if (frameRead.presentationTicks !== undefined
      && !SignedInt64DecimalSchema.safeParse(frameRead.presentationTicks).success) {
      throw fail("PTS_INVALID", "camera source PTS must be a canonical signed int64 decimal");
    }
    if (metadata === null) {
      return { disposition: "UNKNOWN", reason: "SOURCE_CLOCK_IDENTITY_NOT_SUPPLIED" };
    }
    if (frameRead.presentationTicks === undefined) {
      return { disposition: "UNKNOWN", reason: "SOURCE_PTS_NOT_SUPPLIED" };
    }
    if (metadata.sourceTimeBase === null) {
      return { disposition: "UNKNOWN", reason: "SOURCE_TIMEBASE_NOT_SUPPLIED" };
    }
    if (metadata.sourceClockRef === null || metadata.sourceStreamRef === null || metadata.sourceOriginRef === null) {
      return { disposition: "UNKNOWN", reason: "SOURCE_CLOCK_IDENTITY_NOT_SUPPLIED" };
    }
    const pts = BigInt(frameRead.presentationTicks);
    const declaredDiscontinuity = frameRead.discontinuity;
    let discontinuity: CameraDiscontinuity;
    if (declaredDiscontinuity === undefined || declaredDiscontinuity.disposition === "UNKNOWN") {
      discontinuity = { disposition: "UNKNOWN", reason: "SOURCE_DISCONTINUITY_NOT_REPORTED" };
    } else if (declaredDiscontinuity.disposition === "NONE") {
      discontinuity = { disposition: "NONE" };
    } else if (declaredDiscontinuity.disposition === "GAP" || declaredDiscontinuity.disposition === "RESET") {
      discontinuity = {
        disposition: declaredDiscontinuity.disposition,
        evidenceRef: versionRef(declaredDiscontinuity.evidenceRef, "discontinuity evidence"),
      };
    } else {
      throw fail("PTS_INVALID", "camera source discontinuity status is unsupported");
    }
    if (this.lastSourcePts !== null && pts <= this.lastSourcePts && discontinuity.disposition !== "RESET") {
      throw fail("PTS_INVALID", "source presentation PTS must strictly increase within the exact source epoch");
    }
    this.lastSourcePts = pts;
    return Object.freeze({
      disposition: "KNOWN",
      sourceClockRef: metadata.sourceClockRef,
      sourceStreamRef: metadata.sourceStreamRef,
      sourceOriginRef: metadata.sourceOriginRef,
      presentationTicks: frameRead.presentationTicks,
      timeBase: metadata.sourceTimeBase,
      discontinuity: Object.freeze({ ...discontinuity }),
    });
  }

  private audioSampleTime(frameRead: CameraFrameRead): CameraAudioSampleTime {
    const metadata = this.sourceMetadata;
    if (metadata === null || !metadata.selectedSignals.includes("AUDIO")) {
      return { disposition: "NOT_SELECTED" };
    }
    const observation = frameRead.audioSample;
    if (observation === undefined) {
      return { disposition: "UNKNOWN", reason: "AUDIO_SAMPLE_CLOCK_NOT_SUPPLIED" };
    }
    if (!SignedInt64DecimalSchema.safeParse(observation.sampleIndex).success
      || BigInt(observation.sampleIndex) < 0n
      || !PositiveRationalSchema.safeParse(observation.sampleRate).success) {
      throw fail("PTS_INVALID", "camera audio sample index or rate is malformed");
    }
    const sourceStreamRef = versionRef(observation.sourceStreamRef, "audio source stream");
    if (!metadata.allowedSignals.includes("AUDIO")) {
      throw fail("SIGNAL_UNSUPPORTED", "camera returned audio samples outside the allowed signal set");
    }
    return Object.freeze({
      disposition: "KNOWN",
      sampleIndex: observation.sampleIndex,
      sampleRate: observation.sampleRate,
      sourceStreamRef,
    });
  }

  private validateDecision(request: CaptureRequest, decision: CameraPermissionDecision, now: number): void {
    if (!decision || typeof decision !== "object" || typeof decision.decisionRef !== "string"
      || decision.decisionRef.trim().length === 0) {
      throw fail("PERMISSION_MISSING", "camera permission response lacks a typed decision reference");
    }
    if (decision.sourceIdentity !== request.sourceIdentity || decision.purposeRef !== request.purposeRef
      || decision.exactRightsScope !== request.exactRightsScope
      || decision.sourceVersionRef !== request.sourceVersionRef) {
      throw fail("PERMISSION_MISMATCH", "camera permission does not bind the exact source and purpose");
    }
    if (this.sourceMetadata !== null
      && (!sameSignals(decision.allowedSignals, this.sourceMetadata.allowedSignals)
        || !sameSignals(decision.selectedSignals, this.sourceMetadata.selectedSignals)
        || decision.syncPolicyRef !== this.sourceMetadata.syncPolicyRef
        || decision.codecProfileRef !== this.sourceMetadata.codecProfileRef)) {
      throw fail("PERMISSION_MISMATCH", "camera permission does not bind the selected signals, sync policy and codec profile");
    }
    if (!Number.isSafeInteger(decision.checkedAtEpochMillis)
      || !Number.isSafeInteger(decision.expiresAtEpochMillis)
      || decision.checkedAtEpochMillis > now
      || now - decision.checkedAtEpochMillis > this.limits.maxConsentAgeMillis
      || decision.expiresAtEpochMillis <= now) {
      throw fail("PERMISSION_STALE", "camera permission decision is stale or expired");
    }
    if (decision.disposition !== "GRANTED" && decision.disposition !== "DENIED"
      && decision.disposition !== "REVOKED" && decision.disposition !== "UNKNOWN") {
      throw fail("PERMISSION_MISSING", "camera permission returned an unsupported disposition");
    }
  }

  private async stopCurrentSource(): Promise<void> {
    let cleanupFailed = false;
    try { this.unsubscribe?.(); } catch { cleanupFailed = true; }
    this.unsubscribe = null;
    try { this.controller?.abort(); } catch { cleanupFailed = true; }
    try { await this.stopCurrentTrack(); } catch {
      cleanupFailed = true;
    } finally {
      this.controller = null;
      this.sourceMetadata = null;
    }
    if (cleanupFailed) throw new Error("camera session cleanup failed");
  }

  private async stopCurrentTrack(): Promise<void> {
    const track = this.track;
    if (track !== null && !this.stopped) {
      this.stopped = true;
      this.track = null;
      this.stopPromise = Promise.resolve().then(() => track.stopTracks());
    }
    if (this.stopPromise !== null) await this.stopPromise;
  }
}
