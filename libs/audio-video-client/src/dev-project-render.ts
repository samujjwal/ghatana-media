/** Public loopback-only client for exact-project-version render preview. */
import {
  MediaDevOnlyRenderExportClient,
  type DevRenderRequest,
  type DevRenderResult,
} from "./dev-render-export.js";
import type { CanonicalFinalRenderJobReadback } from "./canonical-operations.js";
import type { MediaTransportConfig } from "./http-core.js";

export type {
  DevProjectRenderEncoding,
  DevProjectRenderLineage,
  DevRenderFormat,
  DevRenderRequest,
  DevRenderResult,
  DevRenderSourceVersion,
  DevStoryboardRenderBinding,
  DevStoryboardShotClipBinding,
} from "./dev-render-export.js";
export { MediaDevOnlyRenderResponseError } from "./dev-render-export.js";

export interface RecorderPlaybackBundleOptions {
  readonly maxVideoBytes?: number;
  readonly maxCaptionBytes?: number;
  readonly signal?: AbortSignal;
}

export interface RecorderPlaybackBundle {
  readonly video: Uint8Array;
  readonly captions?: Uint8Array;
}

/**
 * Accesses the local DEV_ONLY project-render routes through the same authenticated transport as the Media SDK.
 * Render results retain exact project, revision, timeline and opaque source/output artifact-version references.
 * Content reads name the opaque version separately from its SHA-256 ETag, then verify registered size, MIME type,
 * and digest before returning bytes.
 * This adapter is deliberately loopback-only and does not imply production admission or delivery.
 */
export class MediaDevOnlyProjectRenderClient {
  private readonly client: MediaDevOnlyRenderExportClient;

  public constructor(config: MediaTransportConfig) {
    this.client = new MediaDevOnlyRenderExportClient(config);
  }

  public renderProject(projectId: string, request: DevRenderRequest, signal?: AbortSignal): Promise<DevRenderResult> {
    return this.client.renderProject(projectId, request, signal);
  }

  public getRender(projectId: string, renderId: string, signal?: AbortSignal): Promise<DevRenderResult> {
    return this.client.getRender(projectId, renderId, signal);
  }

  public readRenderContent(render: DevRenderResult, maxBytes?: number, signal?: AbortSignal): Promise<Uint8Array> {
    return this.client.readRenderContent(render, maxBytes, signal);
  }

  /** Reads the exact registered primary MP4 from a published recorder job through the loopback host. */
  public readRecorderPlayback(
    readback: CanonicalFinalRenderJobReadback, maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array> {
    return this.client.readRecorderPlayback(readback, maxBytes, signal);
  }

  /** Reads the published WebVTT companion, or returns undefined when the recording has none. */
  public readRecorderCaption(
    readback: CanonicalFinalRenderJobReadback, maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array | undefined> {
    return this.client.readRecorderCaption(readback, maxBytes, signal);
  }

  /** Returns playback bytes only after the primary recording and its published companion have both verified. */
  public async readRecorderPlaybackBundle(
    readback: CanonicalFinalRenderJobReadback, options: RecorderPlaybackBundleOptions = {},
  ): Promise<RecorderPlaybackBundle> {
    const [video, captions] = await Promise.all([
      this.readRecorderPlayback(readback, options.maxVideoBytes, options.signal),
      this.readRecorderCaption(readback, options.maxCaptionBytes, options.signal),
    ]);
    return captions === undefined ? { video } : { video, captions };
  }

  /** Reads the exact J-18 MP4 and its required WebVTT companion as one verified playback bundle. */
  public readJ18MultitrackPlaybackBundle(
    readback: CanonicalFinalRenderJobReadback, options: RecorderPlaybackBundleOptions = {},
  ): Promise<{ readonly video: Uint8Array; readonly captions: Uint8Array }> {
    return this.client.readJ18MultitrackPlaybackBundle(readback, options);
  }
}
