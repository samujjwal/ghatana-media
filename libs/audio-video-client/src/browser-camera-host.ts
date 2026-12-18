/** Concrete browser camera host backed by Permissions, getUserMedia and canvas JPEG encoding. */
import {
  CameraCaptureAdapter,
  BrowserCameraMediaDevicePort,
  type BrowserCameraCodecBinding,
  type BrowserCameraCodecPort,
  type CameraConsentPort,
  type CameraFrameClockPort,
  type BrowserCameraDevice,
  type BrowserCameraDevicePort,
  type CameraHostPermissionDisposition,
  type CameraHostPermissionPort,
  type CameraTrackSourceMetadata,
} from "./camera-capture-adapter.js";
import type { CaptureAdapterEligibility, CaptureRequest } from "./capture-adapters.js";

/** Host-retained authority for the exact browser media timeline and its origin. */
export interface BrowserCameraPresentationClock {
  readonly sourceClockRef: string;
  readonly sourceStreamRef: string;
  readonly sourceOriginRef: string;
}

export interface BrowserCameraHostOptions {
  /** When configured, capture requires a current binding for the selected device revision.
   * The host explicitly admits browser mediaTime in microseconds, independently of wall time. */
  presentationClock?(request: CaptureRequest): BrowserCameraPresentationClock | undefined;
  /** Resolve host-owned source revisions; the browser itself does not expose device versions. */
  sourceVersionRef(deviceId: string): string | undefined;
  readonly maxFrameBytes?: number;
  readonly frameTimeoutMillis?: number;
  readonly maxPixels?: number;
  readonly maxWidth?: number;
  readonly maxHeight?: number;
  /** Injectable browser surface for deterministic host tests. */
  readonly browser?: {
    readonly mediaDevices?: Pick<MediaDevices, "getUserMedia">;
    readonly permissions?: Pick<Permissions, "query">;
    readonly document?: Pick<Document, "createElement">;
  };
}

/** Options for the supported browser-to-capture-client wiring. */
export interface BrowserCameraCaptureAdapterOptions extends BrowserCameraHostOptions {
  /** Recheck host capture eligibility before opening or switching and around each read. */
  readonly eligibility?: CaptureAdapterEligibility;
  /** Trusted Media consent authority; browser permission does not replace it. */
  readonly consent: CameraConsentPort;
  /** Host epoch clock; browser JPEG frames do not declare a qualified source clock. */
  readonly frameClock: CameraFrameClockPort;
  readonly maxConsentAgeMillis?: number;
  readonly maxFrames?: number;
  readonly maxSessionMillis?: number;
}

export type BrowserCameraIndicatorDevice = "camera" | "microphone";

/** Detached host observation shaped for the read-only MediaCaptureIndicator props. */
export type BrowserCameraIndicatorTrackObservation =
  | {
    readonly status: "observed";
    readonly selectedTrack: { readonly kind: "audio" | "video"; readonly readyState: "live" | "ended" } | null;
    readonly streamClosed?: boolean;
  }
  | { readonly status: "unknown" };

export interface BrowserCameraIndicatorObservation {
  readonly device: BrowserCameraIndicatorDevice;
  readonly permission: CameraHostPermissionDisposition;
  readonly trackObservation: BrowserCameraIndicatorTrackObservation;
}

/** Read-only browser host observation. Reading it never requests permission or opens a device. */
export interface BrowserCameraIndicatorReadbackPort {
  readIndicator(device: BrowserCameraIndicatorDevice): Promise<BrowserCameraIndicatorObservation>;
}

export interface BrowserCameraCaptureHost {
  readonly adapter: CameraCaptureAdapter;
  readonly indicator: BrowserCameraIndicatorReadbackPort;
}

interface SizedBrowserCameraDevice extends BrowserCameraDevice {
  readonly width?: number;
  readonly height?: number;
  readonly presentationClock?: BrowserCameraPresentationClock;
}

