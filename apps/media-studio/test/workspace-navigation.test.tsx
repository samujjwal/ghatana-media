// @vitest-environment jsdom
import React from "react";
import { cleanup, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import { MediaStudioWorkspaceNavigation } from "../src/workspace-navigation";

afterEach(cleanup);

describe("Media Studio workspace navigation", () => {
  it("links to the authenticated workspaces with native keyboard-operable anchors", () => {
    render(<MediaStudioWorkspaceNavigation artifactVersionAvailable={false} />);

    const skipLink = screen.getByRole("link", { name: "Skip to workspace content" });
    expect(skipLink.getAttribute("href")).toBe("#studio-projects");
    expect(skipLink.tagName).toBe("A");
    expect(skipLink.tabIndex).toBe(0);

    const navigation = screen.getByRole("navigation", { name: "Studio workspaces" });
    const links = within(navigation).getAllByRole("link");
    expect(links.map((link) => [link.textContent, link.getAttribute("href")])).toEqual([
      ["Projects", "#studio-projects"],
      ["Import media", "#studio-artifact-intake"],
      ["Job status", "#studio-job-status"],
      ["Recent jobs", "#studio-recent-jobs"],
    ]);
    expect(links.every((link) => link.tagName === "A" && link.tabIndex === 0)).toBe(true);
    expect(screen.queryByRole("link", { name: "Artifact version" })).toBeNull();
  });

  it("offers exact artifact-version navigation only after a completed upload is available", () => {
    render(<MediaStudioWorkspaceNavigation artifactVersionAvailable />);

    expect(screen.getByRole("link", { name: "Artifact version" }).getAttribute("href"))
      .toBe("#studio-exact-artifact-version");
  });

  it("offers a compact delivery link with its full destination name only when available", () => {
    const { rerender } = render(<MediaStudioWorkspaceNavigation artifactVersionAvailable existingDeliveryAvailable={false} />);
    expect(screen.queryByRole("link", { name: "Existing artifact delivery" })).toBeNull();
    rerender(<MediaStudioWorkspaceNavigation artifactVersionAvailable existingDeliveryAvailable />);
    const link = screen.getByRole("link", { name: "Existing artifact delivery" });
    expect(link.textContent).toBe("Delivery");
    expect(link.getAttribute("href")).toBe("#studio-existing-delivery");
    expect(link.tabIndex).toBe(0);
  });
});
