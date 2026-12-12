import React from "react";
import { ArtifactIntakeScreen, type ArtifactIntakeScreenProps } from "./ArtifactIntakeScreen";
import { ArtifactInspectionScreen, type ArtifactInspectionScreenProps } from "./ArtifactInspectionScreen";
import { FirstUseProjectScreen, type FirstUseProjectScreenProps } from "./FirstUseProjectScreen";
import { JobRecoveryScreen, type JobRecoveryScreenProps } from "./JobRecoveryScreen";
import { TranscriptCaptionScreen, type TranscriptCaptionScreenProps } from "./TranscriptCaptionScreen";
import { DevProjectTimelineWorkspaceScreen, type DevProjectTimelineWorkspaceScreenProps } from "./DevProjectTimelineWorkspaceScreen";
import { RecentJobsScreen, type RecentJobsScreenProps } from "./RecentJobsScreen";
import { MediaContractScreen, type MediaContractScreenProps } from "./MediaContractScreen";
import { MEDIA_SCREEN_COMPONENTS, type MediaContractScreenId } from "./MediaContractScreen";

/**
 * The single Media-owned renderer entry point for implemented presentation
 * families and definition-only contract previews. Host adapters project data
 * and typed ports; selecting an implemented renderer does not admit a product
 * route, runtime, provider, or deployment.
 */
export const MEDIA_PRODUCT_RENDERER_ROUTE_DISPOSITIONS = Object.freeze({
  "first-use-project": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
  "artifact-intake": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
  "artifact-inspection": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
  "job-recovery": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
  "transcript-caption": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
  "contract-screen": Object.freeze({ renderer: "DEFINITION_ONLY_PREVIEW", productRoute: "NOT_ADMITTED" }),
  "dev-project-timeline": Object.freeze({ renderer: "DEV_ONLY_DEVELOPMENT_SCREEN", productRoute: "NOT_ADMITTED" }),
  "recent-jobs": Object.freeze({ renderer: "IMPLEMENTED", productRoute: "NOT_ADMITTED" }),
} as const);

export type MediaScreenRealizationStatus = "LIVE_IMPLEMENTED" | "LOCAL_SIMULATION" | "CONTRACT_PREVIEW" | "NOT_ADMITTED";

/**
 * Per-contract realization coverage for the 47 PDP-3 screen contracts.
 * LOCAL_SIMULATION means the shared renderer is driven by a deterministic
 * local fixture. No screen is currently admitted as a live product route.
 */
const locallySimulatedScreenIds = new Set<MediaContractScreenId>([
  "media.view.authenticate-and-select-context",
  "media.view.find-projects",
  "media.view.work-in-project",
  "media.view.browse-media",
  "media.view.inspect-media",
  "media.view.import-media",
  "media.view.job-status",
  "media.view.check-job-outcome",
  "media.view.select-source",
  "media.view.review-transcript",
  "media.view.correct-captions",
  "media.view.compare-caption-versions",
]);

export const MEDIA_PRODUCT_SCREEN_REALIZATION_DISPOSITIONS: Readonly<Record<MediaContractScreenId, {
  readonly status: MediaScreenRealizationStatus;
  readonly productRoute: "NOT_ADMITTED";
}>> = Object.freeze(Object.fromEntries(
  Object.keys(MEDIA_SCREEN_COMPONENTS).map((screenId) => [screenId, Object.freeze({
    status: locallySimulatedScreenIds.has(screenId as MediaContractScreenId) ? "LOCAL_SIMULATION" : "CONTRACT_PREVIEW",
    productRoute: "NOT_ADMITTED" as const,
  })]),
) as Record<MediaContractScreenId, { readonly status: MediaScreenRealizationStatus; readonly productRoute: "NOT_ADMITTED" }>);

export type MediaProductRendererProps =
  | ({ readonly kind: "first-use-project" } & FirstUseProjectScreenProps)
  | ({ readonly kind: "artifact-intake" } & ArtifactIntakeScreenProps)
  | ({ readonly kind: "artifact-inspection" } & ArtifactInspectionScreenProps)
  | ({ readonly kind: "job-recovery" } & JobRecoveryScreenProps)
  | ({ readonly kind: "transcript-caption" } & TranscriptCaptionScreenProps)
  | ({ readonly kind: "contract-screen" } & MediaContractScreenProps)
  | ({ readonly kind: "dev-project-timeline" } & DevProjectTimelineWorkspaceScreenProps)
  | ({ readonly kind: "recent-jobs" } & RecentJobsScreenProps);

export function MediaProductRenderer(props: MediaProductRendererProps): React.ReactElement {
  switch (props.kind) {
    case "first-use-project": {
      const { kind: _kind, ...screenProps } = props;
      return <FirstUseProjectScreen {...screenProps} />;
    }
    case "artifact-intake": {
      const { kind: _kind, ...screenProps } = props;
      return <ArtifactIntakeScreen {...screenProps} />;
    }
    case "artifact-inspection": {
      const { kind: _kind, ...screenProps } = props;
      return <ArtifactInspectionScreen {...screenProps} />;
    }
    case "job-recovery": {
      const { kind: _kind, ...screenProps } = props;
      return <JobRecoveryScreen {...screenProps} />;
    }
    case "transcript-caption": {
      const { kind: _kind, ...screenProps } = props;
      return <TranscriptCaptionScreen {...screenProps} />;
    }
    case "contract-screen": {
      const { kind: _kind, ...screenProps } = props;
      return <MediaContractScreen {...screenProps} />;
    }
    case "dev-project-timeline": {
      const { kind: _kind, ...screenProps } = props;
      return <DevProjectTimelineWorkspaceScreen {...screenProps} />;
    }
    case "recent-jobs": {
      const { kind: _kind, ...screenProps } = props;
      return <RecentJobsScreen {...screenProps} />;
    }
    default: {
      const unreachable: never = props;
      throw new Error(`Unsupported Media presentation: ${String(unreachable)}`);
    }
  }
}
