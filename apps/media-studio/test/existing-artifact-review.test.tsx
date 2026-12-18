// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import type { MediaDevArtifactMetadataClient } from "@audio-video/client/dev-artifact-metadata";
import type { DevReviewPort } from "@audio-video/ui/screens";
import { ExistingArtifactDelivery } from "../src/existing-artifact-delivery";

afterEach(cleanup);

it("opens review only for the inspected opaque artifact version and clears it on reselection", async () => {
  const metadata = { inspectArtifactVersion: vi.fn(async () => ({ outputs: [{ payload: { declaredMediaType: "image/png" } }] })) };
  const openReview = vi.fn(async () => { throw new Error("unavailable"); });
  render(<ExistingArtifactDelivery metadata={metadata as unknown as MediaDevArtifactMetadataClient}
    readDelivery={vi.fn()} review={{ principalId: "owner", openReview } as unknown as DevReviewPort} />);
  const artifact = screen.getByLabelText("Artifact ID");
  const version = screen.getByLabelText("Artifact version ID");
  fireEvent.change(artifact, { target: { value: "artifact-one" } });
  fireEvent.change(version, { target: { value: "version-one" } });
  fireEvent.click(screen.getByRole("button", { name: "Inspect existing version" }));
  await screen.findByText(/Observed version artifact-one/u);
  fireEvent.click(screen.getByRole("button", { name: "Open review case" }));
  await waitFor(() => expect(openReview).toHaveBeenCalledWith({ kind: "ARTIFACT_VERSION", artifactId: "artifact-one", artifactVersionId: "version-one" }));
  fireEvent.change(version, { target: { value: "version-two" } });
  expect(screen.queryByRole("button", { name: "Open review case" })).toBeNull();
  fireEvent.click(screen.getByRole("button", { name: "Inspect existing version" }));
  await screen.findByText(/Observed version artifact-one/u);
  fireEvent.click(screen.getByRole("button", { name: "Open review case" }));
  await waitFor(() => expect(openReview).toHaveBeenLastCalledWith({ kind: "ARTIFACT_VERSION", artifactId: "artifact-one", artifactVersionId: "version-two" }));
});
