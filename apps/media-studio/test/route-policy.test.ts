import { describe, expect, it } from "vitest";
import { isAllowedMediaStudioRequest } from "../src/route-policy";

describe("Media Studio development proxy route policy", () => {
  it("admits only exact read-only review content routes", () => {
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/reviews/case%3A1/content")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/reviews/case%3A1/content")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/reviews/case%3A1/content?versionId=other")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/reviews/case%2Fother/content")).toBe(false);
  });

  it("admits only exact creative output creation and canonical output reads", () => {
    for (const operation of ["audio-repairs", "simulations", "spatial-glb"]) {
      expect(isAllowedMediaStudioRequest("POST", `/dev/v1/creative-outputs/${operation}`)).toBe(true);
      expect(isAllowedMediaStudioRequest("POST", `/dev/v1/creative-outputs/${operation}?extra=1`)).toBe(false);
    }
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/creative-outputs/output%3A1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/creative-outputs/output%3a1")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/creative-outputs/output%2Fother")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/creative-outputs/output-1")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/creative-outputs/output-1?extra=1")).toBe(false);
  });

  it("admits only canonical read-only rig render inspection", () => {
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/rigs/renders/render%3A1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/rigs/renders/render%3a1")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/rigs/renders/render%2Fother")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/rigs/renders/render-1?extra=1")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/rigs/renders/render-1")).toBe(false);
  });
  it("retains the existing authenticated workspace and upload operations", () => {
    expect(isAllowedMediaStudioRequest("PUT", "/api/v1/workspace-context")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/projects?workspaceId=w1&pageToken=p1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/jobs?limit=50")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/jobs?limit=1001")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/jobs?limit=50&limit=20")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/jobs?limit=50&cursor=next")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/jobs")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/api/v1/jobs?limit=50")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/api/v1/artifacts/uploads")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/artifacts/uploads/u1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/artifacts/a%3A1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/artifacts/a1?latest=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/api/v1/artifacts/a1")).toBe(false);
    expect(isAllowedMediaStudioRequest("PUT", "/api/v1/artifacts/uploads/u1/chunks/0")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/api/v1/artifacts/uploads/u1/complete")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v1/projects?workspaceId=w1&workspaceId=w2")).toBe(false);
  });

  it("admits the exact timeline edit, receipt, restore and source metadata operations", () => {
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/receipt")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p%3A1/timelines/receipt")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p%3A1/source-artifacts/a%3A1/metadata")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/t1/edits")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/t1/edits/receipt")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/restore")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p1/source-artifacts/a1/metadata")).toBe(true);
  });

  it("admits only the exact authenticated storyboard save and SceneGraph metadata operations", () => {
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-plans")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project%3A1/storyboard-plans")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-scene-graphs/resolve")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project%3A1/storyboard-scene-graphs/resolve")).toBe(true);

    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/project-1/storyboard-plans")).toBe(false);
    expect(isAllowedMediaStudioRequest("PUT", "/dev/v1/projects/project-1/storyboard-plans")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-plans?debug=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-plans/extra")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project%3a1/storyboard-plans")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project%2Fother/storyboard-plans")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/project-1/storyboard-scene-graphs/resolve")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-scene-graphs/resolve?debug=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/project-1/storyboard-scene-graphs/resolve/extra")).toBe(false);
  });

  it("rejects extra methods, query strings and unlisted development routes", () => {
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p1/timelines/t1/edits")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/t1/edits?debug=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p1/timelines/receipt")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/receipt?debug=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p%3a1/timelines/receipt")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p%2Fother/timelines/receipt")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/timelines/receipt/extra")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p1/credentials")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1%2Fother/timelines")).toBe(false);
  });

  it("allows exact review operations and canonical encoded opaque IDs only", () => {
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/reviews")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/reviews/review%3Acase-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/reviews/review%3Acase-1/comments")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/reviews/review-1/assignments/reviewer%3A1/revoke")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/reviews/review%2Fforeign")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/reviews/review-1/decisions?debug=true")).toBe(false);
  });

  it("allows only the existing project render, export and exact artifact content operations", () => {
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/renders")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p%3A1/renders")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/p1/renders/render-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/exports")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/exports/export-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/a1/content?versionId=version-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/a%3A1/content?versionId=v%3A1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/a1/content?versionId=version-1&other=x")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/a1/content?versionId=v1&versionId=v2")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/a1/content")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/projects/p1/renders")).toBe(true);
    expect(isAllowedMediaStudioRequest("DELETE", "/dev/v1/exports/export-1")).toBe(false);
  });

  it("allows only the source-defined J-02 completion replay and exact-version metadata read", () => {
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/artifacts/uploads/upload-1/completion")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/artifacts/uploads/upload%3A1/completion")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact-1/metadata?versionId=av1_exact_1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact%3A1/metadata?versionId=av1%3Aexact%2B1")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact-1/metadata")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact-1/metadata?versionId=sha256%3A" + "a".repeat(64))).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact-1/metadata?versionId=v1&versionId=v2")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/artifacts/artifact-1/metadata?versionId=v1&latest=true")).toBe(false);
    expect(isAllowedMediaStudioRequest("PUT", "/dev/v1/artifacts/uploads/upload-1/completion")).toBe(false);
    expect(isAllowedMediaStudioRequest("POST", "/dev/v1/artifacts/uploads/upload-1/completion?retry=true")).toBe(false);
  });

  it("allows only the bounded read-only J18 preparation query on an exact revision", () => {
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18-generated&requestId=r1&purposeRef=purpose%3Arender"))
      .toBe(true);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=render-intent%3Adev-v1&purposeRef=purpose%3Arender"))
      .toBe(true);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project%3A1/revisions/revision%3A1?prepareRender=j18&requestId=render-intent%3Adev-v1&purposeRef=purpose%3Arender&maximumInputBytes=268435456&maximumOutputBytes=1024"))
      .toBe(true);

    expect(isAllowedMediaStudioRequest("GET", "/dev/v1/projects/project-1/revisions/revision-1")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=render-intent%3Adev-v1&purposeRef=purpose%3Arender"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=other&requestId=r1&purposeRef=purpose%3Arender"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&purposeRef=purpose%3Arender&debug=true"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&requestId=r2&purposeRef=purpose%3Arender"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&purposeRef=%20"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&purposeRef=purpose&maximumInputBytes=0"))
      .toBe(false);
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&purposeRef=purpose&maximumOutputBytes=1073741825"))
      .toBe(false);
    // Java Character.isWhitespace does not classify NBSP as whitespace; retain the host's exact contract.
    expect(isAllowedMediaStudioRequest("GET",
      "/dev/v1/projects/project-1/revisions/revision-1?prepareRender=j18&requestId=r1&purposeRef=%C2%A0"))
      .toBe(true);
  });
});
