import { DevContentError, DevVoiceHostError, parseVoiceSynthesisView, readVerifiedContent, voicePcmSampleCount } from "@audio-video/ui/screens";
import type {
  DevVoiceHostResponse, DevVoiceSynthesisPort, DevVoiceTimelinePlacement, DevVoiceTimelineRequest,
} from "@audio-video/ui/screens";
import { MediaDevProjectTimelineClient, MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type { DevProjectRevision, DevRationalTime, DevTimelineClip } from "@audio-video/client/dev-project-timeline";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { readVoiceStream, requireVoiceStreamWav } from "./dev-voice-synthesis-stream";

export const VOICE_TIMELINE_ID = "timeline-main";
export const VOICE_SCENE_ID = "scene-voice";
export const VOICE_TRACK_ID = "audio-voice";
/** Both source and story use the exact PCM sample clock for voice placement. */
const SAMPLE_RATE = 24_000;
const TIMELINE_CLIP_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

const time = (ticks: number, clock: DevRationalTime["clock"]): DevRationalTime =>
  ({ ticks: String(ticks), rateNumerator: String(SAMPLE_RATE), rateDenominator: "1", clock });

/** Convert existing exact timeline times to samples, including older 24fps placements. */
function sampleTick(value: DevRationalTime, clock: DevRationalTime["clock"]): number {
  if (value.clock !== clock || !/^(0|[1-9]\d*)$/u.test(value.ticks)
    || !/^[1-9]\d*$/u.test(value.rateNumerator) || !/^[1-9]\d*$/u.test(value.rateDenominator)) {
    throw new DevVoiceHostError("REVISION_CONFLICT", 409, "The timeline no longer uses the expected voice clock.");
  }
  const numerator = BigInt(value.ticks) * BigInt(SAMPLE_RATE) * BigInt(value.rateDenominator);
  const denominator = BigInt(value.rateNumerator);
  const ticks = numerator / denominator;
  if (numerator % denominator !== 0n || ticks > BigInt(Number.MAX_SAFE_INTEGER)) {
    throw new DevVoiceHostError("REVISION_CONFLICT", 409, "The timeline time is not an exact voice sample boundary.");
  }
  return Number(ticks);
}

function exactVoicePlacement(revision: DevProjectRevision, request: DevVoiceTimelineRequest, ticks: number, start?: number): void {
  const snapshots = revision.timelines.filter(({ graph }) => graph.timelineId === VOICE_TIMELINE_ID);
  const graph = snapshots[0]?.graph;
  const clips = graph?.clips.filter((clip) => clip.clipId === request.clipId);
  const clip = clips?.[0];
  const tracks = graph?.tracks.filter((track) => track.trackId === VOICE_TRACK_ID);
  const storyStart = clip && sampleTick(clip.storyStart, "STORY");
  if (snapshots.length !== 1 || graph?.scenes.filter((scene) => scene.sceneId === VOICE_SCENE_ID).length !== 1
    || tracks?.length !== 1 || tracks[0]?.kind !== "AUDIO"
    || tracks[0].sceneId !== VOICE_SCENE_ID || clips?.length !== 1 || !clip
    || clip.trackId !== VOICE_TRACK_ID || clip.sceneId !== VOICE_SCENE_ID
    || clip.source.artifactId !== request.artifactId || clip.source.artifactVersionId !== request.artifactVersionId
    || clip.fileNarrationSource || clip.registeredCreditSource
    || sampleTick(clip.sourceIn, "SOURCE_PRESENTATION") !== 0
    || sampleTick(clip.sourceOut, "SOURCE_PRESENTATION") !== ticks
    || sampleTick(clip.storyDuration, "STORY") !== ticks
    || (start !== undefined && storyStart !== start)) {
    throw new DevVoiceHostError("REVISION_CONFLICT", 409,
      "The saved revision does not contain this exact voice version, audio track and timing.");
  }
}

/** A clip identity scopes one deterministic idempotency key per timeline edit. */
async function timelineEditRequestId(clipId: string): Promise<string> {
  if (!TIMELINE_CLIP_ID.test(clipId)) {
    throw new DevVoiceHostError("INVALID_REQUEST", 0, "The synthesized clip identity is invalid or exceeds 128 characters.");
  }
  const digest = await globalThis.crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(`media.dev.voice.timeline:edit:${clipId}`),
  );
  const hex = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
  return `voice-timeline-edit:${hex}`;
}