/** Snapshot pixels in the callback that reports the presented frame, before any asynchronous encoding. */
function drawPresentedFrame(video: HTMLVideoElement, draw: () => void, signal: AbortSignal,
  timeoutMillis: number): Promise<string> {
  return new Promise((resolve, reject) => {
    let callback: number | undefined;
    let settled = false;
    const cleanup = () => {
      settled = true;
      clearTimeout(timer);
      signal.removeEventListener("abort", cancel);
      if (callback !== undefined) {
        try { video.cancelVideoFrameCallback(callback); } catch { /* callback is fenced by settled */ }
      }
    };
    const cancel = () => { cleanup(); reject(new Error("camera presentation was cancelled or timed out")); };
    const timer = setTimeout(cancel, timeoutMillis);
    signal.addEventListener("abort", cancel, { once: true });
    if (signal.aborted) return cancel();
    try {
      callback = video.requestVideoFrameCallback((_now, metadata) => {
        if (settled) return;
        cleanup();
        try {
          const ticks = Math.round(metadata.mediaTime * 1_000_000);
          if (!Number.isSafeInteger(ticks) || metadata.mediaTime < 0) {
            throw new Error("invalid browser media timestamp");
          }
          draw();
          resolve(String(ticks));
        } catch (error) { reject(error); }
      });
    } catch (error) { cleanup(); reject(error); }
  });
}

type BrowserPermissionStatus = { state: PermissionState; addEventListener(type: "change", listener: () => void): void;
  removeEventListener(type: "change", listener: () => void): void };

function deviceIdOf(identity: string): string | undefined {
  return identity.startsWith("camera:") && identity.length > "camera:".length
    ? identity.slice("camera:".length) : undefined;
}

function awaitHostStartup<T>(operation: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(new DOMException("aborted", "AbortError"));
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(new DOMException("aborted", "AbortError"));
    signal.addEventListener("abort", onAbort, { once: true });
    operation.then(resolve, reject).finally(() => signal.removeEventListener("abort", onAbort));
  });
}

function stopAllStreamTracks(stream: MediaStream, knownTrack?: MediaStreamTrack): boolean {
  let failed = false;
  let tracks: readonly MediaStreamTrack[] = [];
  try { tracks = stream.getTracks(); } catch {
    // Cancellation can win before a track has been selected. Still release
    // every track we can identify, but do not certify complete cleanup.
    failed = true;
    try { tracks = stream.getVideoTracks(); } catch { /* also try audio */ }
    try { tracks = [...tracks, ...stream.getAudioTracks()]; } catch { /* best effort */ }
  }
  if (knownTrack && !tracks.includes(knownTrack)) tracks = [...tracks, knownTrack];
  const attempted = new Set<MediaStreamTrack>();
  for (const item of tracks) {
    if (attempted.has(item)) continue;
    attempted.add(item);
    try { item.stop(); } catch { failed = true; /* continue attempting every owned track */ }
  }
  return failed;
}

