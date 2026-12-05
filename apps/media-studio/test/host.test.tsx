import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { FirstUseProjectScreen } from "@audio-video/ui/screens";
import type { MediaDataPort } from "@audio-video/ui/ports";
import { canOpenObservedDevProject } from "../src/project-readback";

const data: MediaDataPort = { currentProjection: { title: "Media Studio", description: "Projects", steps: [{ id: "review", title: "Workspace", description: "Current workspace", state: "current" }], currentStepId: "review" } };
const common = { data, context: { locale: "en-US" }, actionPort: { invoke: async () => ({ status: "denied" as const, reason: "denied" }) } };

describe("Media Studio access projection", () => {
  it("allows DEV readback only for an observed row in the matching context", () => {
    const page = [{ projectId: "p1", workspaceId: "w1", title: "Project", projectState: "OPEN", headRevisionId: "r1" }];
    expect(canOpenObservedDevProject("p1", "w1", "w1", page)).toBe(true);
    expect(canOpenObservedDevProject("p2", "w1", "w1", page)).toBe(false);
    expect(canOpenObservedDevProject("p1", "w1", "w2", page)).toBe(false);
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
