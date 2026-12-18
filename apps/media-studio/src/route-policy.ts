const id = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}";
const route = (pattern: string): RegExp => new RegExp(`^${pattern}$`, "u");
const encodedId = "[A-Za-z0-9](?:[A-Za-z0-9._:-]|%3A){0,383}";

const projectGet = route(`/dev/v1/projects/${encodedId}`);
const revisionGet = route(`/dev/v1/projects/${encodedId}/revisions/${encodedId}`);
const sourceArtifactMetadataGet = route(`/dev/v1/projects/${encodedId}/source-artifacts/${encodedId}/metadata`);
const timelineCreate = route(`/dev/v1/projects/${encodedId}/timelines`);
const timelineCreateReceipt = route(`/dev/v1/projects/${encodedId}/timelines/receipt`);
const timelineEdit = route(`/dev/v1/projects/${encodedId}/timelines/${encodedId}/edits`);
const timelineEditReceipt = route(`/dev/v1/projects/${encodedId}/timelines/${encodedId}/edits/receipt`);
const projectRestore = route(`/dev/v1/projects/${encodedId}/restore`);
const storyboardPlanSave = route(`/dev/v1/projects/${encodedId}/storyboard-plans`);
const animationRenderGet = route(`/dev/v1/animations/renders/${encodedId}`);
const regionLineageGet = route(`/dev/v1/region-edits/lineages/${encodedId}`);
const regionLineageMutation = route(`/dev/v1/region-edits/lineages/${encodedId}/(?:edits|undo|project-apply|project-undo)`);
const creativeOutputCreate = route("/dev/v1/creative-outputs/(?:audio-repairs|simulations|spatial-glb)");
const creativeOutputGet = route(`/dev/v1/creative-outputs/${encodedId}`);
const rigRenderGet = route(`/dev/v1/rigs/renders/${encodedId}`);
const storyboardSceneGraphResolve = route(`/dev/v1/projects/${encodedId}/storyboard-scene-graphs/resolve`);
const projectRender = route(`/dev/v1/projects/${encodedId}/renders`);
const projectRenderRead = route(`/dev/v1/projects/${encodedId}/renders/${encodedId}`);
const exportRead = route(`/dev/v1/exports/${encodedId}`);
const artifactContent = route(`/dev/v1/artifacts/${encodedId}/content`);
const artifactVersionMetadata = route(`/dev/v1/artifacts/${encodedId}/metadata`);
const artifactUploadCompletion = route(`/dev/v1/artifacts/uploads/${encodedId}/completion`);
const j18PreparationQueryNames = new Set([
  "prepareRender", "requestId", "purposeRef", "maximumInputBytes", "maximumOutputBytes",
]);
const uploadGet = route(`/api/v1/artifacts/uploads/${id}`);
const artifactGet = route(`/api/v1/artifacts/${encodedId}`);
const canonicalRenderJobGet = route(`/api/v2/jobs/${encodedId}`);
const uploadChunk = route(`/api/v1/artifacts/uploads/${id}/chunks/\\d+`);
const uploadComplete = route(`/api/v1/artifacts/uploads/${id}/complete`);
// Review clients encode colons in opaque IDs while project-timeline clients keep them raw.
const reviewId = encodedId;
const reviewOpen = route("/dev/v1/reviews");
const reviewCaseGet = route(`/dev/v1/reviews/${reviewId}`);
const reviewContent = route(`/dev/v1/reviews/${reviewId}/content`);
const reviewComments = route(`/dev/v1/reviews/${reviewId}/comments`);
const reviewDecisions = route(`/dev/v1/reviews/${reviewId}/decisions`);
const reviewAssignments = route(`/dev/v1/reviews/${reviewId}/assignments`);
const reviewAssignmentRevoke = route(`/dev/v1/reviews/${reviewId}/assignments/${reviewId}/revoke`);
const opaqueId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const opaqueVersionId = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const digestVersionId = /^(?:sha256:)?[0-9a-f]{64}$/u;

function pathIdsAreCanonical(path: string): boolean {
  try {
    return path.split("/").every((segment) => {
      if (!segment.includes("%")) return true;
      const decoded = decodeURIComponent(segment);
      return opaqueId.test(decoded) && encodeURIComponent(decoded) === segment;
    });
  } catch {
    return false;
  }
}

/**
 * The canonical SDK has one read-only J18 preparation query on an exact project revision.
 * Keep its local Studio proxy surface aligned with MediaHttpHandler's bounded query contract.
 */
function isJ18PreparationQuery(rawQuery: string | null): boolean {
  if (!rawQuery || rawQuery.length > 2048) return false;
  const values = new Map<string, string>();
  try {
    for (const part of rawQuery.split("&")) {
      if (!part) return false;
      const separator = part.indexOf("=");
      if (separator <= 0 || separator === part.length - 1) return false;
      // decodeURIComponent preserves '+' as an opaque character, matching the Media handler.
      const name = decodeURIComponent(part.slice(0, separator));
      const value = decodeURIComponent(part.slice(separator + 1));
      if (!j18PreparationQueryNames.has(name) || values.has(name)) return false;
      values.set(name, value);
    }
  } catch {
    return false;
  }
  if (!["j18", "j18-generated"].includes(values.get("prepareRender") ?? "")
    || !values.has("requestId") || !values.has("purposeRef")
    || !/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(values.get("requestId") ?? "")) return false;
  const purposeRef = values.get("purposeRef") ?? "";
  // Mirror Java Character.isWhitespace used by String.isBlank/strip in MediaHttpHandler.
  const javaWhitespace = "[\\u0009-\\u000d\\u001c-\\u001f\\u0020\\u1680\\u2000-\\u2006\\u2008-\\u200a\\u2028\\u2029\\u205f\\u3000]";
  const javaBlank = new RegExp(`^${javaWhitespace}*$`, "u");
  const javaStrip = new RegExp(`^${javaWhitespace}+|${javaWhitespace}+$`, "gu");
  if (javaBlank.test(purposeRef) || purposeRef !== purposeRef.replace(javaStrip, "") || purposeRef.length > 256
    || /[\u0000-\u001f\u007f-\u009f]/u.test(purposeRef)) return false;
  const boundedBudget = (key: string, maximum: number): boolean => {
    const value = values.get(key);
    if (value === undefined) return true;
    return /^[1-9][0-9]{0,9}$/u.test(value) && Number(value) <= maximum;
  };
  return boundedBudget("maximumInputBytes", 268_435_456)
    && boundedBudget("maximumOutputBytes", 1_073_741_824);
}

