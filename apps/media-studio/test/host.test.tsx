import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { FirstUseProjectScreen } from "@audio-video/ui/screens";
import type { MediaDataPort } from "@audio-video/ui/ports";
import type { DevProjectRead, DevRevisionRead } from "@audio-video/client/dev-project-timeline";
import { CurrentHostContextGate } from "../src/current-host-context-gate";
import { canInspectDevProjectById, canOpenObservedDevProject, readProjectForCurrentClient, type CurrentProjectReadbackClient } from "../src/project-readback";

const data: MediaDataPort = { currentProjection: { title: "Media Studio", description: "Projects", steps: [{ id: "review", title: "Workspace", description: "Current workspace", state: "current" }], currentStepId: "review" } };
const common = { data, context: { locale: "en-US" }, actionPort: { invoke: async () => ({ status: "denied" as const, reason: "denied" }) } };

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((resolvePromise) => { resolve = resolvePromise; });
  return { promise, resolve };
}

const projectRead: DevProjectRead = {
  scope: "DEV_ONLY",
  project: {
    tenantId: "tenant-a", projectId: "project-a", workspaceId: "workspace-a",
    ownerPrincipalId: "principal-a", title: "First cut", headRevisionId: "revision-1",
  },
  currentRevision: {
    tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1",
    parentRevisionId: null, timelines: [],
  },
};
const exactRevision: DevRevisionRead = {
  scope: "DEV_ONLY",
  revision: {
    tenantId: "tenant-a", projectId: "project-a", revisionId: "revision-1",
    parentRevisionId: null, timelines: [],
  },
};

describe("Media Studio access projection", () => {
  it("allows DEV readback only for an observed row in the matching context", () => {
    const page = [{ projectId: "p1", workspaceId: "w1", title: "Project", projectState: "OPEN", headRevisionId: "r1" }];
    expect(canOpenObservedDevProject("p1", "w1", "w1", page)).toBe(true);
    expect(canOpenObservedDevProject("p2", "w1", "w1", page)).toBe(false);
    expect(canOpenObservedDevProject("p1", "w1", "w2", page)).toBe(false);
  });
  it("allows an exact project read when listing is unavailable only after confirming the same current workspace", () => {
    expect(canInspectDevProjectById("project-a", "workspace-a", "workspace-a", true)).toBe(true);
    expect(canInspectDevProjectById(" ", "workspace-a", "workspace-a", true)).toBe(false);
    expect(canInspectDevProjectById("project-a", "workspace-a", "workspace-b", true)).toBe(false);
    expect(canInspectDevProjectById("project-a", "workspace-a", "workspace-a", false)).toBe(false);
  });
  it("hides cached project controls until the current host client has a context", () => {
    const previousClient = {};
    const currentClient = {};
    const staleMarkup = renderToStaticMarkup(React.createElement(CurrentHostContextGate, {
      currentClient, contextClient: previousClient,
      children: React.createElement("button", null, "Open Private Project"),
    }));
    expect(staleMarkup).toContain("Checking host-verified workspace access");
    expect(staleMarkup).not.toContain("Open Private Project");

    const currentMarkup = renderToStaticMarkup(React.createElement(CurrentHostContextGate, {
      currentClient, contextClient: currentClient,
      children: React.createElement("button", null, "Open Private Project"),
    }));
    expect(currentMarkup).toContain("Open Private Project");
  });
  it.each([{ projectId: "other" }, { tenantId: "other" }, { revisionId: "older" }])(
    "rejects a conflicting current revision before requesting exact bytes %o", async (conflict) => {
      const client = {
        getProject: vi.fn(async () => ({ ...projectRead, currentRevision: { ...projectRead.currentRevision, ...conflict } })),
        getRevision: vi.fn(async () => exactRevision),
      };
      await expect(readProjectForCurrentClient(client, () => client, "project-a")).rejects.toThrow(/Project head/);
      expect(client.getRevision).not.toHaveBeenCalled();
    });
  it("refuses an exact revision from a different tenant even with the same revision ID", async () => {
    const client = {
      getProject: vi.fn(async () => projectRead),
      getRevision: vi.fn(async () => ({ ...exactRevision, revision: { ...exactRevision.revision, tenantId: "other" } })),
    };
    await expect(readProjectForCurrentClient(client, () => client, "project-a")).rejects.toThrow(/Exact project revision/);
  });
  it("discards a deferred exact revision read after the host client changes", async () => {
    const revisionRequest = deferred<DevRevisionRead>();
    const revisionStarted = deferred<void>();
    const oldClient: CurrentProjectReadbackClient = {
      getProject: vi.fn(async () => projectRead),
      getRevision: vi.fn(() => { revisionStarted.resolve(); return revisionRequest.promise; }),
    };
    const newClient: CurrentProjectReadbackClient = {
      getProject: vi.fn(async () => projectRead),
      getRevision: vi.fn(async () => exactRevision),
    };
    let currentClient: CurrentProjectReadbackClient | null = oldClient;
    const pendingRead = readProjectForCurrentClient(oldClient, () => currentClient, "project-a");
    await revisionStarted.promise;
    currentClient = newClient;
    revisionRequest.resolve(exactRevision);

    expect(await pendingRead).toBeNull();
  });
  it("does not begin the exact revision read after a project response from a stale client", async () => {
    const projectRequest = deferred<DevProjectRead>();
    const oldClient: CurrentProjectReadbackClient = {
      getProject: vi.fn(() => projectRequest.promise),
      getRevision: vi.fn(async () => exactRevision),
    };
    const newClient: CurrentProjectReadbackClient = {
      getProject: vi.fn(async () => projectRead),
      getRevision: vi.fn(async () => exactRevision),
    };
    let currentClient: CurrentProjectReadbackClient | null = oldClient;
    const pendingRead = readProjectForCurrentClient(oldClient, () => currentClient, "project-a");
    currentClient = newClient;
    projectRequest.resolve(projectRead);

    expect(await pendingRead).toBeNull();
    expect(oldClient.getRevision).not.toHaveBeenCalled();
  });
  it("keeps denied project rows hidden", () => {
    const html = renderToStaticMarkup(React.createElement(FirstUseProjectScreen, { ...common, project: { view: "find-projects", accessState: "denied", workspaceName: "Hidden", projects: [{ id: "p-private", name: "Private" }] } }));
    expect(html).toContain("Workspace access is unavailable");
    expect(html).not.toContain("Private");
  });
  it("shows unknown access without stale project rows", () => {
    const html = renderToStaticMarkup(React.createElement(FirstUseProjectScreen, { ...common, project: { view: "find-projects", accessState: "unknown", projects: [{ id: "p-old", name: "Old project" }] } }));
    expect(html).toContain("could not be confirmed");
    expect(html).not.toContain("Old project");
  });
});
