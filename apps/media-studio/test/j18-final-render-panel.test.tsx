// @vitest-environment jsdom
import React from "react";
import { act, cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { MediaCanonicalClient, CanonicalFinalRenderJobReadback } from "@audio-video/client/canonical-operations";
import type { PreparedJ18FinalRenderJob, FinalRenderJobAdmissionReceipt } from "@audio-video/client/recorder-orchestrator";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import type { DevReviewPort } from "@audio-video/ui/screens";
import { J18FinalRenderPanel } from "../src/j18-final-render-panel";
import { isAllowedMediaStudioRequest } from "../src/route-policy";

const project: DevProject = { tenantId: "tenant-a", projectId: "project-a", workspaceId: "workspace-a",
  ownerPrincipalId: "principal-a", title: "Cut", headRevisionId: "revision-1" };
const revision: DevProjectRevision = { tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1", parentRevisionId: null, timelines: [] };
const digest = `sha256:${"a".repeat(64)}`;
const snapshot = `sha256:${"b".repeat(64)}`;
const fingerprint = `sha256:${"c".repeat(64)}`;
const clientOf = (client: object) => client as Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob" | "submitPreparedFinalRenderJob" | "getFinalRenderJobReadback">;
const props = { accessToken: "token-a", tenantId: "tenant-a", principalId: "principal-a", project, revision };
function prepared(requestId: string, purposeRef: string): PreparedJ18FinalRenderJob {
  return { requestId, purposeRef, authenticatedContext: { tenantId: "tenant-a", principalId: "principal-a" },
    projectRevisionRef: { tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1" },
    resolvedPlan: { planId: "plan-a", fingerprint }, profile: { profileRef: "profile-a", profileVersion: "v1" }, effectDigest: digest,
    summary: { sourceCount: 2, durationFrames: 100, sourceSnapshotDigest: snapshot } } as unknown as PreparedJ18FinalRenderJob;
}
function admission(requestId: string): FinalRenderJobAdmissionReceipt {
  return { operationRef: "media.operation.action.submit-render", operationVersion: 1, outcome: "REQUEST_ACKNOWLEDGED",
    requestId, requestFingerprint: fingerprint, logicalJobId: "job-a", canonicalStatus: "QUEUED",
    sourceSnapshotDigest: snapshot, renderProfileRef: "profile-a", renderProfileVersionRef: "profile-version-a", durableAdmissionReceipt: {} };
}
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(r => { resolve = r; });
  return { promise, resolve };
}
function setup() {
  const prepare = vi.fn(async (_project: string, _revision: string, requestId: string, purpose: string) => prepared(requestId, purpose));
  const submit = vi.fn(async (value: PreparedJ18FinalRenderJob) => admission(value.requestId));
  const read = vi.fn<() => Promise<CanonicalFinalRenderJobReadback>>();
  const client = clientOf({ prepareJ18FinalRenderJob: prepare, submitPreparedFinalRenderJob: submit, getFinalRenderJobReadback: read });
  return { prepare, submit, read, client };
}
async function ready() {
  fireEvent.click(screen.getByRole("button", { name: "Prepare final render" }));
  await screen.findByText(digest);
}
function confirm() {
  fireEvent.click(screen.getByRole("checkbox", { name: "Confirm the displayed effect digest" }));
  fireEvent.click(screen.getByRole("button", { name: "Submit confirmed render" }));
}
afterEach(() => { cleanup(); sessionStorage.clear(); });

describe("J18 final render submission", () => {
  it("prepares the generated creative profile only after explicit selection", async () => {
    const h = setup();
    render(<J18FinalRenderPanel {...props} client={h.client} />);
    fireEvent.change(screen.getByRole("combobox", { name: "Creative source profile" }), { target: { value: "generated" } });
    await ready();
    expect((h.prepare.mock.calls[0] as unknown[])?.[5]).toMatchObject({ creativeProfile: "generated" });
  });

  it("requires a fresh creative profile selection for a different revision", async () => {
    const h = setup();
    const view = render(<J18FinalRenderPanel {...props} client={h.client} />);
    fireEvent.change(screen.getByRole("combobox", { name: "Creative source profile" }), { target: { value: "generated" } });
    view.rerender(<J18FinalRenderPanel {...props} client={h.client}
      project={{ ...project, headRevisionId: "revision-2" }} revision={{ ...revision, revisionId: "revision-2" }} />);

    expect((screen.getByRole("combobox", { name: "Creative source profile" }) as HTMLSelectElement).value).toBe("original");
    fireEvent.click(screen.getByRole("button", { name: "Prepare final render" }));
    expect(h.prepare).toHaveBeenCalledOnce();
    expect((h.prepare.mock.calls[0] as unknown[])?.[1]).toBe("revision-2");
    expect((h.prepare.mock.calls[0] as unknown[])?.[5]).not.toHaveProperty("creativeProfile");
  });
  it("opens review only for the exact published artifact and rejects unrelated case readback", async () => {
    const h = setup();
    const subject = { kind: "ARTIFACT_VERSION", artifactId: "output-a", artifactVersionId: "version-a" };
    const body = { scope: "DEV_ONLY", reviewCaseId: "case-a", caseRevision: 0, currentness: "CURRENT",
      subject: { ...subject, reference: "artifact_version:output-a@version-a" }, records: [], assignments: [],
      reviewState: { status: "NO_DECISION", establishesApproval: false, humanReviewApproval: false } };
    const openReview = vi.fn(async () => ({ status: 201, body }));
    const getReview = vi.fn(async () => ({ status: 200, body: { ...body, reviewCaseId: "other-case",
      subject: { ...subject, reference: "artifact_version:other@version-a" } } }));
    const reviewPort = { principalId: "principal-a", openReview, getReview } as unknown as DevReviewPort;
    h.read.mockResolvedValue({ outcome: "OBSERVED", job: { status: "COMPLETED" },
      readObservation: { effectFinality: "PUBLISHED" }, j18MultitrackRenderResult: {
        sourceSnapshotDigest: snapshot, renderProfileRef: "profile-a", renderProfileVersionRef: { profileVersionRef: "profile-version-a" },
        projectRevisionRef: { tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1" },
        artifactVersionRef: { tenantId: "tenant-a", artifactId: "output-a", versionId: "version-a" },
      } } as unknown as CanonicalFinalRenderJobReadback);
    render(<J18FinalRenderPanel {...props} client={h.client} reviewPort={reviewPort} />);
    expect(screen.queryByRole("region", { name: "J18 published artifact review" })).toBeNull();
    await ready(); confirm();
    await screen.findByText(/Acknowledgement does not establish publication/u);
    fireEvent.click(screen.getByRole("button", { name: "Read render outcome" }));
    const section = within(await screen.findByRole("region", { name: "J18 published artifact review" }));
    expect(openReview).not.toHaveBeenCalled();
    fireEvent.click(section.getByRole("button", { name: "Open review case" }));
    await section.findByText(/Opened DEV_ONLY review case case-a/u);
    expect(openReview).toHaveBeenCalledExactlyOnceWith(subject);
    fireEvent.change(section.getByLabelText("Known review case ID"), { target: { value: "other-case" } });
    fireEvent.click(section.getByRole("button", { name: "Reopen known review case" }));
    expect((await section.findByRole("alert")).textContent).toContain("INVALID_RESPONSE");
    expect(section.queryByText(/Review case other-case/u)).toBeNull();
    expect(section.queryByRole("heading", { name: /Review case case-a/u })).toBeNull();
  });

  it("previews only the verified published master and keeps caption downloads bound to their versions", async () => {
    const bytes = new Uint8Array([1, 2, 3]);
    const sha256 = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
    const originalCrypto = crypto;
    const digestBytes = Uint8Array.from(sha256.match(/../gu)!, part => parseInt(part, 16));
    const digest = vi.fn(async () => digestBytes.buffer);
    vi.stubGlobal("crypto", { randomUUID: () => originalCrypto.randomUUID(), subtle: { digest } });
    const createUrl = vi.fn(() => "blob:verified-master");
    const revokeUrl = vi.fn();
    class PreviewURL extends URL {
      static createObjectURL = createUrl;
      static revokeObjectURL = revokeUrl;
    }
    vi.stubGlobal("URL", PreviewURL);
    const readArtifactContent = vi.fn(async () => ({ status: 200, contentType: "video/mp4", bytes }));
    const h = setup();
    h.read.mockResolvedValue({ outcome: "OBSERVED", job: { status: "COMPLETED" }, readObservation: { effectFinality: "PUBLISHED" },
      j18MultitrackRenderResult: { sourceSnapshotDigest: snapshot, renderProfileRef: "profile-a", renderProfileVersionRef: { profileVersionRef: "profile-version-a" },
        projectRevisionRef: { tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1" },
        artifactVersionRef: { tenantId: "tenant-a", artifactId: "output-a", versionId: "version-a" }, contentDigest: sha256,
        companionArtifacts: [{ artifactVersionRef: { tenantId: "tenant-a", artifactId: "caption-a", versionId: "caption-version" }, contentDigest: "b".repeat(64) }] }
    } as unknown as CanonicalFinalRenderJobReadback);
    const view = render(<J18FinalRenderPanel {...props} client={h.client} contentReader={{ readArtifactContent }} />);
    try {
      await ready(); confirm();
      await screen.findByText(/Acknowledgement does not establish publication/u);
      fireEvent.click(screen.getByRole("button", { name: "Read render outcome" }));
      const content = within(await screen.findByRole("region", { name: "Published render content" }));
      expect(readArtifactContent).not.toHaveBeenCalled();
      fireEvent.click(content.getByRole("button", { name: /Preview published master/u }));
      expect(await content.findByLabelText(/Preview of registered MP4 output-a/u)).toBeTruthy();
      expect(readArtifactContent).toHaveBeenCalledWith({ artifactId: "output-a", artifactVersionId: "version-a", sha256, maxBytes: 8 * 1024 * 1024 });
      expect(digest).toHaveBeenCalledWith("SHA-256", expect.any(ArrayBuffer));
      expect(content.getByRole("button", { name: "Download published captions" })).toBeTruthy();
      view.unmount();
      expect(revokeUrl).toHaveBeenCalledWith("blob:verified-master");
    } finally { view.unmount(); vi.unstubAllGlobals(); }
  });

  it("hands only an acknowledged job to the existing status workspace on explicit navigation", async () => {
    const h = setup();
    const inspect = vi.fn();
    render(<J18FinalRenderPanel {...props} client={h.client} onInspectJob={inspect} />);
    expect(screen.queryByRole("button", { name: "Open job status" })).toBeNull();
    await ready(); confirm();
    const open = await screen.findByRole("button", { name: "Open job status" });
    expect(inspect).not.toHaveBeenCalled();
    fireEvent.click(open);
    expect(inspect).toHaveBeenCalledExactlyOnceWith("job-a");
    expect(h.submit).toHaveBeenCalledOnce();
    expect(h.read).not.toHaveBeenCalled();
  });

  it("requires separate preparation and explicit digest confirmation, then reads publication independently", async () => {
    const h = setup();
    const deliveryRead = vi.fn();
    h.read.mockResolvedValue({ outcome: "OBSERVED", job: { status: "COMPLETED" },
      readObservation: { effectFinality: "UNKNOWN" } } as unknown as CanonicalFinalRenderJobReadback);
    render(<J18FinalRenderPanel {...props} client={h.client} deliveryRead={deliveryRead} />);
    expect(screen.queryByRole("region", { name: "J22 delivery readback" })).toBeNull();
    await ready();
    expect(h.prepare).toHaveBeenCalledWith("project-a", "revision-1", expect.stringMatching(/^studio-j18-render:/u),
      "studio:j18:final-render:v1", expect.any(AbortSignal), expect.any(Object));
    expect((screen.getByRole("button", { name: "Submit confirmed render" }) as HTMLButtonElement).disabled).toBe(true);
    expect(h.submit).not.toHaveBeenCalled();
    confirm();
    await screen.findByText(/Acknowledgement does not establish publication/u);
    expect(h.submit).toHaveBeenCalledOnce();
    expect(h.submit).toHaveBeenCalledWith(expect.objectContaining({ effectDigest: digest }), { confirmed: true, effectDigest: digest }, expect.any(AbortSignal));
    expect(h.read).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Read render outcome" }));
    await screen.findByText("Job COMPLETED; effect UNKNOWN.");
    expect(screen.queryByRole("region", { name: "J22 delivery readback" })).toBeNull();
    expect(h.read).toHaveBeenCalledWith("job-a", expect.any(String), fingerprint, expect.any(AbortSignal));
    h.read.mockResolvedValue({ outcome: "OBSERVED", job: { status: "COMPLETED" }, readObservation: { effectFinality: "PUBLISHED" },
      j18MultitrackRenderResult: { sourceSnapshotDigest: snapshot, renderProfileRef: "profile-a",
        renderProfileVersionRef: { profileVersionRef: "profile-version-a" }, projectRevisionRef: { tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1" },
        artifactVersionRef: { tenantId: "tenant-a", artifactId: "output-a", versionId: "version-a" } } } as unknown as CanonicalFinalRenderJobReadback);
    fireEvent.click(screen.getByRole("button", { name: "Read render outcome" }));
    await screen.findByText("Published: output-a / version-a");
    expect(screen.getByRole("region", { name: "J22 delivery readback" }).textContent).toContain("output-a / version-a");
    expect(deliveryRead).not.toHaveBeenCalled();
  });

  it("persists an unknown dispatch across remount and never retries it", async () => {
    const h = setup();
    h.submit.mockImplementation(async (value) => ({ outcome: "OUTCOME_UNKNOWN", requestId: value.requestId, automaticRetryAllowed: false } as never));
    const inspect = vi.fn();
    const view = render(<J18FinalRenderPanel {...props} client={h.client} onInspectJob={inspect} />);
    await ready(); confirm();
    await screen.findByText(/Submission outcome unknown/u);
    view.unmount();
    render(<J18FinalRenderPanel {...props} client={h.client} onInspectJob={inspect} />);
    expect(screen.getByText(/Submission outcome unknown/u)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Prepare final render" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Open job status" })).toBeNull();
    expect(inspect).not.toHaveBeenCalled();
    expect(h.submit).toHaveBeenCalledOnce();
  });

  it("fences stale preparations and in-flight submissions when the caller or revision changes", async () => {
    const h = setup();
    const pending = deferred<PreparedJ18FinalRenderJob>();
    h.prepare.mockImplementationOnce(() => pending.promise);
    const view = render(<J18FinalRenderPanel {...props} client={h.client} />);
    fireEvent.click(screen.getByRole("button", { name: "Prepare final render" }));
    const requestId = h.prepare.mock.calls[0]![2];
    const signal = h.prepare.mock.calls[0]![4 as never] as unknown as AbortSignal;
    view.rerender(<J18FinalRenderPanel {...props} principalId="principal-b" client={h.client} />);
    await act(async () => pending.resolve(prepared(requestId, "studio:j18:final-render:v1")));
    expect(signal.aborted).toBe(true);
    expect(screen.queryByText(digest)).toBeNull();
    expect(h.submit).not.toHaveBeenCalled();
    view.rerender(<J18FinalRenderPanel {...props} client={h.client} />);
    await ready();
    const pendingSubmit = deferred<FinalRenderJobAdmissionReceipt>();
    h.submit.mockImplementationOnce(() => pendingSubmit.promise);
    confirm();
    view.rerender(<J18FinalRenderPanel {...props} principalId="principal-b" client={h.client} />);
    view.rerender(<J18FinalRenderPanel {...props} client={h.client} />);
    expect(screen.getByText(/Submission outcome unknown/u)).toBeTruthy();
    await act(async () => pendingSubmit.resolve(admission(requestId)));
    expect(screen.getByText(/Submission outcome unknown/u)).toBeTruthy();
    expect(h.submit).toHaveBeenCalledOnce();
  });

  it("rejects mismatched preparation and publication and allows only bounded proxy routes", async () => {
    const h = setup();
    h.prepare.mockImplementationOnce(async (_p, _r, id, purpose) => ({ ...prepared(id, purpose), purposeRef: "other" }));
    render(<J18FinalRenderPanel {...props} client={h.client} />);
    fireEvent.click(screen.getByRole("button", { name: "Prepare final render" }));
    await screen.findByText(/Preparation or local request tracking is unavailable/u);
    expect(h.submit).not.toHaveBeenCalled();
    expect(isAllowedMediaStudioRequest("POST", "/api/v2/jobs")).toBe(true);
    expect(isAllowedMediaStudioRequest("GET", "/api/v2/jobs/job-a")).toBe(true);
    expect(isAllowedMediaStudioRequest("POST", "/api/v2/jobs/job-a")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/api/v2/jobs/job-a?requestId=x")).toBe(false);
    expect(isAllowedMediaStudioRequest("GET", "/api/v2/jobs/a%2Fb")).toBe(false);
  });

  it("does not display a published result for a different project revision", async () => {
    const h = setup();
    h.read.mockResolvedValue({ outcome: "OBSERVED", job: { status: "COMPLETED" }, readObservation: { effectFinality: "PUBLISHED" },
      j18MultitrackRenderResult: { sourceSnapshotDigest: snapshot, renderProfileRef: "profile-a",
        renderProfileVersionRef: { profileVersionRef: "profile-version-a" }, projectRevisionRef: { tenantId: "tenant-a", projectId: "other", revisionId: "revision-1" },
        artifactVersionRef: { tenantId: "tenant-a", artifactId: "wrong-output", versionId: "version-a" } } } as unknown as CanonicalFinalRenderJobReadback);
    render(<J18FinalRenderPanel {...props} client={h.client} />);
    await ready(); confirm();
    await screen.findByText(/Acknowledgement does not establish publication/u);
    fireEvent.click(screen.getByRole("button", { name: "Read render outcome" }));
    await screen.findByText(/Render outcome could not be confirmed/u);
    expect(screen.queryByText(/Published: wrong-output/u)).toBeNull();
    expect(h.submit).toHaveBeenCalledOnce();
  });
});