/** Allow only the declared Media Studio API operations through its local proxy. */
export function isAllowedMediaStudioRequest(method: string, rawUrl: string): boolean {
  let parsed: URL;
  try {
    parsed = new URL(rawUrl, "http://localhost");
  } catch {
    return false;
  }
  const path = parsed.pathname;
  const hasQuery = rawUrl.includes("?");
  const exact = !hasQuery;

  if (path === "/api/v1/workspace-context") return method === "PUT" && exact;
  if (path === "/api/v2/jobs") return method === "POST" && exact;
  if (canonicalRenderJobGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (path === "/api/v1/projects") {
    const keys = [...parsed.searchParams.keys()];
    return method === "GET"
      && keys.every((key) => key === "workspaceId" || key === "pageToken")
      && parsed.searchParams.getAll("workspaceId").length === 1
      && parsed.searchParams.getAll("pageToken").length <= 1;
  }
  if (path === "/api/v1/jobs") {
    const limits = parsed.searchParams.getAll("limit");
    const rawQuery = rawUrl.slice(rawUrl.indexOf("?") + 1);
    return method === "GET"
      && [...parsed.searchParams.keys()].length === 1
      && limits.length === 1
      && /^(?:[1-9][0-9]{0,3})$/u.test(limits[0] ?? "")
      && Number(limits[0]) <= 1000
      && rawQuery === `limit=${limits[0]}`;
  }
  if (path === "/api/v1/artifacts/uploads") return method === "POST" && exact;
  if (artifactGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (uploadGet.test(path)) return method === "GET" && exact;
  if (uploadChunk.test(path)) return method === "PUT" && exact;
  if (uploadComplete.test(path)) return method === "POST" && exact;
  if (artifactUploadCompletion.test(path)) return method === "POST" && exact && pathIdsAreCanonical(path);

  if (path === "/dev/v1/context" || path === "/dev/v1/artifact-upload-policy") return method === "GET" && exact;
  if (path === "/dev/v1/animations/status") return method === "GET" && exact;
  if (path === "/dev/v1/animations/renders") return method === "POST" && exact;
  if (animationRenderGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (path === "/dev/v1/region-edits/status") return method === "GET" && exact;
  if (path === "/dev/v1/region-edits/lineages") return method === "POST" && exact;
  if (regionLineageGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (regionLineageMutation.test(path)) return method === "POST" && exact && pathIdsAreCanonical(path);
  if (creativeOutputCreate.test(path)) return method === "POST" && exact;
  if (creativeOutputGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (rigRenderGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (path === "/dev/v1/projects") return method === "POST" && exact;
  if (path === "/dev/v1/reviews") return method === "POST" && exact;
  if (reviewCaseGet.test(path) || reviewContent.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (reviewComments.test(path) || reviewDecisions.test(path) || reviewAssignments.test(path) || reviewAssignmentRevoke.test(path)) {
    return method === "POST" && exact && pathIdsAreCanonical(path);
  }
  if (projectRender.test(path)) return method === "POST" && exact && pathIdsAreCanonical(path);
  if (projectRenderRead.test(path) || exportRead.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
  if (path === "/dev/v1/exports") return method === "POST" && exact;
  if (artifactContent.test(path)) {
    const versions = parsed.searchParams.getAll("versionId");
    return method === "GET"
      && [...parsed.searchParams.keys()].every((key) => key === "versionId")
      && versions.length === 1
      && opaqueId.test(versions[0] ?? "")
      && pathIdsAreCanonical(path);
  }
  if (artifactVersionMetadata.test(path)) {
    const versions = parsed.searchParams.getAll("versionId");
    const versionId = versions[0] ?? "";
    const rawQuery = rawUrl.slice(rawUrl.indexOf("?") + 1);
    return method === "GET"
      && [...parsed.searchParams.keys()].length === 1
      && versions.length === 1
      && opaqueVersionId.test(versionId)
      && !digestVersionId.test(versionId)
      && rawQuery === `versionId=${encodeURIComponent(versionId)}`
      && pathIdsAreCanonical(path);
  }
  if (projectGet.test(path) || revisionGet.test(path) || sourceArtifactMetadataGet.test(path)) {
    if (method !== "GET" || !pathIdsAreCanonical(path)) return false;
    if (revisionGet.test(path) && hasQuery) return isJ18PreparationQuery(parsed.search ? parsed.search.slice(1) : null);
    return exact;
  }
  if (timelineCreate.test(path) || timelineCreateReceipt.test(path) || timelineEdit.test(path)
    || timelineEditReceipt.test(path) || projectRestore.test(path)) {
    return method === "POST" && exact && pathIdsAreCanonical(path);
  }
  if (storyboardPlanSave.test(path) || storyboardSceneGraphResolve.test(path)) {
    return method === "POST" && exact && pathIdsAreCanonical(path);
  }
  return false;
}