/**
 * Loopback fetch adapter for the DEV_ONLY speech routes plus the project timeline that "Add to timeline" writes.
 * The token is read from page memory per call and never stored. A mutation whose outcome cannot be observed is
 * status 0 / OUTCOME_UNKNOWN so the UI retries the same requestId. The first placement creates one project with an
 * audio track; later placements append to that same project at its current head and are idempotent by clip id.
 */
export function createDevVoiceSynthesisClient(options: {
  readonly origin: string;
  readonly bearerToken: () => string | Promise<string>;
  readonly fetch?: typeof fetch;
}): DevVoiceSynthesisPort & { readonly projectId: () => string | null } {
  const fetcher = options.fetch ?? fetch;
  const readArtifactContent = createDevArtifactContentClient(options);
  const timeline = new MediaDevProjectTimelineClient({
    baseUrl: options.origin, bearerToken: options.bearerToken, fetch: fetcher as typeof fetch,
  });
  let projectId: string | null = null;
  const randomId = (): string => (globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(36)}${Math.random().toString(36).slice(2)}`);
  // One project and timeline belong to this client instance. Keep these keys
  // in the closure so an ambiguous response retries the same mutation identity.
  const projectCreateRequestId = `voice-project-${randomId()}`;
  const timelineCreateRequestId = `voice-timeline-${randomId()}`;

  async function call(method: "GET" | "POST", path: string, body: unknown, mutating: boolean): Promise<DevVoiceHostResponse> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevVoiceHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    let response: Response;
    try {
      response = await fetcher.call(globalThis, `${options.origin}${path}`, {
        method, credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
    } catch {
      throw new DevVoiceHostError(mutating ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The local Media host did not return a response.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      throw new DevVoiceHostError(mutating ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
    if (response.ok) return { status: response.status, body: parsed };
    const error = (parsed as { error?: { code?: unknown; message?: unknown; details?: unknown } } | null)?.error;
    const code = typeof error?.code === "string" && error.code ? error.code : "HTTP_ERROR";
    const message = typeof error?.message === "string" && error.message ? error.message : "The local Media request failed.";
    const details = error?.details && typeof error.details === "object" ? error.details as Record<string, unknown> : undefined;
    throw new DevVoiceHostError(code, response.status, message, details);
  }

  async function streamSynthesize(request: Parameters<DevVoiceSynthesisPort["synthesize"]>[0],
                                  onProgress: (samples: number) => void, replayOnly = false): Promise<DevVoiceHostResponse> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevVoiceHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    let response: Response;
    try {
      response = await fetcher.call(globalThis, `${options.origin}/dev/v1/speech/syntheses/stream${replayOnly ? "/replay" : ""}`, {
        method: "POST", credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${token}`, Accept: "application/x-ndjson", "Content-Type": "application/json" },
        body: JSON.stringify(request),
      });
    } catch {
      throw new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "The voice stream did not return a response. Retry the same request.");
    }
    if (!response.ok) {
      const body = await response.json().catch(() => null) as { error?: { code?: unknown; message?: unknown } } | null;
      throw new DevVoiceHostError(typeof body?.error?.code === "string" ? body.error.code : "HTTP_ERROR",
        response.status, typeof body?.error?.message === "string" ? body.error.message : "The voice stream was refused.");
    }
    const stream = await readVoiceStream(response, onProgress);
    try {
      const saved = await call("GET", `/dev/v1/speech/outputs/${encodeURIComponent(stream.artifactId)}?versionId=${encodeURIComponent(stream.artifactVersionId)}`, undefined, false);
      const view = parseVoiceSynthesisView(saved, stream.artifactId);
      if (view.artifact.artifactVersionId !== stream.artifactVersionId || view.artifact.sha256 !== stream.sha256
        || view.sampleRate !== 24_000 || view.durationMillis !== Math.floor(stream.sampleCount * 1000 / 24_000)) {
        throw new Error("The stream receipt does not match the saved output.");
      }
      const content = await readVerifiedContent({ readArtifactContent }, view.artifact);
      requireVoiceStreamWav(stream, content.bytes);
      // The final stream event identifies whether this request created or replayed the output.
      return { status: stream.replayed ? 200 : 201, body: { ...(saved.body as Record<string, unknown>), replayed: stream.replayed } };
    } catch {
      throw new DevVoiceHostError("OUTCOME_UNKNOWN", 0, "The registered voice output could not be reconciled with the stream. Retry the same request.");
    }
  }

  // The timeline graph stores an artifact/version reference. Resolve the speech
  // record before using its duration or claiming that a saved clip matches it.
  // This is a provenance check only. The timeline service still authorizes edits.
  async function verifySpeechSource(request: DevVoiceTimelineRequest): Promise<number> {
    if (!TIMELINE_CLIP_ID.test(request.artifactId)) {
      throw new DevVoiceHostError("INVALID_REQUEST", 400, "The voice artifact identity is invalid.");
    }
    const response = await call("GET", `/dev/v1/speech/outputs/${encodeURIComponent(request.artifactId)}?versionId=${encodeURIComponent(request.artifactVersionId)}`, undefined, false);
    const view = parseVoiceSynthesisView(response, request.artifactId);
    if (view.artifact.artifactVersionId !== request.artifactVersionId || view.artifact.sha256 !== request.sha256
      || view.durationMillis !== request.durationMillis || view.sampleRate !== request.sampleRate) {
      throw new DevVoiceHostError("REVISION_CONFLICT", 409,
        "The requested voice version, digest or audio timing differs from the registered speech output.");
    }
    let content;
    try {
      content = await readVerifiedContent({ readArtifactContent }, view.artifact);
    } catch (error) {
      if (error instanceof DevContentError) throw new DevVoiceHostError(error.code, error.status, error.message);
      throw new DevVoiceHostError("SOURCE_AUDIO_UNAVAILABLE", 503, "The exact registered voice audio could not be verified.");
    }
    const samples = voicePcmSampleCount(content.bytes, request.sampleRate);
    if (samples === null) throw new DevVoiceHostError("INVALID_SOURCE_AUDIO", 422,
      "The registered voice is not a complete mono 16-bit PCM WAV at the declared sample rate.");
    if (Math.floor(samples * 1000 / request.sampleRate) !== request.durationMillis) {
      throw new DevVoiceHostError("REVISION_CONFLICT", 409, "The registered WAV duration differs from its speech lineage.");
    }
    return samples;
  }

  async function readTimelinePlacement(request: DevVoiceTimelineRequest, targetProject: string,
                                       revisionId: string): Promise<DevVoiceTimelinePlacement> {
    try {
      const ticks = await verifySpeechSource(request);
      const context = await timeline.getContext();
      const { revision } = await timeline.getRevision(targetProject, revisionId);
      if (revision.tenantId !== context.tenantId || revision.projectId !== targetProject || revision.revisionId !== revisionId) {
        throw new DevVoiceHostError("REVISION_CONFLICT", 409, "The saved revision is outside this project or tenant.");
      }
      exactVoicePlacement(revision, request, ticks);
      return { projectId: targetProject, timelineId: VOICE_TIMELINE_ID, revisionId,
        clipId: request.clipId, trackId: VOICE_TRACK_ID, observedOnly: true };
    } catch (error) {
      if (error instanceof MediaDevProjectTimelineError) {
        throw new DevVoiceHostError(error.code, error.status, error.message);
      }
      throw error;
    }
  }

  async function confirmEdit(request: DevVoiceTimelineRequest, receipt: DevProjectRevision,
                             start: number, ticks: number): Promise<DevVoiceTimelinePlacement> {
    const { projectId: targetProject, revisionId } = receipt;
    try {
      const { revision } = await timeline.getRevision(targetProject, revisionId);
      if (revision.tenantId !== receipt.tenantId || revision.projectId !== targetProject
        || revision.revisionId !== revisionId || revision.parentRevisionId !== receipt.parentRevisionId
        || revision.timelines.find(({ graph }) => graph.timelineId === VOICE_TIMELINE_ID)?.semanticVersionId
          !== receipt.timelines.find(({ graph }) => graph.timelineId === VOICE_TIMELINE_ID)?.semanticVersionId) {
        throw new Error("Revision identity changed");
      }
      exactVoicePlacement(revision, request, ticks, start);
      return { projectId: targetProject, timelineId: VOICE_TIMELINE_ID, revisionId,
        clipId: request.clipId, trackId: VOICE_TRACK_ID };
    } catch {
      throw new DevVoiceHostError("OUTCOME_UNKNOWN", 0,
        `The edit was acknowledged but could not be verified. Check project ${targetProject}, revision ${revisionId}.`);
    }
  }

  async function addToTimeline(request: DevVoiceTimelineRequest): Promise<DevVoiceTimelinePlacement> {
    try {
      const timelineEditId = await timelineEditRequestId(request.clipId);
      const ticks = await verifySpeechSource(request);
      const clipFor = (start: number): DevTimelineClip => ({
        clipId: request.clipId, sceneId: VOICE_SCENE_ID, trackId: VOICE_TRACK_ID,
        source: { artifactId: request.artifactId, artifactVersionId: request.artifactVersionId },
        sourceIn: time(0, "SOURCE_PRESENTATION"), sourceOut: time(ticks, "SOURCE_PRESENTATION"),
        storyStart: time(start, "STORY"), storyDuration: time(ticks, "STORY"),
      });
      if (projectId === null) {
        const context = await timeline.getContext();
        const created = await timeline.createProject({
          selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
          title: "Voice synthesis", requestId: projectCreateRequestId,
        });
        const withTimeline = await timeline.createTimeline(created.project.projectId, {
          expectedHeadRevisionId: created.initialRevision.revisionId, timelineId: VOICE_TIMELINE_ID,
          requestId: timelineCreateRequestId,
        });
        const edited = await timeline.editTimeline(created.project.projectId, VOICE_TIMELINE_ID, {
          expectedHeadRevisionId: withTimeline.revision.revisionId,
          requestId: timelineEditId,
          edits: [
            { type: "addScene", sceneId: VOICE_SCENE_ID, order: 0 },
            { type: "addTrack", trackId: VOICE_TRACK_ID, sceneId: VOICE_SCENE_ID, trackKind: "AUDIO", order: 0 },
            { type: "putClip", clip: clipFor(0) },
          ],
        });
        projectId = created.project.projectId;
        return await confirmEdit(request, edited.revision, 0, ticks);
      }
      const current = await timeline.getProject(projectId);
      const head = current.currentRevision.revisionId;
      const graph = current.currentRevision.timelines.find((candidate) => candidate.graph.timelineId === VOICE_TIMELINE_ID)?.graph;
      const existing = graph?.clips.find((clip) => clip.clipId === request.clipId);
      if (existing) {
        exactVoicePlacement(current.currentRevision, request, ticks);
        return await readTimelinePlacement(request, projectId, head);
      }
      let end = 0;
      for (const clip of graph?.clips ?? []) {
        if (clip.trackId === VOICE_TRACK_ID) {
          end = Math.max(end, sampleTick(clip.storyStart, "STORY") + sampleTick(clip.storyDuration, "STORY"));
        }
      }
      if (!Number.isSafeInteger(end + ticks)) {
        throw new DevVoiceHostError("REVISION_CONFLICT", 409, "The timeline duration exceeds the supported clock range.");
      }
      const edited = await timeline.editTimeline(projectId, VOICE_TIMELINE_ID, {
        expectedHeadRevisionId: head, requestId: timelineEditId,
        edits: [{ type: "putClip", clip: clipFor(end) }],
      });
      return await confirmEdit(request, edited.revision, end, ticks);
    } catch (error) {
      if (error instanceof MediaDevProjectTimelineError) {
        throw new DevVoiceHostError(error.code, error.status, error.message);
      }
      throw error;
    }
  }

  return {
    getCapabilities: () => call("GET", "/dev/v1/speech/capabilities", undefined, false),
    synthesize: (request) => call("POST", "/dev/v1/speech/syntheses", request, true),
    replaySynthesis: (request) => call("POST", "/dev/v1/speech/syntheses/replay", request, true),
    streamSynthesize: (request, onProgress) => streamSynthesize(request, onProgress),
    replayStreamSynthesis: (request, onProgress) => streamSynthesize(request, onProgress, true),
    readOutput: (id, versionId) => call("GET", `/dev/v1/speech/outputs/${encodeURIComponent(id)}${versionId ? `?versionId=${encodeURIComponent(versionId)}` : ""}`, undefined, false),
    readArtifactContent,
    addToTimeline,
    readTimelinePlacement,
    projectId: () => projectId,
  };
}
