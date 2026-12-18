import { describe, expect, it } from "vitest";
import { CameraCaptureAdapter, type CameraConsentPort, type CameraFrameClockPort } from "./camera-capture-adapter.js";
import { createBrowserCameraCaptureAdapter, createBrowserCameraMediaDevicePort } from "./browser-camera-host.js";
import { captureWithAdmission, routedCaptureAdapter, type CaptureRequest } from "./capture-adapters.js";

const request: CaptureRequest = { kind: "CAMERA", sourceIdentity: "camera:device-A", purposeRef: "purpose/record/v1",
  exactRightsScope: "rights/device-A/v1", sourceVersionRef: "device-A@rev-4", secretsRef: "secrets/session", frameClockRef: "clock/host" };

function setup(state: PermissionState = "granted", options: { available?: boolean; frame?: (done: (blob: Blob) => void) => void; deviceId?: string;
  maxFrameBytes?: number; maxPixels?: number; videoWidth?: number; videoHeight?: number; pendingOpen?: boolean; pendingPlay?: boolean;
  pendingArrayBuffer?: boolean; onConsent?: (plays: number, reads: number) => void;
  mediaTime?: number; presentationOrigin?: () => string; revision?: () => string;
  pendingPermissionSubscription?: boolean; domSetupFailure?: boolean; pauseFailure?: boolean;
  listenerRemovalFailure?: boolean; trackStopFailure?: boolean; secondTrack?: boolean;
  consentUnsubscribeFailure?: boolean; sourceVersionThrowsOnSecond?: boolean; getTracksFailure?: boolean; initiallyMuted?: boolean } = {}) {
  let permissionState = state;
  const listeners: Array<() => void> = [];
  let permissionQueries = 0;
  let signalDeviceOpenStarted!: () => void;
  const deviceOpenStarted = new Promise<void>((resolve) => { signalDeviceOpenStarted = resolve; });
  let finishPermissionSubscription!: (status: { state: PermissionState; addEventListener: (_: string, listener: () => void) => void;
    removeEventListener: (_: string, listener: () => void) => void }) => void;
  let opens = 0; let stops = 0; let reads = 0; let plays = 0; let creates = 0;
  let sourceVersionCalls = 0;
  let finishOpen!: () => void; let finishPlay!: () => void; let revoke!: () => void;
  const trackListeners = new Map<string, Set<() => void>>();
  const width = options.videoWidth ?? 2; const height = options.videoHeight ?? 2;
  const track = { kind: "video", readyState: "live", muted: options.initiallyMuted ?? false,
    getSettings: () => ({ deviceId: options.deviceId ?? "device-A", width, height }),
    addEventListener: (event: string, listener: () => void) => {
      if (!trackListeners.has(event)) trackListeners.set(event, new Set());
      trackListeners.get(event)!.add(listener);
    },
    removeEventListener: (event: string, listener: () => void) => {
      if (options.listenerRemovalFailure) throw new Error("synthetic listener cleanup failure");
      trackListeners.get(event)?.delete(listener);
    },
    stop: () => { stops++; if (options.trackStopFailure) throw new Error("synthetic device stop failure"); } };
  const anotherTrack = { stop: () => { stops++; } };
  const ownedTracks = options.secondTrack ? [track, anotherTrack] : [track];
  const stream = { getVideoTracks: () => [track], getTracks: () => {
    if (options.getTracksFailure) throw new Error("synthetic track enumeration failure");
    return ownedTracks;
  } };
  const video = { muted: false, playsInline: false, videoWidth: width, videoHeight: height, srcObject: null as unknown,
    requestVideoFrameCallback(callback: VideoFrameRequestCallback) {
      queueMicrotask(() => callback(999, { mediaTime: options.mediaTime } as VideoFrameCallbackMetadata));
      return 42;
    },
    cancelVideoFrameCallback() {},
    play: async () => { plays++; if (options.pendingPlay) await new Promise<void>((resolve) => { finishPlay = resolve; }); },
    pause: () => { if (options.pauseFailure) throw new Error("synthetic detached element failure"); } };
  let draws = 0;
  const context = { drawImage: () => { draws++; } };
  const canvas = { width: 0, height: 0, getContext: () => context, toBlob: (callback: (blob: Blob | null) => void) => {
    reads++;
    options.frame?.((blob) => callback(blob));
    if (!options.frame) {
      const blob = new Blob([new Uint8Array([1, 2, 3])], { type: "image/jpeg" });
      callback(options.pendingArrayBuffer
        ? { type: blob.type, size: blob.size, arrayBuffer: () => new Promise<ArrayBuffer>(() => undefined) } as Blob
        : blob);
    }
  } };
  const browser = options.available === false ? {} : {
    mediaDevices: { getUserMedia: async (constraints: MediaStreamConstraints) => {
      opens++;
      signalDeviceOpenStarted();
      expect(constraints.video).toEqual({ deviceId: { exact: "device-A" } });
      if (options.pendingOpen) await new Promise<void>((resolve) => { finishOpen = resolve; });
      return stream;
    } },
    permissions: { query: async () => {
      permissionQueries++;
      if (options.pendingPermissionSubscription && permissionQueries === 2) {
        return await new Promise((resolve) => { finishPermissionSubscription = resolve; });
      }
      return { get state() { return permissionState; }, addEventListener: (_: string, listener: () => void) => listeners.push(listener),
        removeEventListener: (_: string, listener: () => void) => { const i = listeners.indexOf(listener); if (i >= 0) listeners.splice(i, 1); } };
    } },
    document: { createElement: (tag: string) => {
      creates++;
      if (options.domSetupFailure && tag === "video") throw new Error("synthetic DOM setup failure");
      return tag === "video" ? video : canvas;
    } },
  };
  const port = createBrowserCameraMediaDevicePort({ sourceVersionRef: (id) => {
    sourceVersionCalls++;
    if (options.sourceVersionThrowsOnSecond && sourceVersionCalls === 2) throw new Error("synthetic revision lookup failure");
    return id === "device-A" ? options.revision?.() ?? "device-A@rev-4" : undefined;
  },
    presentationClock: options.mediaTime === undefined ? undefined : () => ({
      sourceClockRef: "presentation-clock@1", sourceStreamRef: "stream@1",
      sourceOriginRef: options.presentationOrigin?.() ?? "origin@1",
    }),
    maxFrameBytes: options.maxFrameBytes, maxPixels: options.maxPixels, browser: browser as never, frameTimeoutMillis: 100 });
  const now = 1_800_000_000_000;
  const consent: CameraConsentPort = {
    async checkFresh(candidate) { options.onConsent?.(plays, reads); return { disposition: "GRANTED", sourceIdentity: candidate.sourceIdentity, purposeRef: candidate.purposeRef,
      exactRightsScope: candidate.exactRightsScope, sourceVersionRef: candidate.sourceVersionRef, allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
      syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
      decisionRef: "decision/v1", checkedAtEpochMillis: now, expiresAtEpochMillis: now + 10_000 }; },
    subscribe: () => () => { if (options.consentUnsubscribeFailure) throw new Error("synthetic consent detach failure"); },
  };
  let epoch = 0;
  const clock: CameraFrameClockPort = { nowEpochMillis: () => now, beginEpoch: () => `epoch-${++epoch}`, readPtsNanos: () => BigInt(epoch) };
  const adapter = new CameraCaptureAdapter({ mediaDevices: port, consent, frameClock: clock, maxFrameBytes: 64, maxFrames: 4 });
  revoke = () => { permissionState = "denied"; listeners.forEach((listener) => listener()); };
  return { adapter, port, counts: () => ({ opens, stops, reads, draws }), details: () => ({ plays, creates }), revoke, deviceOpenStarted,
    unplug() { track.readyState = "ended"; [...(trackListeners.get("ended") ?? [])].forEach((listener) => listener()); },
    mute() { track.muted = true; [...(trackListeners.get("mute") ?? [])].forEach((listener) => listener()); },
    resize(width: number, height: number) { video.videoWidth = width; video.videoHeight = height; },
    permissionListenerCount: () => listeners.length, resolveOpen: () => finishOpen(), resolvePlay: () => finishPlay(),
    resolvePermissionSubscription: () => finishPermissionSubscription({ get state() { return permissionState; },
      addEventListener: (_: string, listener: () => void) => listeners.push(listener),
      removeEventListener: (_: string, listener: () => void) => { const i = listeners.indexOf(listener); if (i >= 0) listeners.splice(i, 1); } }) };
}

