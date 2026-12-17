import {
  DEV_CONTENT_MAX_BYTES, matchesRigGlbExport, readRigGlbDocument, readRigPreview, readVerifiedContent,
  type RegisteredArtifact, type RigPreview,
} from "@audio-video/ui/screens";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";

export interface StudioRigPreviewIdentity {
  readonly tenantId: string;
  readonly principalId: string;
  readonly workspaceId: string;
  readonly projectId: string;
  readonly revisionId: string;
}
export interface StudioRigPreviewResult {
  readonly renderId: string;
  readonly glb: RegisteredArtifact;
  readonly preview: RigPreview;
}

type Json = Record<string, unknown>;
const record = (value: unknown): Json | null =>
  value !== null && typeof value === "object" && !Array.isArray(value) ? value as Json : null;
const id = (value: unknown): value is string =>
  typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(value);
const digest = (value: unknown): value is string => typeof value === "string" && /^[0-9a-f]{64}$/u.test(value);
const invalid = (): never => { throw new Error("The rig output does not match this exact project revision."); };

function artifact(value: unknown, contentType: string): RegisteredArtifact {
  const a = record(value);
  if (!a || !id(a.artifactId) || !id(a.artifactVersionId)
    || /^(?:sha256:)?[0-9a-f]{64}$/iu.test(a.artifactVersionId) || !digest(a.sha256)
    || a.contentType !== contentType || !Number.isSafeInteger(a.sizeBytes) || Number(a.sizeBytes) <= 0
    || Number(a.sizeBytes) > DEV_CONTENT_MAX_BYTES) return invalid();
  return { artifactId: a.artifactId, artifactVersionId: a.artifactVersionId, sha256: a.sha256,
    contentType, sizeBytes: Number(a.sizeBytes) };
}
function sameRef(value: unknown, expected: RegisteredArtifact): boolean {
  const ref = record(value);
  return !!ref && ref.artifactId === expected.artifactId && ref.artifactVersionId === expected.artifactVersionId
    && ref.sha256 === expected.sha256;
}
function canonical(value: unknown): string {
  return JSON.stringify(value, (_, entry: unknown) => {
    const object = record(entry);
    return object ? Object.fromEntries(Object.keys(object).sort().map(key => [key, object[key]])) : entry;
  });
}

/** Read only the registered rig for the selected project revision. No preview is returned before byte verification. */
export function createStudioRigPreviewPort(options: StudioRigPreviewIdentity & {
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly fetcher?: typeof fetch;
  readonly signal?: AbortSignal;
}) {
  const baseFetch = options.fetcher ?? fetch;
  const fetcher: typeof fetch = (input, init) => baseFetch(input, { ...init, signal: options.signal ?? init?.signal });
  const headers = (token: string) => ({ Authorization: `Bearer ${token}`, "X-Tenant-ID": options.tenantId,
    Accept: "application/json" });
  async function identity(): Promise<string> {
    const token = (await options.getAccessToken())?.trim();
    if (!token || token.startsWith("Bearer ") || !options.tenantId || !options.principalId || !options.workspaceId
      || !options.projectId || !options.revisionId) throw new Error("A verified Studio identity is required.");
    const response = await fetcher("/dev/v1/context", { method: "GET", credentials: "omit", redirect: "error",
      cache: "no-store", mode: "same-origin", headers: headers(token) });
    const context = record(await response.json().catch(() => null));
    if (response.status !== 200 || context?.scope !== "DEV_ONLY" || context.tenantId !== options.tenantId
      || context.principalId !== options.principalId || context.selectedAuthorizedWorkspaceId !== options.workspaceId) {
      throw new Error("The host did not confirm the selected Studio identity.");
    }
    return token;
  }
  return {
    async load(renderId: string): Promise<StudioRigPreviewResult> {
      if (!id(renderId)) throw new Error("Enter a bounded rig render ID.");
      const token = await identity();
      const response = await fetcher(`/dev/v1/rigs/renders/${encodeURIComponent(renderId)}`, {
        method: "GET", credentials: "omit", redirect: "error", cache: "no-store", mode: "same-origin", headers: headers(token),
      });
      const result = record(await response.json().catch(() => null));
      const manifest = record(result?.manifest);
      const binding = record(manifest?.projectBinding);
      const exportInfo = record(manifest?.glbExport);
      if (response.status !== 200 || result?.schema !== "media.dev.rig-render.v1" || result.scope !== "DEV_ONLY"
        || result.renderId !== renderId || manifest?.schema !== "media.dev.rig-manifest.v1" || manifest.scope !== "DEV_ONLY"
        || binding?.scope !== "DEV_ONLY" || binding.tenantId !== options.tenantId || binding.projectId !== options.projectId
        || binding.revisionId !== options.revisionId || exportInfo?.projectBindingStatus !== "DEV_ONLY_EXACT_PROJECT_REVISION"
        || !digest(typeof binding.revisionDigest === "string" ? binding.revisionDigest.replace(/^sha256:/u, "") : null)
        || typeof binding.sourceProjectRevisionRef !== "string"
        || exportInfo.sourceProjectRevisionRef !== binding.sourceProjectRevisionRef) return invalid();
      const glb = artifact(result.glb, "model/gltf-binary");
      const manifestArtifact = artifact(result.manifestArtifact, "application/json");
      if (manifestArtifact.artifactId !== renderId || !sameRef(manifest.glb, glb)
        || exportInfo.bytes !== glb.sizeBytes) return invalid();
      const outputs = createMediaStudioDevProjectOutputsPort(token, options.tenantId, options.principalId, fetcher);
      const reader = outputs.readArtifactContent && { readArtifactContent: outputs.readArtifactContent };
      if (!reader) throw new Error("Verified artifact readback is unavailable.");
      const verifiedManifest = await readVerifiedContent(reader, manifestArtifact);
      const stored = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(verifiedManifest.bytes)) as unknown;
      if (canonical(stored) !== canonical(manifest)) return invalid();
      const content = await readVerifiedContent(reader, glb);
      const document = readRigGlbDocument(content.bytes);
      if (!matchesRigGlbExport(document, manifest)) return invalid();
      const preview = readRigPreview(content.bytes, document);
      await identity();
      if (options.signal?.aborted) throw new Error("The Studio selection changed.");
      return { renderId, glb, preview };
    },
  };
}
