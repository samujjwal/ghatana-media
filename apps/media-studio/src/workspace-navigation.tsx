import React from "react";

interface WorkspaceLink {
  readonly href: string;
  readonly label: string;
}

const BASE_WORKSPACES: readonly WorkspaceLink[] = [
  { href: "#studio-projects", label: "Projects" },
  { href: "#studio-artifact-intake", label: "Import media" },
  { href: "#studio-job-status", label: "Job status" },
  { href: "#studio-recent-jobs", label: "Recent jobs" },
];

export interface MediaStudioWorkspaceNavigationProps {
  readonly artifactVersionAvailable: boolean;
  readonly existingDeliveryAvailable?: boolean;
}

/** Keyboard-native navigation for the authenticated host's current product workspaces. */
export function MediaStudioWorkspaceNavigation({ artifactVersionAvailable, existingDeliveryAvailable }: MediaStudioWorkspaceNavigationProps): React.ReactElement {
  const workspaces = artifactVersionAvailable
    ? [...BASE_WORKSPACES, { href: "#studio-exact-artifact-version", label: "Artifact version" }]
    : BASE_WORKSPACES;

  return <>
    <a className="media-studio-skip-link" href="#studio-projects">Skip to workspace content</a>
    <nav className="media-studio-workspace-nav" aria-label="Studio workspaces">
      {workspaces.map((workspace) => <a key={workspace.href} href={workspace.href}>{workspace.label}</a>)}
      {existingDeliveryAvailable && <a href="#studio-existing-delivery" aria-label="Existing artifact delivery">Delivery</a>}
    </nav>
  </>;
}
