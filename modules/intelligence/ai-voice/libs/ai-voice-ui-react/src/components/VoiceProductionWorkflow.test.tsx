// @vitest-environment jsdom
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DevRightsPort } from "@audio-video/ui/screens";
import { TrainingProgress } from "./TrainingProgress";
import { VoiceProductionWorkflow } from "./VoiceProductionWorkflow";

const activeCapabilities = {
  capture: "ACTIVE",
  inspect: "ACTIVE",
  process: "ACTIVE",
  review: "ACTIVE",
  refine: "ACTIVE",
  approve: "ACTIVE",
  export: "ACTIVE",
} as const;

const exactSourceVersion = {
  tenantId: "tenant-1",
  artifactId: "source-1",
  versionId: "version-7",
} as const;

afterEach(cleanup);

function emptyRightsListing(artifactId: string, artifactVersionId: string) {
  return {
    status: 200,
    body: {
      scope: "DEV_ONLY",
      establishesApproval: false,
      artifactId,
      artifactVersionId,
      attestations: [],
      admission: Object.fromEntries(["PROCESSING", "VOICE_OR_LIKENESS_USE", "EXTERNAL_DELIVERY"].map((scope) => [scope, {
        scope,
        verdict: "DENIED",
        reasons: [],
      }])),
      processingAdmissionByPurpose: {},
    },
  };
}