/** Builds a fail-closed browser port. Permission `prompt` is UNKNOWN; this adapter never prompts. */
export function createBrowserCameraMediaDevicePort(
  options: BrowserCameraHostOptions,
): BrowserCameraMediaDevicePort & BrowserCameraIndicatorReadbackPort {
  const media = options.browser?.mediaDevices ?? (typeof navigator === "undefined" ? undefined : navigator.mediaDevices);
  const permissionApi = options.browser?.permissions ?? (typeof navigator === "undefined" ? undefined : navigator.permissions);
  const documentApi = options.browser?.document ?? (typeof document === "undefined" ? undefined : document);
  const maxFrameBytes = options.maxFrameBytes ?? 4 * 1024 * 1024;
  const timeoutMillis = options.frameTimeoutMillis ?? 2_000;
  const maxPixels = options.maxPixels ?? 8_294_400;
  const maxWidth = options.maxWidth ?? 4_096;
  const maxHeight = options.maxHeight ?? 4_096;
  for (const [name, value] of [["maxFrameBytes", maxFrameBytes], ["frameTimeoutMillis", timeoutMillis],
    ["maxPixels", maxPixels], ["maxWidth", maxWidth], ["maxHeight", maxHeight]] as const) {
    if (!Number.isSafeInteger(value) || value <= 0) throw new RangeError(`${name} must be a positive safe integer`);
  }

  let selectedTrack: MediaStreamTrack | null = null;
  let selectedTrackStream: MediaStream | null = null;
  let trackObservationKnown = true;
  let selectionGeneration = 0;
  let selectionOwned = false;
  let tracksMayBeLive = false;

  const readSelectedTrackObservation = (): BrowserCameraIndicatorTrackObservation => {
    if (!trackObservationKnown) return { status: "unknown" };
    if (!selectedTrack) return { status: "observed", selectedTrack: null };
    try {
      const kind = selectedTrack.kind;
      const readyState = selectedTrack.readyState;
      if ((kind !== "audio" && kind !== "video") || (readyState !== "live" && readyState !== "ended")) {
        return { status: "unknown" };
      }
      let streamClosed: boolean | undefined;
      try {
        if (typeof selectedTrackStream?.active === "boolean") streamClosed = !selectedTrackStream.active;
      } catch { /* a valid track readback remains usable if stream activity is unavailable */ }
      return {
        status: "observed",
        selectedTrack: { kind, readyState },
        ...(streamClosed === undefined ? {} : { streamClosed }),
      };
    } catch {
      return { status: "unknown" };
    }
  };

  const readCameraPermission = async (): Promise<CameraHostPermissionDisposition> => {
    if (!permissionApi?.query) return "UNKNOWN";
    try {
      const status = await permissionApi.query({ name: "camera" as PermissionName });
      return status.state === "granted" ? "GRANTED" : status.state === "denied" ? "DENIED" : "UNKNOWN";
    } catch { return "UNKNOWN"; }
  };

  const permission: CameraHostPermissionPort = {
    async check(): Promise<CameraHostPermissionDisposition> { return readCameraPermission(); },
    subscribe(_request, listener) {
      if (!permissionApi?.query) return () => undefined;
      let status: BrowserPermissionStatus | undefined;
      let changed: (() => void) | undefined;
      let active = true;
      let listenerRegistrationAttempted = false;
      let listenerRemovalComplete = false;
      const removeChangeListener = () => {
        if (!listenerRegistrationAttempted || listenerRemovalComplete || !status || !changed) return;
        // Mark complete only after the host confirms removal. A later explicit
        // unsubscribe can retry if an add-then-throw implementation also fails
        // its first removal attempt.
        status.removeEventListener("change", changed);
        listenerRemovalComplete = true;
      };
      void permissionApi.query({ name: "camera" as PermissionName }).then((value) => {
        if (!active) return;
        status = value as BrowserPermissionStatus;
        changed = () => {
          if (!active) return;
          let state: PermissionState | undefined;
          try { state = status?.state; } catch { /* unreadable permission is unknown */ }
          listener(state === "granted" ? "GRANTED" : state === "denied" ? "DENIED" : "UNKNOWN");
        };
        listenerRegistrationAttempted = true;
        try {
          status.addEventListener("change", changed);
          // A change before subscription completed will not be replayed by the browser.
          changed();
        } catch {
          // Some host shims can attach before throwing. Remove the exact
          // listener even on partial registration, then fail closed as UNKNOWN.
          try { removeChangeListener(); } catch { /* explicit unsubscribe may retry */ }
          if (active) listener("UNKNOWN");
        }
      }, () => { if (active) listener("UNKNOWN"); });
      return () => {
        active = false;
        removeChangeListener();
      };
    },
  };

  const openSelected = async (request: CaptureRequest, signal: AbortSignal): Promise<BrowserCameraDevice> => {
      const generation = ++selectionGeneration;
      trackObservationKnown = false;
      selectedTrack = null;
      selectedTrackStream = null;
      const deviceId = deviceIdOf(request.sourceIdentity);
      if (!media?.getUserMedia || !documentApi || !deviceId || options.sourceVersionRef(deviceId) !== request.sourceVersionRef) {
        throw new Error("requested browser camera source is unavailable or has a different revision");
      }
      if (signal.aborted) throw new DOMException("aborted", "AbortError");
      const suppliedClock = options.presentationClock?.(request);
      if (options.presentationClock && !suppliedClock) throw new Error("camera presentation clock unavailable");
      const presentationClock = suppliedClock && Object.freeze({ ...suppliedClock });
      const stream = await media.getUserMedia({ audio: false, video: { deviceId: { exact: deviceId } } });
      tracksMayBeLive = true;
      let track: MediaStreamTrack | undefined;
      const releaseTracks = () => {
        tracksMayBeLive = stopAllStreamTracks(stream, track);
        return tracksMayBeLive;
      };
      // getUserMedia cannot be cancelled reliably. If cancellation wins while
      // the browser prompt/device startup is pending, release the late stream
      // before touching DOM media elements or exposing the device.
      if (signal.aborted) {
        releaseTracks();
        throw new DOMException("aborted", "AbortError");
      }
      let boundDeviceId: string | undefined;
      let boundWidth: number | undefined;
      let boundHeight: number | undefined;
      let openedSourceVersion: string | undefined;
      try {
        track = stream.getVideoTracks()[0];
        const settings = track?.getSettings();
        boundDeviceId = settings?.deviceId;
        boundWidth = settings?.width;
        boundHeight = settings?.height;
        openedSourceVersion = options.sourceVersionRef(deviceId);
      } catch (error) {
        releaseTracks();
        throw error;
      }
      if (!track || boundDeviceId !== deviceId || openedSourceVersion !== request.sourceVersionRef) {
        releaseTracks();
        throw new Error("browser did not bind the exact requested camera source revision");
      }
      let video: HTMLVideoElement;
      let canvas: HTMLCanvasElement;
      let context: CanvasRenderingContext2D | null;
      try {
        // DOM setup can fail after getUserMedia has activated the camera. Keep
        // the stream local until every required host object is ready, and
        // release it on every setup error before the adapter can own a track.
        video = documentApi.createElement("video");
        canvas = documentApi.createElement("canvas");
        context = canvas.getContext("2d", { willReadFrequently: false });
        if (!context) throw new Error("camera frame canvas is unavailable");
        video.muted = true;
        video.playsInline = true;
        video.srcObject = stream;
      } catch (error) {
        releaseTracks();
        throw error;
      }
      const ended = new AbortController();
      let stopped = false;
      let listenerRemovalAttempted = false;
      let cleanupFailure: Error | null = null;
      const recordCleanupFailure = () => {
        // Do not retain host exception text: it may contain device details.
        cleanupFailure ??= new Error("camera stream cleanup failed");
      };
      const stop = () => {
        if (!stopped) {
          stopped = true;
          ended.abort();
          // Cleanup must reach every track even when a DOM cleanup operation
          // throws (for example, a detached or host-managed media element).
          try { video.pause(); } catch { recordCleanupFailure(); }
          try { video.srcObject = null; } catch { recordCleanupFailure(); }
          if (releaseTracks()) recordCleanupFailure();
        }
        if (cleanupFailure) throw cleanupFailure;
      };
      // A camera can be unplugged while the session is idle. Observe the
      // device-state transition directly so its stream is released without
      // waiting for a later frame request to discover `readyState !== live`.
      // Event dispatch must not leak a cleanup exception as an unhandled host
      // callback throw. The later explicit close still reports the failure.
      const onTrackUnavailable = () => { try { stopWithListenerCleanup(); } catch { /* surfaced by explicit close */ } };
      const stopWithListenerCleanup = () => {
        if (!listenerRemovalAttempted) {
          listenerRemovalAttempted = true;
          try { track.removeEventListener("ended", onTrackUnavailable); } catch { recordCleanupFailure(); }
          try { track.removeEventListener("mute", onTrackUnavailable); } catch { recordCleanupFailure(); }
        }
        stop();
      };
      try {
        track.addEventListener("ended", onTrackUnavailable, { once: true });
        // A muted track can remain live while the video element retains its last
        // frame. Release it immediately instead of publishing stale pixels.
        track.addEventListener("mute", onTrackUnavailable, { once: true });
        if (track.muted) throw new Error("requested browser camera is muted");
      }
      catch (error) {
        try { stopWithListenerCleanup(); } catch { /* preserve startup failure */ }
        throw error;
      }
      try {
        // Browser playback startup may remain pending after the host permission
        // changes. Do not leave an already opened camera stream alive while
        // waiting for that promise to settle.
        await awaitHostStartup(video.play(), AbortSignal.any([signal, ended.signal]));
        // The track may end while play() is pending (for example, if the
        // camera is unplugged). Do not expose a device whose stream has
        // already been torn down by the ended handler.
        if (stopped || track.readyState !== "live" || track.muted) {
          throw new Error("requested browser camera became unavailable during startup");
        }
      } catch (error) { stopWithListenerCleanup(); throw error; }
      const assertSource = () => {
        const current = options.presentationClock?.(request);
        if (stopped || signal.aborted || track.readyState !== "live" || track.muted
          || generation !== selectionGeneration || track.getSettings().deviceId !== deviceId
          || options.sourceVersionRef(deviceId) !== request.sourceVersionRef
          || current?.sourceClockRef !== presentationClock?.sourceClockRef
          || current?.sourceStreamRef !== presentationClock?.sourceStreamRef
          || current?.sourceOriginRef !== presentationClock?.sourceOriginRef) {
          throw new Error("camera source revision or clock changed");
        }
      };
      const read = async (frameSignal: AbortSignal) => {
        if (stopped || signal.aborted || frameSignal.aborted || track.readyState !== "live" || track.muted) return null;
        const draw = () => {
          if (stopped || signal.aborted || frameSignal.aborted || track.readyState !== "live" || track.muted) {
            throw new Error("camera ended before presentation");
          }
          assertSource();
          const width = video.videoWidth; const height = video.videoHeight;
          if (!width || !height) throw new Error("camera frame dimensions are unavailable");
          if (!Number.isSafeInteger(width) || !Number.isSafeInteger(height)
            || width > maxWidth || height > maxHeight || width * height > maxPixels) {
            throw new Error("browser camera dimensions exceed configured pixel bounds");
          }
          if (width !== boundWidth || height !== boundHeight) {
            throw new Error("browser camera dimensions differ from the bound source profile");
          }
          canvas.width = width; canvas.height = height; context.drawImage(video, 0, 0, width, height);
        };
        const presentationTicks = presentationClock
          ? await drawPresentedFrame(video, draw, AbortSignal.any([signal, frameSignal, ended.signal]), timeoutMillis)
          : undefined;
        if (!presentationClock) draw();
        const blob = await new Promise<Blob>((resolve, reject) => {
          const timer = setTimeout(() => reject(new Error("camera frame encoding timed out")), timeoutMillis);
          canvas.toBlob((result) => { clearTimeout(timer); result ? resolve(result) : reject(new Error("browser camera JPEG encoding failed")); }, "image/jpeg");
        });
        if (stopped || signal.aborted || frameSignal.aborted || track.readyState !== "live" || track.muted) return null;
        // Canvas may fall back to PNG when JPEG encoding is unavailable.
        // Never publish those bytes under the bound JPEG codec profile.
        if (blob.type !== "image/jpeg") throw new Error("browser camera did not encode a JPEG frame");
        if (blob.size === 0 || blob.size > maxFrameBytes) throw new Error("browser camera frame exceeded the configured byte bound");
        // Blob conversion is host work too. Bound it independently so a
        // stalled browser implementation cannot hold a live camera session
        // after canvas encoding has already completed.
        const buffer = await new Promise<ArrayBuffer>((resolve, reject) => {
          let settled = false;
          const timer = setTimeout(() => {
            if (settled) return;
            settled = true;
            reject(new Error("camera frame byte conversion timed out"));
          }, timeoutMillis);
          Promise.resolve().then(() => blob.arrayBuffer()).then((result) => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            resolve(result);
          }, () => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            reject(new Error("camera frame byte conversion failed"));
          });
        });
        if (stopped || signal.aborted || frameSignal.aborted || track.readyState !== "live" || track.muted) return null;
        if (buffer.byteLength === 0 || buffer.byteLength > maxFrameBytes) {
          throw new Error("browser camera frame bytes exceeded the configured byte bound");
        }
        assertSource();
        return { bytes: new Uint8Array(buffer), presentationTicks };
      };
      const browserDevice: SizedBrowserCameraDevice = {
        sourceIdentity: request.sourceIdentity,
        sourceVersionRef: request.sourceVersionRef,
        width: boundWidth,
        height: boundHeight,
        presentationClock,
        assertCurrentSource: assertSource,
        async readFrame(frameSignal) { return (await read(frameSignal))?.bytes ?? null; },
        ...(presentationClock ? { async readTimedFrame(frameSignal: AbortSignal) {
          const frame = await read(frameSignal);
          if (!frame) return null;
          if (frame.presentationTicks === undefined) throw new Error("camera presentation missing");
          return { bytes: frame.bytes, presentationTicks: frame.presentationTicks };
        } } : {}),
        stop: stopWithListenerCleanup,
      };
      if (generation === selectionGeneration) {
        selectedTrack = track;
        selectedTrackStream = stream;
        trackObservationKnown = true;
      }
      return browserDevice;
  };
  const devices: BrowserCameraDevicePort = {
    async openExact(request, signal) {
      // This host owns one selected device and exposes one indicator. Reserve it
      // throughout startup and capture so a second open cannot orphan a track.
      if (selectionOwned) throw new Error("browser camera device is already in use");
      selectionOwned = true;
      try {
        const device = await openSelected(request, signal);
        let stopPromise: Promise<void> | undefined;
        return {
          ...device,
          stop() {
            stopPromise ??= Promise.resolve().then(() => device.stop()).then(() => { selectionOwned = false; });
            return stopPromise;
          },
        };
      } catch (error) {
        // A failed startup can leave the camera live even though no device
        // was returned. Keep the same exclusion as a failed explicit close.
        selectionOwned = tracksMayBeLive;
        throw error;
      }
    },
  };

  const codecs: BrowserCameraCodecPort = {
    async bind(request, device): Promise<BrowserCameraCodecBinding> {
      if (device.sourceIdentity !== request.sourceIdentity || device.sourceVersionRef !== request.sourceVersionRef) {
        throw new Error("camera codec cannot bind a different source revision");
      }
      const sizedDevice = device as SizedBrowserCameraDevice;
      if (!sizedDevice.width || !sizedDevice.height) throw new Error("browser camera dimensions are unavailable");
      const metadata: CameraTrackSourceMetadata = {
        sourceIdentity: request.sourceIdentity, sourceVersionRef: request.sourceVersionRef,
        allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"], syncPolicyRef: "sync-policy/independent-video:v1",
        codecDisposition: "AVAILABLE", codecProfileRef: "codec-profile/browser-jpeg:v1", codecId: "jpeg",
        mimeType: "image/jpeg", width: sizedDevice.width, height: sizedDevice.height,
        sourceClockRef: sizedDevice.presentationClock?.sourceClockRef ?? null,
        sourceStreamRef: sizedDevice.presentationClock?.sourceStreamRef ?? null,
        sourceOriginRef: sizedDevice.presentationClock?.sourceOriginRef ?? null,
        sourceTimeBase: sizedDevice.presentationClock ? { numerator: "1", denominator: "1000000" } : null,
      };
      return { sourceMetadata: metadata, async encode(bytes, signal) {
        if (signal.aborted) throw new DOMException("aborted", "AbortError");
        if (bytes.byteLength === 0 || bytes.byteLength > maxFrameBytes) throw new Error("encoded camera frame is outside configured bounds");
        return { bytes: Uint8Array.from(bytes) };
      }, close() {} };
    },
  };
  const mediaDevicePort = new BrowserCameraMediaDevicePort(permission, devices, codecs);
  return Object.assign(mediaDevicePort, {
    async readIndicator(device: BrowserCameraIndicatorDevice): Promise<BrowserCameraIndicatorObservation> {
      if (device === "microphone") {
        // This host observes camera tracks and camera permission only. It has no
        // microphone readback, so never reuse camera data for the microphone UI.
        return { device, permission: "UNKNOWN", trackObservation: { status: "unknown" } };
      }
      const permissionState = await readCameraPermission();
      // The track can end, switch or close while the Permissions query is pending.
      return { device: "camera", permission: permissionState, trackObservation: readSelectedTrackObservation() };
    },
  });
}