async function expectCode(promise: Promise<unknown>, code: string) {
  await expect(promise).rejects.toMatchObject({ name: "CameraCaptureError", code });
}

describe("concrete browser camera host", () => {
  it("releases a muted live camera without waiting for another frame", async () => {
    const h = setup();
    const session = await h.adapter.openSession(request);
    h.mute();
    expect(h.counts()).toMatchObject({ stops: 1, reads: 0, draws: 0 });
    await expect(session.nextFrame()).rejects.toMatchObject({ name: "CameraCaptureError" });
    await session.close();
    expect(h.counts().stops).toBe(1);
  });

  it("rejects an already muted camera before playback or encoding", async () => {
    const h = setup("granted", { initiallyMuted: true });
    await expect(h.adapter.openSession(request)).rejects.toMatchObject({ name: "CameraCaptureError" });
    expect(h.counts()).toMatchObject({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.details().plays).toBe(0);
  });

  it("discards an in flight JPEG when the camera becomes muted", async () => {
    let finishEncoding!: (blob: Blob) => void;
    let startEncoding!: () => void;
    const encodingStarted = new Promise<void>((resolve) => { startEncoding = resolve; });
    const h = setup("granted", { frame: (done) => { finishEncoding = done; startEncoding(); } });
    const session = await h.adapter.openSession(request);
    const frame = session.nextFrame();
    await encodingStarted;
    h.mute();
    finishEncoding(new Blob([new Uint8Array([1, 2, 3])], { type: "image/jpeg" }));
    await expect(frame).rejects.toMatchObject({ name: "CameraCaptureError" });
    await session.close();
    expect(h.counts()).toMatchObject({ stops: 1, reads: 1, draws: 1 });
  });

  it("keeps one device owner through startup and capture without orphaning a stream", async () => {
    const h = setup("granted", { pendingOpen: true });
    const signal = new AbortController().signal;
    const opening = h.port.open(request, signal);
    await h.deviceOpenStarted;
    await expect(h.port.open(request, signal)).rejects.toThrow("already in use");
    expect(h.counts().opens).toBe(1);
    h.resolveOpen();
    const track = await opening;
    await expect(h.port.open(request, signal)).rejects.toThrow("already in use");
    await track.stopTracks();
    expect(h.counts().stops).toBe(1);
    expect(h.counts().opens).toBe(1);
  });

  it("does not reopen a device after its previous track failed to stop", async () => {
    const h = setup("granted", { trackStopFailure: true });
    const signal = new AbortController().signal;
    const track = await h.port.open(request, signal);
    await expect(track.stopTracks()).rejects.toThrow("cleanup failed");
    await expect(h.port.open(request, signal)).rejects.toThrow("already in use");
    expect(h.counts()).toMatchObject({ opens: 1, stops: 1 });
  });

  it("returns camera-only indicator readback without opening a device or inferring microphone state", async () => {
    const h = setup("granted");

    const camera = await h.port.readIndicator("camera");
    const microphone = await h.port.readIndicator("microphone");

    expect(camera).toEqual({ device: "camera", permission: "GRANTED",
      trackObservation: { status: "observed", selectedTrack: null } });
    expect(microphone).toEqual({ device: "microphone", permission: "UNKNOWN", trackObservation: { status: "unknown" } });
    expect(h.counts()).toEqual({ opens: 0, stops: 0, reads: 0, draws: 0 });
  });

  it("reads selected camera kind and readyState without exposing browser identifiers", async () => {
    const h = setup();
    const session = await h.adapter.openSession(request);

    expect(await h.port.readIndicator("camera")).toEqual({ device: "camera", permission: "GRANTED",
      trackObservation: { status: "observed", selectedTrack: { kind: "video", readyState: "live" } } });

    await session.close();
  });

  it("routes an admitted browser camera through the recorder capture SPI and closes its host stream", async () => {
    const now = 1_800_000_000_000;
    const permissionListeners = new Set<() => void>();
    const trackListeners = new Set<() => void>();
    let stops = 0;
    let reads = 0;
    const track = {
      readyState: "live",
      getSettings: () => ({ deviceId: "device-A", width: 2, height: 2 }),
      addEventListener: (_type: string, listener: () => void) => trackListeners.add(listener),
      removeEventListener: (_type: string, listener: () => void) => trackListeners.delete(listener),
      stop: () => { stops++; track.readyState = "ended"; },
    };
    const stream = { getVideoTracks: () => [track], getTracks: () => [track] };
    const video = { muted: false, playsInline: false, videoWidth: 2, videoHeight: 2, srcObject: null as unknown,
      play: async () => undefined, pause: () => undefined };
    const canvas = { width: 0, height: 0, getContext: () => ({ drawImage: () => undefined }),
      toBlob: (callback: (blob: Blob) => void) => {
        reads++;
        callback(new Blob([new Uint8Array([8, 9, 10])], { type: "image/jpeg" }));
      } };
    const consent: CameraConsentPort = {
      async checkFresh(candidate) { return { disposition: "GRANTED", sourceIdentity: candidate.sourceIdentity,
        purposeRef: candidate.purposeRef, exactRightsScope: candidate.exactRightsScope,
        sourceVersionRef: candidate.sourceVersionRef, allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
        syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
        decisionRef: "decision/browser-integration:v1", checkedAtEpochMillis: now, expiresAtEpochMillis: now + 5_000 }; },
      subscribe: () => () => undefined,
    };
    let epoch = 0;
    const checks: CaptureRequest[] = [];
    const eligibility = { check: (candidate: CaptureRequest) => {
      checks.push(candidate);
      return "ADMITTED" as const;
    } };
    const adapter = createBrowserCameraCaptureAdapter({
      eligibility,
      sourceVersionRef: (deviceId) => deviceId === "device-A" ? "device-A@rev-4" : undefined,
      consent,
      frameClock: { nowEpochMillis: () => now, beginEpoch: () => `host-epoch-${++epoch}`, readPtsNanos: () => BigInt(epoch) },
      browser: {
        mediaDevices: { getUserMedia: async (constraints: MediaStreamConstraints) => {
          expect(constraints.video).toEqual({ deviceId: { exact: "device-A" } });
          return stream as never;
        } },
        permissions: { query: async () => ({ state: "granted" as PermissionState,
          addEventListener: (_type: string, listener: () => void) => permissionListeners.add(listener),
          removeEventListener: (_type: string, listener: () => void) => permissionListeners.delete(listener) }) },
        document: { createElement: (tag: string) => (tag === "video" ? video : canvas) as never },
      } as never,
    });
    const routed = routedCaptureAdapter({ CAMERA: adapter });
    const frame = await captureWithAdmission(eligibility, routed, request);
    expect(checks.length).toBeGreaterThanOrEqual(5);
    expect(checks.every(candidate => candidate.sourceIdentity === request.sourceIdentity
      && candidate.sourceVersionRef === request.sourceVersionRef)).toBe(true);

    expect(frame.bytes).toEqual(new Uint8Array([8, 9, 10]));
    expect(frame.sourceIdentity).toBe(request.sourceIdentity);
    expect(reads).toBe(1);
    expect(stops).toBe(1);
    expect(permissionListeners.size).toBe(0);
    expect(trackListeners.size).toBe(0);
  });

  it("switches concrete browser devices only after stopping the old stream and starts a fresh PTS epoch", async () => {
    const now = 1_800_000_000_000;
    const order: string[] = [];
    const stopCounts = new Map<string, number>();
    const streams = new Map<string, unknown>();
    const makeStream = (deviceId: string, frameByte: number) => {
      const listeners = new Set<() => void>();
      const track = {
        kind: "video",
        readyState: "live",
        getSettings: () => ({ deviceId, width: 2, height: 2 }),
        addEventListener: (_type: string, listener: () => void) => listeners.add(listener),
        removeEventListener: (_type: string, listener: () => void) => listeners.delete(listener),
        stop: () => {
          stopCounts.set(deviceId, (stopCounts.get(deviceId) ?? 0) + 1);
          track.readyState = "ended";
          order.push(`stop:${deviceId}`);
        },
      };
      const stream = {
        getVideoTracks: () => [track],
        getTracks: () => [track],
      };
      const video = {
        muted: false,
        playsInline: false,
        videoWidth: 2,
        videoHeight: 2,
        srcObject: null as unknown,
        play: async () => undefined,
        pause: () => undefined,
      };
      const canvas = {
        width: 0,
        height: 0,
        getContext: () => ({ drawImage: () => undefined }),
        toBlob: (callback: (blob: Blob) => void) => callback(new Blob([new Uint8Array([frameByte])], { type: "image/jpeg" })),
      };
      streams.set(deviceId, { stream, video, canvas });
      return stream;
    };
    makeStream("device-A", 0xa1);
    makeStream("device-B", 0xb2);
    const permissionListeners = new Set<() => void>();
    const consent: CameraConsentPort = {
      async checkFresh(candidate) {
        return {
          disposition: "GRANTED",
          sourceIdentity: candidate.sourceIdentity,
          purposeRef: candidate.purposeRef,
          exactRightsScope: candidate.exactRightsScope,
          sourceVersionRef: candidate.sourceVersionRef,
          allowedSignals: ["VIDEO"],
          selectedSignals: ["VIDEO"],
          syncPolicyRef: "sync-policy/independent-video:v1",
          codecProfileRef: "codec-profile/browser-jpeg:v1",
          decisionRef: `decision/${candidate.sourceIdentity}`,
          checkedAtEpochMillis: now,
          expiresAtEpochMillis: now + 10_000,
        };
      },
      subscribe: () => () => undefined,
    };
    let epoch = 0;
    const adapter = createBrowserCameraCaptureAdapter({
      sourceVersionRef: (deviceId) => deviceId === "device-A" ? "device-A@rev-4"
        : deviceId === "device-B" ? "device-B@rev-7" : undefined,
      consent,
      frameClock: {
        nowEpochMillis: () => now,
        beginEpoch: () => `switch-epoch-${++epoch}`,
        readPtsNanos: (epochRef) => epochRef === "switch-epoch-1" ? 100n : 1n,
      },
      browser: {
        mediaDevices: {
          getUserMedia: async (constraints: MediaStreamConstraints) => {
            const video = constraints.video as MediaTrackConstraints;
            const deviceId = (video.deviceId as ConstrainDOMStringParameters).exact as string;
            order.push(`open:${deviceId}`);
            if (deviceId === "device-B") expect(stopCounts.get("device-A")).toBe(1);
            return (streams.get(deviceId) as { stream: unknown }).stream as never;
          },
        },
        permissions: {
          query: async () => ({ state: "granted" as PermissionState,
            addEventListener: (_type: string, listener: () => void) => permissionListeners.add(listener),
            removeEventListener: (_type: string, listener: () => void) => permissionListeners.delete(listener) }),
        },
        document: {
          createElement: (tag: string) => {
            const selected = order.at(-1)?.slice("open:".length) ?? "device-A";
            const host = streams.get(selected) as { video: unknown; canvas: unknown };
            return (tag === "video" ? host.video : host.canvas) as never;
          },
        },
      } as never,
    });

    const session = await adapter.openSession(request);
    const first = await session.nextFrame();
    await session.switchDevice({ ...request,
      sourceIdentity: "camera:device-B",
      exactRightsScope: "rights/device-B/v1",
      sourceVersionRef: "device-B@rev-7",
    });
    const second = await session.nextFrame();

    expect(order).toEqual(["open:device-A", "stop:device-A", "open:device-B"]);
    expect(first.bytes).toEqual(new Uint8Array([0xa1]));
    expect(second.bytes).toEqual(new Uint8Array([0xb2]));
    expect(first.sourceIdentity).toBe("camera:device-A");
    expect(second.sourceIdentity).toBe("camera:device-B");
    expect(first.epochRef).not.toBe(second.epochRef);
    expect(first.ptsNanos).toBeGreaterThan(second.ptsNanos);
    expect(stopCounts.get("device-A")).toBe(1);
    await session.close();
    expect(stopCounts).toEqual(new Map([["device-A", 1], ["device-B", 1]]));
    expect(permissionListeners.size).toBe(0);
  });

  it("does not report a late permission-query failure after the subscription was removed", async () => {
    let rejectQuery!: (error: Error) => void;
    const port = createBrowserCameraMediaDevicePort({
      sourceVersionRef: () => undefined,
      browser: { permissions: { query: () => new Promise((_, reject) => { rejectQuery = reject; }) } } as never,
    });
    const observations: string[] = [];
    const permission = (port as unknown as { permission: { subscribe: (candidate: CaptureRequest, listener: (state: string) => void) => () => void } }).permission;
    const unsubscribe = permission.subscribe(request, (state) => observations.push(state));
    unsubscribe();
    rejectQuery(new Error("late host permission query failure"));
    await Promise.resolve();
    await Promise.resolve();
    expect(observations).toEqual([]);
  });

  it("removes a permission listener when event registration throws before or after attachment", async () => {
    for (const attachBeforeThrow of [false, true]) {
      let queries = 0;
      let removals = 0;
      const listeners = new Set<() => void>();
      const port = createBrowserCameraMediaDevicePort({
        sourceVersionRef: () => undefined,
        browser: {
          permissions: { query: async () => {
            const queryNumber = ++queries;
            return {
              state: "granted" as PermissionState,
              addEventListener: (_type: string, listener: () => void) => {
                if (queryNumber === 2) {
                  if (attachBeforeThrow) listeners.add(listener);
                  throw new Error("synthetic permission listener registration failure");
                }
              },
              removeEventListener: (_type: string, listener: () => void) => {
                removals++;
                listeners.delete(listener);
              },
            };
          } } as never,
        },
      });

      await expectCode(port.open(request, new AbortController().signal), "PERMISSION_UNKNOWN");
      expect(removals).toBe(1);
      expect(listeners.size).toBe(0);
    }
  });

  it("fails closed for denied, unknown and absent browser APIs without opening a device", async () => {
    for (const [state, code] of [["denied", "PERMISSION_DENIED"], ["prompt", "PERMISSION_UNKNOWN"]] as const) {
      const h = setup(state);
      await expectCode(h.adapter.openSession(request), code);
      expect(h.counts().opens).toBe(0);
    }
    const absent = setup("granted", { available: false });
    await expectCode(absent.adapter.openSession(request), "PERMISSION_UNKNOWN");
    expect(absent.counts()).toEqual({ opens: 0, stops: 0, reads: 0, draws: 0 });
  });

  it("does not turn a Permissions prompt into camera access without a source-defined gesture flow", async () => {
    const h = setup("prompt");

    // Media consent is GRANTED in this fixture, but browser permission remains
    // UNKNOWN. No getUserMedia request or captured frame is permitted here.
    await expectCode(h.adapter.openSession(request), "PERMISSION_UNKNOWN");

    expect(h.counts()).toEqual({ opens: 0, stops: 0, reads: 0, draws: 0 });
  });

  it("reports callback media time separately from host time and rejects repeated presentation ticks", async () => {
    const h = setup("granted", { mediaTime: 2.000023 });
    const session = await h.adapter.openSession(request);
    const frame = await session.nextFrame();
    expect(frame.ptsNanos).toBe(1n);
    expect(frame.sourcePresentationTime).toMatchObject({
      disposition: "KNOWN", sourceClockRef: "presentation-clock@1", sourceStreamRef: "stream@1",
      sourceOriginRef: "origin@1", presentationTicks: "2000023",
      timeBase: { numerator: "1", denominator: "1000000" },
    });
    await expectCode(session.nextFrame(), "PTS_INVALID");
    expect(h.counts().stops).toBe(1);
  });

  it("refuses invalid source media time before drawing", async () => {
    const h = setup("granted", { mediaTime: Number.NaN });
    const session = await h.adapter.openSession(request);
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, draws: 0, reads: 0 });
  });

  it("refuses an epoch when the presentation origin changes during opening consent", async () => {
    let origin = "origin@1";
    const h = setup("granted", {
      mediaTime: 0.25, presentationOrigin: () => origin,
      onConsent(plays) { if (plays) origin = "origin@2"; },
    });
    await expectCode(h.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it.each(["origin", "revision", "unplug", "permission"])(
    "discards encoded bytes on %s change during the final Media consent check", async (change) => {
      let changed = false;
      const h = setup("granted", {
        mediaTime: 0.25,
        presentationOrigin: () => changed && change === "origin" ? "origin@2" : "origin@1",
        revision: () => changed && change === "revision" ? "device-A@rev-5" : "device-A@rev-4",
        onConsent(_, reads) {
          if (!reads) return;
          changed = true;
          if (change === "unplug") h.unplug();
          if (change === "permission") h.revoke();
        },
      });
      const session = await h.adapter.openSession(request);
      await expectCode(session.nextFrame(), change === "permission" ? "PERMISSION_DENIED" : "DEVICE_UNAVAILABLE");
      expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });
      expect(h.permissionListenerCount()).toBe(0);
      await expectCode(session.nextFrame(), "SESSION_CLOSED");
    });

  it.each(["origin", "revision"])("discards JPEG if the %s changed while encoding", async (field) => {
    let changed = false;
    const h = setup("granted", {
      mediaTime: 0.25,
      presentationOrigin: () => field === "origin" && changed ? "origin@2" : "origin@1",
      revision: () => field === "revision" && changed ? "device-A@rev-5" : "device-A@rev-4",
      frame(done) {
        changed = true;
        done(new Blob([new Uint8Array([1])], { type: "image/jpeg" }));
      },
    });
    const session = await h.adapter.openSession(request);
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, draws: 1, reads: 1 });
  });

  it("requests only the exact source revision and returns bounded JPEG frame bytes", async () => {
    const h = setup();
    const session = await h.adapter.openSession(request);
    const frame = await session.nextFrame();
    expect(frame.bytes).toEqual(new Uint8Array([1, 2, 3]));
    expect(frame.sourceIdentity).toBe(request.sourceIdentity);
    expect(frame.sourceVersionRef).toBe(request.sourceVersionRef);
    await session.close();
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });

    const switched = setup("granted", { deviceId: "other-device" });
    await expectCode(switched.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    expect(switched.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("bounds a stalled browser Blob byte conversion and releases the camera", async () => {
    const h = setup("granted", { pendingArrayBuffer: true });
    const session = await h.adapter.openSession(request);
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });
  });

  it("rejects the browser's PNG fallback instead of labeling it JPEG", async () => {
    const h = setup("granted", { frame: (done) => done(new Blob([new Uint8Array([1, 2, 3])], { type: "image/png" })) });
    const session = await h.adapter.openSession(request);
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });
  });

  it("stops an opened camera stream when browser media element setup fails", async () => {
    const h = setup("granted", { domSetupFailure: true });
    await expectCode(h.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.details()).toEqual({ plays: 0, creates: 1 });
  });

  it("still releases camera tracks when media element teardown throws", async () => {
    const h = setup("granted", { pauseFailure: true });
    const session = await h.adapter.openSession(request);
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("stops every track and repeats a sanitized failure when listener removal and one track stop throw", async () => {
    const h = setup("granted", { listenerRemovalFailure: true, trackStopFailure: true, secondTrack: true });
    const opened = await h.port.open(request, new AbortController().signal);
    const close = () => Promise.resolve(opened.stopTracks());
    await expect(close()).rejects.toThrow("camera stream cleanup failed");
    expect(h.counts().stops).toBe(2);
    await expect(close()).rejects.toThrow("camera stream cleanup failed");
    expect(h.counts().stops).toBe(2);
  });

  it("reports failed host track cleanup through explicit session close and repeated close", async () => {
    const h = setup("granted", { trackStopFailure: true });
    const session = await h.adapter.openSession(request);
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts().stops).toBe(1);
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts().stops).toBe(1);
  });

  it("preserves a primary permission failure when host cleanup also fails", async () => {
    const h = setup("granted", { trackStopFailure: true });
    const session = await h.adapter.openSession(request);
    h.revoke();
    await expectCode(session.nextFrame(), "PERMISSION_DENIED");
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts().stops).toBe(1);
  });

  it("attempts all stream tracks when exact-source startup cleanup encounters a stop failure", async () => {
    const h = setup("granted", { deviceId: "different-device", trackStopFailure: true, secondTrack: true });
    await expectCode(h.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    await expect(h.port.open(request, new AbortController().signal)).rejects.toThrow("already in use");
    expect(h.counts().opens).toBe(1);
    expect(h.counts().stops).toBe(2);
  });

  it("keeps the camera reserved after failed cleanup during muted startup", async () => {
    const h = setup("granted", { initiallyMuted: true, trackStopFailure: true });
    await expectCode(h.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    await expect(h.port.open(request, new AbortController().signal)).rejects.toThrow("already in use");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("tries video tracks on late cancellation and fences incomplete enumeration", async () => {
    const h = setup("granted", { pendingOpen: true, getTracksFailure: true });
    const controller = new AbortController();
    const opening = h.port.open(request, controller.signal);
    await h.deviceOpenStarted;
    controller.abort();
    h.resolveOpen();
    await expect(opening).rejects.toMatchObject({ name: "AbortError" });
    await expect(h.port.open(request, new AbortController().signal)).rejects.toThrow("already in use");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("stops every opened track when the post-open source revision lookup throws", async () => {
    const h = setup("granted", { sourceVersionThrowsOnSecond: true, secondTrack: true });
    await expectCode(h.adapter.openSession(request), "DEVICE_UNAVAILABLE");
    expect(h.counts().stops).toBe(2);
    expect(h.details().plays).toBe(0);
    const next = await h.port.open(request, new AbortController().signal);
    await next.stopTracks();
    expect(h.counts()).toMatchObject({ opens: 2, stops: 4 });
  });

  it("stops the known video track when stream track enumeration fails during close", async () => {
    const h = setup("granted", { getTracksFailure: true });
    const session = await h.adapter.openSession(request);
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts().stops).toBe(1);
  });

  it("attempts track cleanup even when the session permission listener cannot detach", async () => {
    const h = setup("granted", { consentUnsubscribeFailure: true });
    const session = await h.adapter.openSession(request);
    await expect(session.close()).rejects.toThrow("camera session cleanup failed");
    expect(h.counts().stops).toBe(1);
  });

  it("contains cleanup failures from the ended event callback and reports them on close", async () => {
    const h = setup("granted", { trackStopFailure: true });
    const opened = await h.port.open(request, new AbortController().signal);
    expect(() => h.unplug()).not.toThrow();
    await expect(Promise.resolve(opened.stopTracks())).rejects.toThrow("camera stream cleanup failed");
    expect(h.counts().stops).toBe(1);
  });

  it("stops a stream that resolves after session cancellation without creating media elements or returning a frame", async () => {
    const h = setup("granted", { pendingOpen: true });
    const opening = h.adapter.openSession(request);
    const rejected = expectCode(opening, "SESSION_CLOSED");
    await h.deviceOpenStarted;
    await h.adapter.close();
    h.resolveOpen();
    await rejected;
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.details()).toEqual({ plays: 0, creates: 0 });
  });

  it("does not report a live track that ended while reading browser permission", async () => {
    const h = setup();
    const session = await h.adapter.openSession(request);
    const indicator = h.port.readIndicator("camera");
    h.unplug();
    expect(await indicator).toMatchObject({ trackObservation: { selectedTrack: { readyState: "ended" } } });
    await session.close();
  });

  it("releases an idle camera stream as soon as the browser reports device removal", async () => {
    const h = setup();
    const session = await h.adapter.openSession(request);
    h.unplug();
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("fails device startup when the camera is unplugged while playback is pending", async () => {
    const h = setup("granted", { pendingPlay: true });
    const opening = h.adapter.openSession(request);
    const rejected = expectCode(opening, "DEVICE_UNAVAILABLE");
    while (!h.details().plays) await new Promise((resolve) => setTimeout(resolve, 0));
    h.unplug();
    await rejected;
    // The failed startup must not rely on playback ever settling.
    h.resolvePlay();
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.details()).toEqual({ plays: 1, creates: 2 });
  });

  it("releases an idle camera when denial preceded the subscription callback", async () => {
    const h = setup("granted", { pendingPermissionSubscription: true });
    const session = await h.adapter.openSession(request);
    expect(h.permissionListenerCount()).toBe(0);
    h.revoke();
    h.resolvePermissionSubscription();
    await expect.poll(() => h.counts().stops).toBe(1);
    await expectCode(session.nextFrame(), "PERMISSION_DENIED");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.permissionListenerCount()).toBe(0);
  });

  it("rechecks host permission after device startup while the permission listener is still installing", async () => {
    const h = setup("granted", { pendingOpen: true, pendingPermissionSubscription: true });
    const opening = h.adapter.openSession(request);
    const rejected = expectCode(opening, "PERMISSION_DENIED");
    await h.deviceOpenStarted;
    h.revoke();
    h.resolvePermissionSubscription();
    h.resolveOpen();
    await rejected;
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });

  it("stops a stream when permission is revoked while browser playback startup is pending", async () => {
    const h = setup("granted", { pendingPlay: true });
    const opening = h.adapter.openSession(request);
    const rejected = expectCode(opening, "PERMISSION_DENIED");
    while (!h.details().plays) await new Promise((resolve) => setTimeout(resolve, 0));
    // Wait until the browser permission listener is installed before revoking.
    while (!h.permissionListenerCount()) await new Promise((resolve) => setTimeout(resolve, 0));
    h.revoke();
    await rejected;
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
    expect(h.details()).toEqual({ plays: 1, creates: 2 });
    // The abandoned host play promise can settle later without reopening capture.
    h.resolvePlay();
  });

  it("does not return bytes produced after permission revocation and tears down capture", async () => {
    let finish!: (blob: Blob) => void;
    const h = setup("granted", { frame: (done) => { finish = done; } });
    const session = await h.adapter.openSession(request);
    const pending = session.nextFrame();
    const rejected = expectCode(pending, "PERMISSION_DENIED");
    while (!finish) await new Promise((resolve) => setTimeout(resolve, 0));
    h.revoke();
    finish(new Blob([new Uint8Array([9])], { type: "image/jpeg" }));
    await rejected;
    expect(h.counts().stops).toBe(1);
  });

  it("cancels reads after session close without releasing a late frame", async () => {
    let finish!: (blob: Blob) => void;
    const h = setup("granted", { frame: (done) => { finish = done; } });
    const session = await h.adapter.openSession(request);
    const pending = session.nextFrame();
    const rejected = expectCode(pending, "SESSION_CLOSED");
    while (!finish) await new Promise((resolve) => setTimeout(resolve, 0));
    await session.close();
    finish(new Blob([new Uint8Array([8])], { type: "image/jpeg" }));
    await rejected;
    expect(h.counts().stops).toBe(1);
  });

  it("rejects frames larger than the configured browser-host byte bound", async () => {
    const h = setup("granted", { maxFrameBytes: 2 });
    const session = await h.adapter.openSession(request);
    await expect(session.nextFrame()).rejects.toMatchObject({ name: "CameraCaptureError" });
    expect(h.counts().reads).toBe(1);
    expect(h.counts().stops).toBe(1);
  });

  it("checks converted frame bytes against the host bound even when Blob.size disagrees", async () => {
    const h = setup("granted", { maxFrameBytes: 2, frame: (done) => done({
      type: "image/jpeg",
      size: 1,
      arrayBuffer: async () => new Uint8Array([1, 2, 3]).buffer,
    } as Blob) });
    const session = await h.adapter.openSession(request);

    await expect(session.nextFrame()).rejects.toMatchObject({ name: "CameraCaptureError" });
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });
  });

  it("stops a camera whose live frame size drifts from the bound source profile", async () => {
    const h = setup("granted");
    const session = await h.adapter.openSession(request);
    expect(await session.nextFrame()).not.toBeNull();
    expect(h.counts()).toEqual({ opens: 1, stops: 0, reads: 1, draws: 1 });

    h.resize(3, 2); // A different, individually admissible frame size must not inherit the old profile.
    await expectCode(session.nextFrame(), "DEVICE_UNAVAILABLE");
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 1, draws: 1 });
    await session.close();
    expect(h.counts().stops).toBe(1);
  });

  it("rejects oversized dimensions before canvas allocation, drawing or encoding", async () => {
    const h = setup("granted", { videoWidth: 4_097, videoHeight: 2 });
    const session = await h.adapter.openSession(request);
    await expect(session.nextFrame()).rejects.toMatchObject({ name: "CameraCaptureError" });
    expect(h.counts()).toEqual({ opens: 1, stops: 1, reads: 0, draws: 0 });
  });
});
