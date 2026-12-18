import React from "react";
import type { DevProject, DevProjectRevision, DevRationalTime, DevTimelineClip } from "@audio-video/client/dev-project-timeline";
import type { DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import type { DevProjectOutputsPort } from "@audio-video/ui/screens";

const MAX_PREVIEW_BYTES = 8 * 1024 * 1024;
const PREVIEW_TYPES = new Set(["video/mp4", "video/webm", "audio/mpeg", "audio/wav", "audio/x-wav", "audio/ogg", "image/png", "image/jpeg", "image/webp"]);
type Fraction = { readonly n: bigint; readonly d: bigint };
const time = (t: DevRationalTime): Fraction => ({ n: BigInt(t.ticks) * BigInt(t.rateDenominator), d: BigInt(t.rateNumerator) });
const add = (a: Fraction, b: Fraction): Fraction => ({ n: a.n * b.d + b.n * a.d, d: a.d * b.d });
const compare = (a: Fraction, b: Fraction): bigint => a.n * b.d - b.n * a.d;
const seconds = (t: DevRationalTime): number => {
  const value = time(t);
  return Number(value.n / value.d) + Number(value.n % value.d) / Number(value.d);
};
const percent = (value: Fraction, total: Fraction): number => total.n === 0n ? 0
  : Number(value.n * total.d * 1_000_000n / (value.d * total.n)) / 10_000;
const labelTime = (t: DevRationalTime): string => `${t.ticks} ticks at ${t.rateNumerator}/${t.rateDenominator} Hz`;
const baseType = (value: string): string => value.split(";", 1)[0]!.trim().toLowerCase();

interface Props {
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly client: DevProjectTimelineWorkspacePort;
  readonly outputs: DevProjectOutputsPort;
  readonly tenantId: string;
  readonly principalId: string;
}

/** The graph is the exact observed revision. Playback reads a single source version. */
export function ProjectTimelinePreview(props: Props): React.ReactElement {
  const { project, revision, client, outputs, tenantId, principalId } = props;
  const [timelineId, setTimelineId] = React.useState(revision.timelines[0]?.graph.timelineId ?? "");
  const timeline = revision.timelines.find((item) => item.graph.timelineId === timelineId) ?? revision.timelines[0];
  const [clipId, setClipId] = React.useState("");
  const clip = timeline?.graph.clips.find((item) => item.clipId === clipId);
  const [preview, setPreview] = React.useState<{ url: string; type: string } | null>(null);
  const [message, setMessage] = React.useState("");
  const generation = React.useRef(0);
  const objectUrl = React.useRef<string | null>(null);
  const clearPreview = React.useCallback(() => {
    generation.current += 1;
    if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
    objectUrl.current = null;
    setPreview(null);
    setMessage("");
  }, []);
  React.useEffect(() => {
    clearPreview();
    return () => {
      generation.current += 1;
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
      objectUrl.current = null;
    };
  }, [clearPreview, client, outputs, project.projectId, revision.revisionId, tenantId, principalId]);

  const load = async (selected: DevTimelineClip): Promise<void> => {
    if (!outputs.readArtifactContent) return;
    clearPreview();
    const request = generation.current;
    setMessage("Reading the exact source version…");
    try {
      const artifact = await client.getProjectSourceArtifact(project.projectId, selected.source.artifactId);
      if (generation.current !== request) return;
      if (artifact.scope !== "DEV_ONLY" || artifact.tenantId !== tenantId || artifact.principalId !== principalId
        || artifact.projectId !== project.projectId || artifact.artifactId !== selected.source.artifactId
        || artifact.artifactVersionId !== selected.source.artifactVersionId || !/^[a-f0-9]{64}$/u.test(artifact.sha256)) {
        throw new Error("The source metadata does not match this project and clip version.");
      }
      const type = baseType(artifact.contentType);
      if (!PREVIEW_TYPES.has(type) || !Number.isSafeInteger(artifact.sizeBytes) || artifact.sizeBytes < 1 || artifact.sizeBytes > MAX_PREVIEW_BYTES) {
        throw new Error("This source type or size is outside the preview limit of 8 MiB.");
      }
      const result = await outputs.readArtifactContent({ artifactId: artifact.artifactId,
        artifactVersionId: artifact.artifactVersionId, sha256: artifact.sha256, maxBytes: MAX_PREVIEW_BYTES });
      if (generation.current !== request) return;
      if (result.status !== 200 || result.bytes.byteLength !== artifact.sizeBytes || !result.contentType
        || baseType(result.contentType) !== type || !globalThis.crypto?.subtle) throw new Error("Source content could not be verified.");
      const bytes = new Uint8Array(result.bytes.byteLength);
      bytes.set(result.bytes);
      const digest = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes.buffer)),
        (byte) => byte.toString(16).padStart(2, "0")).join("");
      if (generation.current !== request) return;
      if (digest !== artifact.sha256) throw new Error("Source content digest did not match the registered version.");
      const url = URL.createObjectURL(new Blob([bytes.buffer], { type }));
      objectUrl.current = url;
      setPreview({ url, type });
      setMessage("Verified source preview. Timeline edits and render effects are not applied here.");
    } catch (error) {
      if (generation.current === request) setMessage(error instanceof Error ? error.message : "Source preview could not be confirmed.");
    }
  };

  let end: Fraction = { n: 0n, d: 1n };
  for (const item of timeline?.graph.clips ?? []) {
    const candidate = add(time(item.storyStart), time(item.storyDuration));
    if (compare(candidate, end) > 0n) end = candidate;
  }
  const setMediaStart = (media: HTMLMediaElement): void => {
    if (clip) media.currentTime = Math.min(seconds(clip.sourceIn), Number.isFinite(media.duration) ? media.duration : seconds(clip.sourceIn));
  };
  const limitMedia = (media: HTMLMediaElement): void => {
    if (!clip) return;
    const stop = seconds(clip.sourceOut);
    if (media.currentTime >= stop) { media.pause(); media.currentTime = stop; }
  };
  const mediaProps = { controls: true, src: preview?.url, preload: "metadata" as const,
    onLoadedMetadata: (event: React.SyntheticEvent<HTMLMediaElement>) => setMediaStart(event.currentTarget),
    onTimeUpdate: (event: React.SyntheticEvent<HTMLMediaElement>) => limitMedia(event.currentTarget),
    onSeeking: (event: React.SyntheticEvent<HTMLMediaElement>) => {
      if (clip && event.currentTarget.currentTime < seconds(clip.sourceIn)) event.currentTarget.currentTime = seconds(clip.sourceIn);
      limitMedia(event.currentTarget);
    } };

  return <section className="media-studio-project-tool media-studio-timeline-preview" aria-label="Project timeline overview">
    <h3>Timeline overview</h3>
    <p>Project revision <code>{revision.revisionId}</code>. Select a clip to inspect its source and timing.</p>
    {revision.timelines.length === 0 ? <p>No timelines in this revision.</p> : <>
      <label>Timeline <select value={timeline?.graph.timelineId ?? ""} onChange={(event) => {
        clearPreview(); setClipId(""); setTimelineId(event.currentTarget.value);
      }}>{revision.timelines.map((item) => <option key={item.graph.timelineId} value={item.graph.timelineId}>{item.graph.timelineId}</option>)}</select></label>
      <p>Timeline version <code>{timeline?.semanticVersionId}</code></p>
      <div className="media-studio-timeline-tracks">{[...(timeline?.graph.tracks ?? [])]
        .sort((a, b) => a.sceneId.localeCompare(b.sceneId) || a.order - b.order)
        .map((track) => <section key={track.trackId} aria-label={`Track ${track.trackId}`}>
          <h4>{track.kind} · {track.trackId} · scene {track.sceneId}</h4>
          <ul>{(timeline?.graph.clips ?? []).filter((item) => item.trackId === track.trackId).map((item) => {
            const left = percent(time(item.storyStart), end);
            const width = percent(time(item.storyDuration), end);
            return <li key={item.clipId}><button type="button" aria-pressed={clipId === item.clipId} onClick={() => {
              clearPreview(); setClipId(item.clipId);
            }}><span className="media-studio-timeline-bar" aria-hidden="true"><span style={{ marginInlineStart: `${left}%`, width: `${Math.min(width, 100 - left)}%` }} /></span>
              {item.clipId} · {labelTime(item.storyStart)} · {labelTime(item.storyDuration)}</button></li>;
          })}</ul>
        </section>)}</div>
      {clip && <section aria-label="Selected clip preview">
        <h4>Clip {clip.clipId}</h4>
        <p>Source <code>{clip.source.artifactId}@{clip.source.artifactVersionId}</code></p>
        <p>Source range {labelTime(clip.sourceIn)} to {labelTime(clip.sourceOut)}.</p>
        {outputs.readArtifactContent ? <button type="button" onClick={() => void load(clip)}>Load verified source preview</button>
          : <p>Source preview is unavailable from this host.</p>}
        <p role="status" aria-live="polite">{message}</p>
        {preview && (preview.type.startsWith("video/") ? <video {...mediaProps} aria-label="Selected source video" />
          : preview.type.startsWith("audio/") ? <audio {...mediaProps} aria-label="Selected source audio" />
          : <img src={preview.url} alt={`Source for clip ${clip.clipId}`} />)}
      </section>}
    </>}
  </section>;
}