/**
 * Compose the concrete browser host with the governed camera capture adapter.
 * The caller still supplies trusted Media consent and the host capture clock;
 * the browser Permissions API remains the authority for browser permission.
 */
export function createBrowserCameraCaptureHost(options: BrowserCameraCaptureAdapterOptions): BrowserCameraCaptureHost {
  if (!options || typeof options !== "object"
    || typeof options.consent?.checkFresh !== "function"
    || typeof options.consent?.subscribe !== "function"
    || typeof options.frameClock?.nowEpochMillis !== "function"
    || typeof options.frameClock?.beginEpoch !== "function"
    || typeof options.frameClock?.readPtsNanos !== "function") {
    throw new TypeError("trusted camera consent and host frame-clock ports are required");
  }
  const { consent, eligibility, frameClock, maxConsentAgeMillis, maxFrames, maxSessionMillis, ...hostOptions } = options;
  const mediaDevices = createBrowserCameraMediaDevicePort(hostOptions);
  return {
    adapter: new CameraCaptureAdapter({
      mediaDevices,
      eligibility,
      consent,
      frameClock,
      maxConsentAgeMillis,
      maxFrames,
      maxSessionMillis,
    }),
    indicator: mediaDevices,
  };
}

/**
 * Compose the concrete browser host with the governed camera capture adapter.
 * The caller still supplies trusted Media consent and the host capture clock;
 * the browser Permissions API remains the authority for browser permission.
 */
export function createBrowserCameraCaptureAdapter(options: BrowserCameraCaptureAdapterOptions): CameraCaptureAdapter {
  return createBrowserCameraCaptureHost(options).adapter;
}
