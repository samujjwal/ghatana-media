const id = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}";
const route = (pattern: string): RegExp => new RegExp(`^${pattern}$`, "u");
const encodedId = "[A-Za-z0-9](?:[A-Za-z0-9._:-]|%3A){0,383}";

const projectGet = route(`/dev/v1/projects/${encodedId}`);
const revisionGet = route(`/dev/v1/projects/${encodedId}/revisions/${encodedId}`);
const sourceArtifactMetadataGet = route(`/dev/v1/projects/${encodedId}/source-artifacts/${encodedId}/metadata`);
const timelineCreate = route(`/dev/v1/projects/${encodedId}/timelines`);
const timelineEdit = route(`/dev/v1/projects/${encodedId}/timelines/${encodedId}/edits`);
const timelineEditReceipt = route(`/dev/v1/projects/${encodedId}/timelines/${encodedId}/edits/receipt`);
const projectRestore = route(`/dev/v1/projects/${encodedId}/restore`);
const projectRender = route(`/dev/v1/projects/${encodedId}/renders`);
const projectRenderRead = route(`/dev/v1/projects/${encodedId}/renders/${encodedId}`);
const exportRead = route(`/dev/v1/exports/${encodedId}`);
const artifactContent = route(`/dev/v1/artifacts/${encodedId}/content`);
const artifactVersionMetadata = route(`/dev/v1/artifacts/${encodedId}/metadata`);
const artifactUploadCompletion = route(`/dev/v1/artifacts/uploads/${encodedId}/completion`);
const uploadGet = route(`/api/v1/artifacts/uploads/${id}`);
const uploadChunk = route(`/api/v1/artifacts/uploads/${id}/chunks/\\d+`);
const uploadComplete = route(`/api/v1/artifacts/uploads/${id}/complete`);
// Review clients encode colons in opaque IDs while project-timeline clients keep them raw.
const reviewId = encodedId;
const reviewOpen = route("/dev/v1/reviews");
const reviewCaseGet = route(`/dev/v1/reviews/${reviewId}`);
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
  if (uploadGet.test(path)) return method === "GET" && exact;
  if (uploadChunk.test(path)) return method === "PUT" && exact;
  if (uploadComplete.test(path)) return method === "POST" && exact;
  if (artifactUploadCompletion.test(path)) return method === "POST" && exact && pathIdsAreCanonical(path);

  if (path === "/dev/v1/context" || path === "/dev/v1/artifact-upload-policy") return method === "GET" && exact;
  if (path === "/dev/v1/projects") return method === "POST" && exact;
  if (path === "/dev/v1/reviews") return method === "POST" && exact;
  if (reviewCaseGet.test(path)) return method === "GET" && exact && pathIdsAreCanonical(path);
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
    return method === "GET" && exact && pathIdsAreCanonical(path);
  }
  if (timelineCreate.test(path) || timelineEdit.test(path) || timelineEditReceipt.test(path) || projectRestore.test(path)) {
    return method === "POST" && exact && pathIdsAreCanonical(path);
  }
  return false;
}
