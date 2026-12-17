import React from "react";
import { readSpatialGlb, type SpatialPreview } from "./spatialGlbPreview";
import { SpatialSkeletonPreview } from "./SpatialSkeletonPreview";
import {
  describeContentFailure, readVerifiedContent,
  type DevArtifactContentReader, type DigestFunction, type RegisteredArtifact, type VerifiedContent,
} from "./devArtifactContent";

export type DevContentKind = "gif" | "mp4" | "wav" | "glb" | "json" | "vtt";
const EXTENSION: Readonly<Record<DevContentKind, string>> = { gif: "gif", mp4: "mp4", wav: "wav", glb: "glb", json: "json", vtt: "vtt" };
const LABEL: Readonly<Record<DevContentKind, string>> = { gif: "GIF", mp4: "MP4", wav: "WAV", glb: "GLB", json: "JSON", vtt: "WebVTT" };

export interface DevVerifiedContentProps {
  readonly reader: DevArtifactContentReader | undefined;
  readonly artifact: RegisteredArtifact;
  readonly kind: DevContentKind;
  /** Optional human-facing identity for multiple versions shown together, such as source A and candidate B. */
  readonly displayName?: string;
  /** JSON and WebVTT are download-only. GLB preview supports the bounded skeletal profile. */
  readonly previewable?: boolean;
  readonly locked?: boolean;
  /** Test seam; defaults to the browser's SHA-256. */
  readonly digest?: DigestFunction;
  readonly maxBytes?: number;
  /** Host player for verified WAV bytes. The preview owns and revokes the object URL. */
  readonly renderWavPlayer?: (url: string, artifact: RegisteredArtifact) => React.ReactNode;
}

type Phase = "idle" | "loading" | "verified" | "failed";

/**
 * Preview and Download for one registered artifact version. The content is read with the bearer token in a header,
 * and is shown or saved only after its SHA-256 equals the registered one. Mount it keyed by artifact version.
 */
export function DevVerifiedContent({ reader, artifact, kind, displayName, previewable = kind !== "json" && kind !== "vtt", locked = false, digest, maxBytes, renderWavPlayer }: DevVerifiedContentProps): React.ReactElement {
  const [phase, setPhase] = React.useState<Phase>("idle");
  const [message, setMessage] = React.useState("Content not loaded.");
  const [failure, setFailure] = React.useState<string | null>(null);
  const [url, setUrl] = React.useState<string | null>(null);
  const [spatial, setSpatial] = React.useState<SpatialPreview | null>(null);
  const [previewError, setPreviewError] = React.useState<string | null>(null);
  const verified = React.useRef<VerifiedContent | null>(null);
  const urlRef = React.useRef<string | null>(null);
  const alive = React.useRef(true);
  React.useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; if (urlRef.current) { URL.revokeObjectURL(urlRef.current); urlRef.current = null; } };
  }, []);

  const verify = async (): Promise<VerifiedContent | null> => {
    if (verified.current) return verified.current;
    if (!reader) return null;
    setPhase("loading"); setFailure(null);
    setMessage(`Reading ${displayName ?? LABEL[kind]} ${artifact.artifactVersionId} and verifying its SHA-256…`);
    try {
      const content = await readVerifiedContent(reader, artifact, { ...(maxBytes === undefined ? {} : { maxBytes }), ...(digest ? { digest } : {}) });
      verified.current = content;
      return content;
    } catch (error) {
      verified.current = null;
      const shown = describeContentFailure(error);
      if (alive.current) { setPhase("failed"); setFailure(shown.code); setMessage(`${shown.code}: ${shown.text}`); }
      return null;
    }
  };

  const loadPreview = async (): Promise<void> => {
    if (phase === "loading") return;
    const content = await verify();
    if (!content || !alive.current) return;
    if (kind === "glb") {
      try {
        setSpatial(readSpatialGlb(content.bytes));
        setPreviewError(null);
        setPhase("verified");
        setMessage(`GLB bytes verified against the registered version: SHA-256 ${content.sha256} (${content.bytes.byteLength} bytes).`);
      } catch {
        setSpatial(null);
        setPreviewError("This GLB does not match the supported bounded skeletal profile. Download remains available.");
        setPhase("verified");
      }
      return;
    }
    if (!urlRef.current) {
      urlRef.current = URL.createObjectURL(new Blob([content.bytes as BlobPart], { type: content.contentType }));
      setUrl(urlRef.current);
    }
    setPhase("verified");
    setMessage(`${displayName ?? LABEL[kind]} bytes verified against the registered version: SHA-256 ${content.sha256} (${content.bytes.byteLength} bytes).`);
  };

  const download = async (): Promise<void> => {
    if (phase === "loading") return;
    const content = await verify();
    if (!content || !alive.current) return;
    const saveUrl = urlRef.current ?? URL.createObjectURL(new Blob([content.bytes as BlobPart], { type: content.contentType }));
    const anchor = document.createElement("a");
    anchor.href = saveUrl;
    anchor.download = `${artifact.artifactId}.${EXTENSION[kind]}`;
    anchor.rel = "noopener";
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
    if (!urlRef.current) setTimeout(() => URL.revokeObjectURL(saveUrl), 0);
    setPhase("verified");
    setMessage(`${displayName ?? LABEL[kind]} bytes verified against the registered version: SHA-256 ${content.sha256}. Saved ${artifact.artifactId}.${EXTENSION[kind]} (${content.bytes.byteLength} bytes).`);
  };

  const noun = LABEL[kind];
  const contentName = displayName ?? noun;
  return <section aria-label={`${contentName} content`} data-content-kind={kind} data-content-state={phase}>
    {!reader && <p role="note">This host exposes no DEV_ONLY content route to this page, so the {contentName} bytes cannot be previewed or saved here.</p>}
    {reader && <p>
      {previewable && <button type="button" onClick={() => void loadPreview()} disabled={locked || phase === "loading"}>Preview {contentName} (verify bytes first)</button>}
      <button type="button" onClick={() => void download()} disabled={locked || phase === "loading"}>Download {contentName}</button>
    </p>}
    {reader && <p role={phase === "failed" ? "alert" : "status"} aria-live="polite" aria-atomic="true" aria-busy={phase === "loading"}
      data-state={phase} data-failure={failure ?? undefined} className="dev-content-status">{message}</p>}
    {phase === "verified" && url && kind === "gif" && <img src={url} alt={`Preview of registered GIF ${artifact.artifactId}`} data-verified-preview="gif" />}
    {phase === "verified" && url && kind === "mp4" && <video src={url} controls preload="metadata" aria-label={`Preview of registered MP4 ${artifact.artifactId}`} data-verified-preview="mp4" />}
    {phase === "verified" && url && kind === "wav" && (renderWavPlayer ? renderWavPlayer(url, artifact)
      : <audio src={url} controls preload="metadata" aria-label={`Preview of ${contentName} ${artifact.artifactId}`} data-verified-preview="wav" />)}
    {previewError && <p role="alert">{previewError}</p>}
    {spatial && kind === "glb" && <SpatialSkeletonPreview model={spatial} />}
  </section>;
}