describe("VoiceProductionWorkflow", () => {
  it("allows the same source file to be imported again after a failed attempt", async () => {
    const user = userEvent.setup();
    const onSourceSelected = vi.fn();
    const file = new File(["audio"], "source.wav", { type: "audio/wav" });
    render(<VoiceProductionWorkflow projectName="Voice campaign" currentStep="capture"
      consent={{ rightsAttested: false }} capabilities={activeCapabilities}
      onSourceSelected={onSourceSelected} />);

    const input = screen.getByLabelText("Import source audio") as HTMLInputElement;
    await user.upload(input, file);
    expect(input.value).toBe("");
    await user.upload(input, file);
    expect(onSourceSelected).toHaveBeenCalledTimes(2);
    expect(onSourceSelected).toHaveBeenNthCalledWith(1, file);
    expect(onSourceSelected).toHaveBeenNthCalledWith(2, file);
  });

  it("reuses the CSP-safe Media progress primitive for voice training", () => {
    const html = renderToStaticMarkup(
      <TrainingProgress status="training" progress={32} />,
    );

    expect(html).toMatch(/<progress[^>]*class="media-progress media-progress--primary"/);
    expect(html).toContain('aria-label="Voice-model training progress"');
    expect(html).toContain('aria-valuetext="Training voice model, 32 percent"');
    expect(html).not.toMatch(/<progress[^>]*style=/);
  });

  it("keeps progress ticks out of live announcements while exposing the exact value", () => {
    const { container, rerender } = render(
      <TrainingProgress status="training" progress={32} />,
    );
    const announcement = container.querySelector(
      '[aria-live="polite"][aria-atomic="true"]',
    );
    const progress = screen.getByRole("progressbar", {
      name: "Voice-model training progress",
    });

    expect(announcement?.textContent).toBe("Training voice model");
    expect(progress.getAttribute("aria-valuetext")).toBe(
      "Training voice model, 32 percent",
    );

    rerender(<TrainingProgress status="training" progress={76} />);

    expect(announcement?.textContent).toBe("Training voice model");
    expect(progress.getAttribute("aria-valuetext")).toBe(
      "Training voice model, 76 percent",
    );
  });

  it.each([
    ["NaN", Number.NaN],
    ["positive infinity", Number.POSITIVE_INFINITY],
    ["negative infinity", Number.NEGATIVE_INFINITY],
  ] as const)("keeps %s training progress indeterminate", (_label, progressValue) => {
    const { container } = render(
      <TrainingProgress status="training" progress={progressValue} />,
    );
    const progress = container.querySelector("progress");

    expect(progress).not.toBeNull();
    expect(progress?.getAttribute("aria-busy")).toBe("true");
    expect(progress?.hasAttribute("value")).toBe(false);
    expect(progress?.hasAttribute("aria-valuetext")).toBe(false);
    expect(container.textContent).not.toMatch(/(?:NaN|Infinity|%)/);
  });

  it("keeps heading and status references unique across training jobs", () => {
    const html = renderToStaticMarkup(
      <>
        <TrainingProgress status="training" progress={32} modelName="Narrator" onCancel={vi.fn()} />
        <TrainingProgress status="preprocessing" progress={12} modelName="Guide" onCancel={vi.fn()} />
      </>,
    );
    const labelledBy = [...html.matchAll(/aria-labelledby="([^"]+)"/g)].map((match) => match[1]);
    const describedBy = [...html.matchAll(/aria-describedby="([^"]+-voice-training-status)"/g)].map((match) => match[1]);
    const cancelDescriptionIds = [...html.matchAll(/aria-describedby="([^"]+-voice-training-cancel-note)"/g)].map((match) => match[1]);

    expect(labelledBy).toHaveLength(2);
    expect(new Set(labelledBy).size).toBe(2);
    expect(describedBy).toHaveLength(2);
    expect(new Set(describedBy).size).toBe(2);
    expect(cancelDescriptionIds).toHaveLength(2);
    expect(new Set(cancelDescriptionIds).size).toBe(2);
    for (const id of [...labelledBy, ...describedBy]) {
      expect(html).toContain(`id="${id}"`);
    }
    for (const id of cancelDescriptionIds) {
      expect(html).toContain(`id="${id}"`);
    }
  });

  it("renders the complete outcome-oriented workflow", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="capture"
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
      />,
    );

    for (const label of [
      "Capture or import",
      "Inspect",
      "Process",
      "Review",
      "Refine",
      "Approve",
      "Export",
    ]) {
      expect(html).toContain(label);
    }
    expect(html).toContain("Create a governed voice output");
  });

  it("does not claim refinement controls exist when the host supplied no authorized source-bound media", () => {
    render(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="refine"
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: true, consentReference: "consent-1" }}
        hostConsentValidity="active"
        capabilities={activeCapabilities}
      />,
    );

    const refinementStatus = screen.getByText(/Refinement controls are unavailable/);
    expect(refinementStatus.getAttribute("role")).toBe("status");
    expect(refinementStatus.textContent).toContain("No refinement has been applied.");
    expect(screen.queryByRole("slider")).toBeNull();
  });

  it("keeps approval blocked when source authority and rights attestation are missing", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="approve"
        completedSteps={["process", "review"]}
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
        onApprove={vi.fn()}
      />,
    );

    expect(html).toContain("current workspace, tenant, source version, and voice authority are not verified");
    expect(html).toContain("User assertion required before review");
    expect(html).toContain("disabled=\"\"");
    expect(html).toContain("Approve output");
  });

  it.each([
    ["revoked", "alert", "revoked. No voice processing or export may proceed."],
    ["expired", "alert", "expired. No voice processing or export may proceed."],
    ["unknown", "status", "status is unknown. No voice processing or export may proceed."],
    ["not-established", "status", "not established current consent."],
  ] as const)("announces host consent state %s and keeps approval disabled", (validity, role, message) => {
    const onApprove = vi.fn();
    const { container } = render(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="approve"
        completedSteps={["process", "review"]}
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: true, consentReference: "consent-1" }}
        hostConsentValidity={validity}
        capabilities={activeCapabilities}
        onApprove={onApprove}
      />,
    );

    const observation = container.querySelector("[data-host-consent-validity]");
    expect(observation?.getAttribute("data-host-consent-validity")).toBe(validity);
    expect(observation?.getAttribute("role")).toBe(role);
    expect(observation?.textContent).toContain(message);
    const approvalButtons = screen.getAllByRole("button", { name: "Approve output" });
    expect(approvalButtons.length).toBeGreaterThan(0);
    expect(approvalButtons.every((button) => (button as HTMLButtonElement).disabled)).toBe(true);
    expect(onApprove).not.toHaveBeenCalled();
  });

  it.each([
    ["process", "Start processing", []],
    ["approve", "Approve output", ["process", "review"]],
    ["export", "Export governed artifact", ["process", "review", "approve"]],
  ] as const)("updates the %s action description when host consent is revoked", (currentStep, label, completedSteps) => {
    const onAction = vi.fn();
    const actionProps = {
      onProcess: currentStep === "process" ? onAction : undefined,
      onApprove: currentStep === "approve" ? onAction : undefined,
      onExport: currentStep === "export" ? onAction : undefined,
    };
    const workflow = (hostConsentValidity: "active" | "revoked") => (
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep={currentStep}
        completedSteps={completedSteps}
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: true, consentReference: "consent-1" }}
        hostConsentValidity={hostConsentValidity}
        capabilities={activeCapabilities}
        {...actionProps}
      />
    );
    const { container, rerender } = render(workflow("active"));
    const actionBeforeRevocation = within(container).getByRole("button", { name: label });
    const descriptionBeforeRevocation = actionBeforeRevocation.getAttribute("aria-describedby");
    expect(descriptionBeforeRevocation).toBeTruthy();
    expect(container.querySelector(`[id="${descriptionBeforeRevocation}"]`)?.textContent)
      .not.toContain("consent as revoked");

    rerender(workflow("revoked"));

    const actionAfterRevocation = within(container).getByRole("button", { name: label }) as HTMLButtonElement;
    expect(actionAfterRevocation.disabled).toBe(true);
    const descriptionAfterRevocation = actionAfterRevocation.getAttribute("aria-describedby");
    expect(container.querySelector(`[id="${descriptionAfterRevocation}"]`)?.textContent)
      .toContain("The host reports consent as revoked");
    expect(onAction).not.toHaveBeenCalled();
  });

  it("does not admit export from approval and a supplied source tuple alone", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="export"
        completedSteps={["process", "review", "approve"]}
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        selectedModel={{ id: "model-1", name: "Narrator", version: "2" }}
        consent={{
          rightsAttested: true,
          consentReference: "consent-1",
          approvedBy: "reviewer-1",
        }}
        capabilities={activeCapabilities}
        onExport={vi.fn()}
      />,
    );

    expect(html).toContain("Export governed artifact");
    expect(html).toContain("Provider and model provenance");
    expect(html).toContain('disabled=""');
    expect(html).toContain("current workspace, tenant, source version, and voice authority are not verified");
  });

  it("explains runtime capability blockers instead of hiding the step", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={{ ...activeCapabilities, process: "RECOVERING" }}
        onProcess={vi.fn()}
      />,
    );

    expect(html).toContain("recovering and cannot start new work yet");
  });

  it.each([
    ["UNKNOWN", "Current capability readiness is unknown"],
    ["NOT_ADMITTED", "NOT_ADMITTED for the current host"],
    ["DENIED", "denied for the current request"],
  ] as const)("blocks processing when readiness is %s", (state, reason) => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={{ ...activeCapabilities, process: state }}
        onProcess={vi.fn()}
      />,
    );

    expect(html).toContain("Start processing");
    expect(html).toContain("disabled=\"\"");
    expect(html).toContain(reason);
  });

  it("does not treat a selected filename as a validated immutable processing source", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ fileName: "selected-but-not-uploaded.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
        onProcess={vi.fn()}
      />,
    );

    expect(html).toContain("Start processing");
    expect(html).toContain('disabled=""');
    expect(html).toContain(
      "Provide the exact tenant, artifact, and version identity, then have the host verify the current source and voice authority before any operation.",
    );
  });

  it.each([
    ["missing reference", undefined],
    ["blank tenant", { ...exactSourceVersion, tenantId: " " }],
    ["blank artifact", { ...exactSourceVersion, artifactId: "" }],
    ["blank version", { ...exactSourceVersion, versionId: "\t" }],
  ] as const)("blocks processing for an incomplete exact source version: %s", (_case, artifactVersionRef) => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ artifactId: "source-1", fileName: "source.wav", artifactVersionRef }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
        onProcess={vi.fn()}
      />,
    );

    expect(html).toContain("Start processing");
    expect(html).toContain('disabled=""');
    expect(html).toContain("Provide the exact tenant, artifact, and version identity");
  });

  it.each(["process", "review", "refine", "approve", "export"] as const)(
    "keeps the %s action disabled when the current source has no exact version tuple",
    (currentStep) => {
      const html = renderToStaticMarkup(
        <VoiceProductionWorkflow
          projectName="Voice campaign"
          currentStep={currentStep}
          completedSteps={["process", "review", "refine", "approve"]}
          source={{ artifactId: "source-1", fileName: "source.wav" }}
          consent={{ rightsAttested: true, consentReference: "consent-1" }}
          capabilities={activeCapabilities}
          onProcess={vi.fn()}
          onStepChange={vi.fn()}
          onApprove={vi.fn()}
          onExport={vi.fn()}
        />,
      );

      expect(html).toContain('disabled=""');
      expect(html).toContain("exact tenant, artifact, and version identity");
    },
  );

  it("displays an exact version tuple as provided and unverified", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="inspect"
        source={{ artifactVersionRef: exactSourceVersion, fileName: "source.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
        onStepChange={vi.fn()}
      />,
    );

    expect(html).toContain("Source version reference (provided, not verified)");
    expect(html).toContain("tenant-1 / source-1 / version-7");
  });

  it.each([
    ["NaN", Number.NaN],
    ["positive infinity", Number.POSITIVE_INFINITY],
    ["negative infinity", Number.NEGATIVE_INFINITY],
  ] as const)("does not present a non-finite source quality score as evaluated (%s)", (_label, qualityScore) => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="inspect"
        source={{ fileName: "source.wav", qualityScore }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
      />,
    );

    expect(html).toMatch(/<dt[^>]*>Quality<\/dt>\s*<dd[^>]*>Not evaluated<\/dd>/);
    expect(html).not.toContain(`${String(qualityScore)}%`);
  });

  it("keeps the existing percentage display for finite source quality scores", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="inspect"
        source={{ fileName: "source.wav", qualityScore: 0.8 }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
      />,
    );

    expect(html).toMatch(/<dt[^>]*>Quality<\/dt>\s*<dd[^>]*>80%<\/dd>/);
  });

  it("keeps process disabled even with a complete tuple until trusted exact-target authority is available", () => {
    const onProcess = vi.fn();
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ artifactVersionRef: exactSourceVersion, fileName: "source.wav" }}
        consent={{ rightsAttested: true, consentReference: "consent-1" }}
        hostConsentValidity="active"
        capabilities={activeCapabilities}
        onProcess={onProcess}
      />,
    );

    expect(html).toContain("Start processing");
    expect(html).toContain('disabled=""');
    expect(html).toContain("current workspace, tenant, source version, and voice authority are not verified");
    expect(onProcess).not.toHaveBeenCalled();
  });

  it("fails closed when no current capability observation is supplied", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        source={{ artifactVersionRef: exactSourceVersion, artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: false }}
        capabilities={{}}
        onProcess={vi.fn()}
      />,
    );

    expect(html).toContain("disabled=\"\"");
    expect(html).toContain("Current capability readiness is unknown");
  });

  it.each([
    [undefined, "Host capability observation for process: UNKNOWN."],
    ["UNKNOWN", "Host capability observation for process: UNKNOWN."],
    ["NOT_ADMITTED", "Host capability observation for process: NOT_ADMITTED."],
    ["DENIED", "Host capability observation for process: DENIED."],
  ] as const)("announces current host readiness without implying authority (%s)", (state, message) => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="process"
        consent={{ rightsAttested: false }}
        capabilities={state ? { process: state } : {}}
      />,
    );

    expect(html).toContain('role="status" aria-live="polite" aria-atomic="true"');
    expect(html).toContain(message);
    expect(html).toContain("does not verify current voice rights or consent");
  });

  it("labels user attestation as an input rather than proof of current voice authority", () => {
    const html = renderToStaticMarkup(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="approve"
        completedSteps={["process", "review"]}
        source={{ artifactId: "source-1", fileName: "source.wav" }}
        consent={{ rightsAttested: true, consentReference: "consent-1" }}
        capabilities={activeCapabilities}
        onApprove={vi.fn()}
      />,
    );

    expect(html).toContain("User assertion recorded; authority unverified");
    expect(html).toContain("This checkbox records a user assertion for review.");
    expect(html).toContain("does not verify current voice rights or consent");
  });

  it.each(["version", "tenant", "principal"] as const)("discards a late rights read when the %s changes", async (changed) => {
    let rejectOld!: (error: Error) => void;
    const oldRead = new Promise<never>((_resolve, reject) => { rejectOld = reject; });
    const list = vi.fn().mockReturnValueOnce(oldRead)
      .mockImplementation(async (artifactId: string, versionId: string) => emptyRightsListing(artifactId, versionId));
    const port = {
      principalId: "uploader-a", listRightsAttestations: list, createRightsAttestation: vi.fn(),
      getRightsAttestation: vi.fn(), confirmRightsAttestation: vi.fn(), revokeRightsAttestation: vi.fn(),
    };
    const initial = { tenantId: "tenant-a", artifactId: "source-a", versionId: "version-a" };
    const next = { ...initial, ...(changed === "version" ? { versionId: "version-b" } : {}),
      ...(changed === "tenant" ? { tenantId: "tenant-b" } : {}) };
    const nextPort = changed === "principal" ? { ...port, principalId: "uploader-b" } : port;
    const props = { projectName: "Voice", currentStep: "capture" as const, consent: { rightsAttested: false },
      capabilities: activeCapabilities };
    const { rerender, container } = render(<VoiceProductionWorkflow {...props}
      source={{ fileName: "source.wav", artifactVersionRef: initial }} sourceRightsPort={port} />);
    await waitFor(() => expect(list).toHaveBeenCalledTimes(1));
    rerender(<VoiceProductionWorkflow {...props} source={{ fileName: "source.wav", artifactVersionRef: next }} sourceRightsPort={nextPort} />);
    await waitFor(() => expect(list).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(container.querySelector("[data-admission]")).not.toBeNull());
    await act(async () => { rejectOld(new Error("Old source read failed")); });
    expect(container.querySelector("[data-admission]")).not.toBeNull();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("reads DEV_ONLY voice consent for the exact selected source version and keeps the human decision explicit", async () => {
    const rightsPort: DevRightsPort & { readonly principalId: string } = {
      principalId: "voice-uploader",
      listRightsAttestations: vi.fn(async (artifactId, artifactVersionId) => emptyRightsListing(artifactId, artifactVersionId)),
      createRightsAttestation: vi.fn(),
      getRightsAttestation: vi.fn(),
      confirmRightsAttestation: vi.fn(),
      revokeRightsAttestation: vi.fn(),
    };

    render(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="capture"
        source={{ fileName: "speaker.wav", artifactVersionRef: exactSourceVersion }}
        sourceRightsPort={rightsPort}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
      />,
    );

    await waitFor(() => expect(rightsPort.listRightsAttestations).toHaveBeenCalledWith("source-1", "version-7"));
    expect(screen.getByText(/These DEV_ONLY statements are bound to the exact source version/u)).toBeTruthy();
    expect(screen.getByText(/do not bind an operation-specific purpose/u)).toBeTruthy();
    expect(screen.getByText(/not a legal determination or production authorization/u)).toBeTruthy();
    expect(screen.getByText(/No rights statement exists for this exact version/u)).toBeTruthy();
    expect(screen.getByLabelText("VOICE_OR_LIKENESS_USE (needs a second person)")).toBeTruthy();
    expect((screen.getByRole("button", { name: "Record my statement" }) as HTMLButtonElement).disabled).toBe(true);
    expect(rightsPort.createRightsAttestation).not.toHaveBeenCalled();
    expect(rightsPort.confirmRightsAttestation).not.toHaveBeenCalled();
  });

  it("keeps exact-source consent UNKNOWN when the host rights lane is not connected", () => {
    render(
      <VoiceProductionWorkflow
        projectName="Voice campaign"
        currentStep="capture"
        source={{ fileName: "speaker.wav", artifactVersionRef: exactSourceVersion }}
        consent={{ rightsAttested: false }}
        capabilities={activeCapabilities}
      />,
    );

    expect(screen.getByText(/host has not connected its source rights lane/u).getAttribute("data-source-rights-state")).toBe("unknown");
    expect(screen.getByText(/No voice or likeness use is admitted here, and purpose-specific authorization is unavailable/u)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Record my statement" })).toBeNull();
  });

  it("keeps statement review bound to the selected voice source", async () => {
    const rightsPort: DevRightsPort & { readonly principalId: string } = {
      principalId: "reviewer",
      listRightsAttestations: vi.fn(async (artifactId, version) => emptyRightsListing(artifactId, version)),
      getRightsAttestation: vi.fn(async () => ({ status: 200, body: {
        scope: "DEV_ONLY", establishesApproval: false, attestationId: "statement-1",
        artifactId: "other-source", artifactVersionId: "version-7", contentSha256: "a".repeat(64),
        attestingPrincipalId: "uploader", attestedAt: "2026-12-17T10:00:00Z",
        statementKind: "IDENTIFIABLE_PERSON_CONSENT", origin: "HUMAN_DECLARATION", licenseProvenance: null,
        scopes: ["VOICE_OR_LIKENESS_USE"], basis: "Fixture statement",
        requiresSecondPersonConfirmation: true, status: "PENDING_CONFIRMATION", confirmation: null, revocation: null,
      } })),
      createRightsAttestation: vi.fn(), confirmRightsAttestation: vi.fn(), revokeRightsAttestation: vi.fn(),
    };
    render(<VoiceProductionWorkflow projectName="Voice campaign" currentStep="capture"
      source={{ fileName: "speaker.wav", artifactVersionRef: exactSourceVersion }}
      sourceRightsPort={rightsPort} consent={{ rightsAttested: false }} capabilities={activeCapabilities} />);
    await screen.findByText(/No rights statement exists for this exact version/u);
    fireEvent.change(screen.getByLabelText("Statement ID to review and confirm"), { target: { value: "statement-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Open statement" }));
    expect((await screen.findByRole("alert")).textContent).toMatch(/STATEMENT_SOURCE_MISMATCH/u);
    expect(screen.queryByRole("button", { name: /Confirm statement statement-1/u })).toBeNull();
    expect(rightsPort.confirmRightsAttestation).not.toHaveBeenCalled();
    expect(rightsPort.revokeRightsAttestation).not.toHaveBeenCalled();
  });
});
