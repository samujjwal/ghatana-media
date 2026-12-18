// @vitest-environment jsdom
import React from "react";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import { MediaClientError } from "@audio-video/client/http-core";
import type { PreparedJ18FinalRenderJob } from "@audio-video/client/recorder-orchestrator";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import { J18PreparationInspector } from "../src/j18-preparation-inspector";
import { isAllowedMediaStudioRequest } from "../src/route-policy";

const project: DevProject = {
  tenantId: "tenant-a",
  projectId: "project-a",
  workspaceId: "workspace-a",
  ownerPrincipalId: "principal-a",
  title: "First cut",
  headRevisionId: "revision-1",
};
const revision: DevProjectRevision = {
  tenantId: project.tenantId,
  projectId: project.projectId,
  revisionId: project.headRevisionId,
  parentRevisionId: null,
  timelines: [],
};

afterEach(cleanup);

function preparedFor(
  targetProject: DevProject = project,
  targetRevision: DevProjectRevision = revision,
  principalId = "principal-a",
  requestId = "fixture-request",
): PreparedJ18FinalRenderJob {
  return {
    schemaVersion: "media.canonical-render-preparation.j18.v1",
    authenticatedContext: { tenantId: targetProject.tenantId, principalId } as PreparedJ18FinalRenderJob["authenticatedContext"],
    projectRevisionRef: { tenantId: targetProject.tenantId, projectId: targetProject.projectId, revisionId: targetRevision.revisionId },
    requestId,
    resolvedPlan: { planId: "plan-a", fingerprint: "plan-fingerprint" },
    sourceSnapshot: {} as PreparedJ18FinalRenderJob["sourceSnapshot"],
    profile: {} as PreparedJ18FinalRenderJob["profile"],
    deadline: { maximumDurationMs: 30_000 },
    resourceBudget: {} as PreparedJ18FinalRenderJob["resourceBudget"],
    purpose: "Read-only Studio preparation inspection",
    purposeRef: "studio:j18:read-only-preparation:v1",
    requiredCompanionArtifacts: [],
    immutableInputFingerprint: `fingerprint-${targetRevision.revisionId}`,
    effectDigest: "effect-digest",
    summary: {
      timelineRef: { tenantId: targetProject.tenantId, projectId: targetProject.projectId, timelineId: "timeline-a", semanticVersionId: "timeline-version-a" },
      sourceSnapshotDigest: "source-digest",
      sourceCount: 3,
      durationFrames: 100,
      frameRateNumerator: 25,
      frameRateDenominator: 1,
      captionCompanionRequired: false,
    },
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

function makeClient(prepareJ18FinalRenderJob: ReturnType<typeof vi.fn>): Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob"> {
  return { prepareJ18FinalRenderJob } as unknown as Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob">;
}

type PreparationMethod = Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob">["prepareJ18FinalRenderJob"];

describe("J18 preparation inspector", () => {
  it("does not call preparation without a configured access-token source", () => {
    const prepare = vi.fn<PreparationMethod>();
    render(<J18PreparationInspector client={makeClient(prepare)} accessToken={null}
      tenantId="tenant-a" principalId="principal-a" project={project} revision={revision} />);

    expect(screen.getByText(/authenticated caller and access-token provider are configured/u)).toBeTruthy();
    const button = screen.getByRole("button", { name: "Inspect exact revision preparation" });
    expect((button as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(button);
    expect(prepare).not.toHaveBeenCalled();
    expect(screen.getAllByText(/DEV_ONLY · NOT_ADMITTED/u).length).toBeGreaterThan(0);
  });

  it("explicitly selects the machine-authored development scenario", async () => {
    const prepare = vi.fn<PreparationMethod>(async (_projectId, _revisionId, requestId) =>
      preparedFor(project, revision, "principal-a", requestId));
    render(<J18PreparationInspector client={makeClient(prepare)} accessToken="token-a"
      tenantId="tenant-a" principalId="principal-a" project={project} revision={revision} />);
    fireEvent.change(screen.getByRole("combobox", { name: "Creative source profile" }), { target: { value: "generated" } });
    expect(screen.getByText(/Machine-authored artwork does not satisfy/u)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Read-only preparation returned for exact revision/);
    expect(prepare.mock.calls[0]?.[5]).toMatchObject({ creativeProfile: "generated" });
  });

  it("keeps profile-specific read identities separate and resets the choice on a caller change", async () => {
    const prepare = vi.fn<PreparationMethod>(async (_projectId, _revisionId, requestId) =>
      preparedFor(project, revision, "principal-a", requestId));
    const props = { client: makeClient(prepare), accessToken: "token-a", tenantId: "tenant-a", principalId: "principal-a", project, revision };
    const view = render(<J18PreparationInspector {...props} />);
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Read-only preparation returned for exact revision/u);
    fireEvent.change(screen.getByRole("combobox", { name: "Creative source profile" }), { target: { value: "generated" } });
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Read-only preparation returned for exact revision/u);
    expect(prepare.mock.calls[0]?.[2]).not.toBe(prepare.mock.calls[1]?.[2]);
    view.rerender(<J18PreparationInspector {...props} accessToken="token-b" principalId="principal-b" />);
    expect((screen.getByRole("combobox", { name: "Creative source profile" }) as HTMLSelectElement).value).toBe("original");
    expect(screen.queryByText(/Read-only preparation returned for exact revision/u)).toBeNull();
  });

  it("does not request a project revision for a different authenticated tenant", () => {
    const prepare = vi.fn<PreparationMethod>();
    render(<J18PreparationInspector client={makeClient(prepare)} accessToken="token-b"
      tenantId="tenant-b" principalId="principal-b" project={project} revision={revision} />);
    const button = screen.getByRole("button", { name: "Inspect exact revision preparation" });
    expect((button as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(button);
    expect(prepare).not.toHaveBeenCalled();
  });

  it("uses a bounded stable request for the exact selected project revision", async () => {
    const prepare = vi.fn<PreparationMethod>(async (_projectId, _revisionId, requestId) => preparedFor(project, revision, "principal-a", requestId));
    const props = {
      client: makeClient(prepare), accessToken: "token-a", getAccessToken: vi.fn(async () => "token-a"),
      tenantId: "tenant-a", principalId: "principal-a", project, revision,
    };
    render(<J18PreparationInspector {...props} />);

    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Read-only preparation returned for exact revision/);
    const firstCall = prepare.mock.calls[0] as unknown[];
    expect(firstCall.slice(0, 4)).toEqual([
      "project-a", "revision-1", expect.stringMatching(/^studio-j18-preparation:[a-f0-9]{16}$/u), "studio:j18:read-only-preparation:v1",
    ]);
    expect(firstCall[4]).toBeInstanceOf(AbortSignal);
    expect(firstCall[5]).toEqual({ maximumInputBytes: 268_435_456, maximumOutputBytes: 1_073_741_824 });
    expect(screen.getAllByText(/DEV_ONLY · NOT_ADMITTED/).length).toBeGreaterThan(0);
    expect(screen.getByText("plan-a")).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await waitFor(() => expect(prepare).toHaveBeenCalledTimes(2));
    expect(prepare.mock.calls[1]?.[2]).toBe(firstCall[2]);
  });

  it("aborts and hides an old-caller response when revision and caller change", async () => {
    const oldRead = deferred<PreparedJ18FinalRenderJob>();
    const oldPrepare = vi.fn<PreparationMethod>(() => oldRead.promise);
    const oldProps = {
      client: makeClient(oldPrepare), accessToken: "token-a", getAccessToken: vi.fn(async () => "token-a"),
      tenantId: "tenant-a", principalId: "principal-a", project, revision,
    };
    const view = render(<J18PreparationInspector {...oldProps} />);
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await waitFor(() => expect(oldPrepare).toHaveBeenCalledTimes(1));
    const oldSignal = oldPrepare.mock.calls[0]?.[4] as AbortSignal;

    const nextProject: DevProject = { ...project, tenantId: "tenant-b", projectId: "project-b", workspaceId: "workspace-b", ownerPrincipalId: "principal-b", headRevisionId: "revision-2" };
    const nextRevision: DevProjectRevision = { ...revision, tenantId: "tenant-b", projectId: "project-b", revisionId: "revision-2" };
    const nextRead = deferred<PreparedJ18FinalRenderJob>();
    const nextPrepare = vi.fn<PreparationMethod>(() => nextRead.promise);
    view.rerender(<J18PreparationInspector {...oldProps} client={makeClient(nextPrepare)} accessToken="token-b"
      getAccessToken={async () => "token-b"} tenantId="tenant-b" principalId="principal-b"
      project={nextProject} revision={nextRevision} />);
    expect(oldSignal.aborted).toBe(true);
    expect(screen.queryByText(/revision-1/)).toBeNull();

    await act(async () => { oldRead.resolve(preparedFor()); });
    expect(screen.queryByText(/revision-1/)).toBeNull();
    expect(screen.queryByText(/fingerprint-revision-1/)).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await waitFor(() => expect(nextPrepare).toHaveBeenCalledTimes(1));
    expect(nextPrepare.mock.calls[0]?.slice(0, 2)).toEqual(["project-b", "revision-2"]);
    expect(nextPrepare.mock.calls[0]?.[2]).not.toBe(oldPrepare.mock.calls[0]?.[2]);
    await act(async () => { nextRead.resolve(preparedFor(nextProject, nextRevision, "principal-b", nextPrepare.mock.calls[0]?.[2])); });
    await screen.findByText(/Read-only preparation returned for exact revision/);
    expect(screen.getAllByText(/revision-2/).length).toBeGreaterThan(0);
    expect(screen.queryByText(/fingerprint-revision-1/)).toBeNull();

    const thirdProject = { ...nextProject, headRevisionId: "revision-3" };
    const thirdRevision = { ...nextRevision, revisionId: "revision-3" };
    view.rerender(<J18PreparationInspector {...oldProps} client={makeClient(nextPrepare)} accessToken="token-b"
      getAccessToken={async () => "token-b"} tenantId="tenant-b" principalId="principal-b"
      project={thirdProject} revision={thirdRevision} />);
    expect(screen.queryByText(/fingerprint-revision-2/)).toBeNull();
  });

  it.each([
    ["tenant", (requestId: string) => preparedFor({ ...project, tenantId: "tenant-other" }, revision, "principal-a", requestId)],
    ["principal", (requestId: string) => preparedFor(project, revision, "principal-other", requestId)],
    ["project", (requestId: string) => preparedFor({ ...project, projectId: "project-other" }, revision, "principal-a", requestId)],
    ["revision", (requestId: string) => preparedFor(project, { ...revision, revisionId: "revision-other" }, "principal-a", requestId)],
    ["request identity", () => preparedFor(project, revision, "principal-a", "substituted-request")],
    ["purpose reference", (requestId: string) => ({
      ...preparedFor(project, revision, "principal-a", requestId),
      purposeRef: "studio:j18:other-purpose:v1",
    })],
  ])("refuses a preparation response bound to a different %s", async (_binding, responseFor) => {
    const prepare = vi.fn<PreparationMethod>(async (_projectId, _revisionId, requestId) => responseFor(requestId));
    render(<J18PreparationInspector client={makeClient(prepare)} accessToken="token-a"
      tenantId="tenant-a" principalId="principal-a" project={project} revision={revision} />);

    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));

    await screen.findByText(/PREPARATION_SCOPE_MISMATCH/u);
    expect(screen.queryByText("plan-a")).toBeNull();
    expect(screen.queryByText(/Read-only preparation returned for exact revision/u)).toBeNull();
  });

  it("preserves typed denial and unavailable results without exposing server messages", async () => {
    const denied = vi.fn().mockRejectedValue(new MediaClientError({
      code: "SOURCE_USE_AUTHORITY_UNAVAILABLE", message: "private server detail", retryable: false,
      category: "AUTHORIZATION", correlationId: "correlation-a",
    }, 403));
    const deniedProps = {
      client: makeClient(denied), accessToken: "token-a", tenantId: "tenant-a", principalId: "principal-a", project, revision,
    };
    const view = render(<J18PreparationInspector {...deniedProps} />);
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Media host denied this preparation request \(HTTP 403, SOURCE_USE_AUTHORITY_UNAVAILABLE\)/u);
    expect(screen.getAllByText(/DEV_ONLY · NOT_ADMITTED/).length).toBeGreaterThan(0);
    expect(screen.queryByText(/private server detail/)).toBeNull();

    const unavailable = vi.fn().mockRejectedValue(new MediaClientError({
      code: "PREPARATION_NOT_AVAILABLE", message: "private server detail", retryable: true,
      category: "INTERNAL", correlationId: "correlation-b",
    }, 503));
    view.rerender(<J18PreparationInspector {...deniedProps} client={makeClient(unavailable)} />);
    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));
    await screen.findByText(/Preparation is unavailable or could not be confirmed \(HTTP 503, PREPARATION_NOT_AVAILABLE\)/u);
    expect(screen.getAllByText(/DEV_ONLY · NOT_ADMITTED/).length).toBeGreaterThan(0);
    expect(screen.queryByText(/private server detail/)).toBeNull();
  });

  it("classifies a real canonical-client HTTP 422 with its status and code", async () => {
    const fetchImpl = vi.fn(async (): Promise<Response> => new Response(JSON.stringify({
      error: { code: "SOURCE_UNAVAILABLE", message: "private source detail", retryable: false },
      meta: { correlationId: "correlation-source-unavailable" },
    }), { status: 422, headers: { "Content-Type": "application/json" } })) as typeof fetch;
    const client = new MediaCanonicalClient({
      baseUrl: "http://127.0.0.1:8093", tenantId: "tenant-a",
      defaultHeaders: { "X-Principal-Id": "principal-a" },
      getAccessToken: () => "test-bearer", fetchImpl,
    });
    const { container } = render(<J18PreparationInspector client={client} accessToken="test-bearer"
      tenantId="tenant-a" principalId="principal-a" project={project} revision={revision} />);

    fireEvent.click(screen.getByRole("button", { name: "Inspect exact revision preparation" }));

    await screen.findByText(/Preparation is unavailable or could not be confirmed \(HTTP 422, SOURCE_UNAVAILABLE\)/u);
    const inspectorText = container.querySelector('[aria-label="J18 render preparation inspection"]')?.textContent ?? "";
    expect(inspectorText).not.toContain("private source detail");
    expect(fetchImpl).toHaveBeenCalledTimes(1);
    const requestUrl = String(vi.mocked(fetchImpl).mock.calls[0]?.[0]);
    expect(requestUrl).toContain("prepareRender=j18");
    expect(isAllowedMediaStudioRequest("GET", requestUrl))
      .toBe(true);
  });
});
