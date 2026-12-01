#!/usr/bin/env node
/**
 * Deterministic, read-only candidate projections for GOV-03.
 *
 * These artifacts observe Media authority files; they do not resolve owners,
 * assert phase equivalence, or claim acceptance/currentness. The public Tools
 * validators are run against explicitly partial candidates and their exact
 * blockers are stored beside the generated observations.
 *
 * Usage: node scripts/generate-media-phase-projections.mjs [--check] [--strict]
 */
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { readFile, readdir, writeFile } from "node:fs/promises";
import { resolve, dirname, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { validateBusinessMeasureDefinitions, resolvePdp05DomainRuleProjection, resolvePdp05InvariantTrustOwnershipProjection } from "./lib/product-definition-domain-rule-mapping.mjs";
import { resolvePdp0FeatureReviewApplicability } from "./lib/pdp0-feature-review-applicability.mjs";
import { fingerprintPxdDecisionSection } from "./lib/pdp0-phase-scoped-source-fingerprints.mjs";

import { resolveExperienceDefinitionSemantics } from "./lib/media-experience-definition-mapping.mjs";
import { isPdp3ReferenceInStepScope, projectPdp3JourneyStepSemantics, resolvePdp1StateReference } from "./lib/pdp3-experience-journey-step-projection.mjs";
import { resolvePdp3BindingSourceRef } from "./lib/pdp3-journey-operation-binding.mjs";
import { validateMediaPublicTaxonomyCandidates } from "./lib/media-public-taxonomy-candidates.mjs";
import { validateTypedComponentContracts } from "./lib/pdp-design-composition-validator.mjs";
import { validateProductDefinitionTimestampProvenance } from "./lib/product-definition-authored-timestamp-provenance.mjs";
import { buildLocalViewObservationStateProjection } from "./lib/pdp3-view-observation-state-projection.mjs";
import { buildPdp3ComponentSourceDispositions } from "./lib/pdp3-component-source-dispositions.mjs";
import { projectPdp3TransitionCandidates } from "./lib/pdp3-transition-projection.mjs";
import { preserveGeneratedProjectionTimestamps } from "./lib/preserve-generated-projection-timestamps.mjs";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const toolsRequire = createRequire(resolve(root, "../ghatana-tools/package.json"));
const { parse } = toolsRequire("yaml");
const Ajv2020 = toolsRequire("ajv/dist/2020.js").default;
const Ajv = toolsRequire("ajv").default;
const addFormats = toolsRequire("ajv-formats").default;
const contractSourceRoot = resolve(root, "../ghatana-tools/libs/product-development");
async function loadContract(packageName, sourcePackage, entrypoint) {
  try {
    return { module: await import(packageName), binding: "installed-public-package-export" };
  } catch (error) {
    if (error?.code !== "ERR_MODULE_NOT_FOUND") throw error;
    // Some packed snapshots ship the schema but omit dist/. In that case
    // invoke the sibling package's public src/index.ts entrypoint directly.
    return {
      module: await import(new URL(`file://${resolve(contractSourceRoot, sourcePackage, entrypoint)}`)),
      binding: "sibling-public-source-entrypoint (installed dist unavailable)",
    };
  }
}
const [experienceLanguageContract] = await Promise.all([
  loadContract("@ghatana/experience-language", "experience-language", "src/index.ts"),
]);
const experienceSpecificationContract = {
  module: await import(new URL(`file://${resolve(contractSourceRoot, "experience-specification", "src/index.ts")}`)),
  binding: "sibling public source entrypoint; installed snapshot may predate enum source contract",
};
// ProductDefinition's local public source includes X-01's optional timestamps
// and plural journey actors. The installed package can lag this source until
// publication, so validate the source API and retain installed-artifact
// verification as an explicit pending gate.
const productDefinitionContract = {
  module: await import(new URL(`file://${resolve(contractSourceRoot, "product-definition", "src/index.ts")}`)),
  binding: "sibling public source entrypoint; package publication and installed-artifact verification pending",
};
const checkOnly = process.argv.includes("--check");
const strict = process.argv.includes("--strict");
const onlyDefinitionArg = process.argv.find((argument) => argument.startsWith("--only="));
const onlyDefinition = onlyDefinitionArg?.slice("--only=".length);
const businessIntentMeasureId = (businessIntentId) => `${businessIntentId}.measure`;

const definitions = [
  {
    name: "product-definition",
    output: ".product-experience/pdp-0-product-truth/generated/product-definition.candidate.json",
    schemaPackage: "@ghatana/product-definition",
    schemaPath: "../ghatana-tools/libs/product-development/product-definition/schemas/product-definition.v1.schema.json",
    schemaVersion: productDefinitionContract.module.PRODUCT_DEFINITION_SCHEMA_VERSION,
    validator: productDefinitionContract.module.validateProductDefinition,
    validatorBinding: productDefinitionContract.binding,
    schemaDialect: "2020",
    sources: [
      ".product-experience/pdp-0-product-truth/PRODUCT-TRUTH.md",
      ".product-experience/pdp-0-product-truth/constitution.yaml",
      ".product-experience/pdp-1-domain-data/state-adjudication.yaml",
      ".product-experience/pdp-1-domain-data/authority.yaml",
      ".product-experience/pdp-1-domain-data/privacy.yaml",
      ".product-experience/pdp-0-product-truth/goals-jtbd.yaml",
      ".product-experience/pdp-0-product-truth/profile-semantics.yaml",
      ".product-experience/pdp-0-product-truth/intent-resolutions.yaml",
      ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml",
      ".product-experience/pdp-0-product-truth/capabilities.yaml",
      ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml",
      ".product-experience/pdp-0-product-truth/campaign-extensions.yaml",
      ".product-experience/pdp-1-domain-data/domain-objects.yaml",
      ".product-experience/pdp-0-product-truth/requirements.yaml",
      ".product-experience/pdp-0-product-truth/policy-authority-model.yaml",
      ".product-experience/pdp-0-product-truth/journey-catalog.yaml",
      ".product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml",
      ".product-experience/pdp-0-product-truth/quality-policy.yaml",
      ".product-experience/pdp-0-product-truth/reuse-decisions.yaml",
      ".product-experience/source-manifest.yaml",
      ".product-experience/pdp-0-product-truth/nonfunctional-requirements.yaml",
      ".product-experience/pdp-0-product-truth/policy-authority-model.yaml",
      ".product-experience/pdp-0-product-truth/applications-channels.yaml",
      ".product-experience/pdp-0-product-truth/domain-model.yaml",
      ".product-experience/pdp-0-product-truth/qualification-policy.yaml",
      ".product-experience/decision-log.md",
      "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-501-disposition-crosswalk.json",
      "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-audit-aq-traceability.json",
      "docs/implementation/verification/pdp-38/p0-caption-import-current-source-review-pxd209.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd212.json",
      "docs/implementation/verification/pdp-38/p0-caption-import-current-source-review-pxd212.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd213.json",
      "docs/implementation/verification/pdp-38/p0-caption-import-current-source-review-pxd213.json",
      "docs/implementation/verification/pdp-38/p0-capability-meaning-20-leaf-current-source-review-pxd216.json",
      "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd216.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd218.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd222.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd225.json",
      "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd223.json",
      "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd225.json",
      ".product-experience/pdp-1-domain-data/decisions.yaml",
      ".product-experience/pdp-1-domain-data/events.yaml",
      ".product-experience/pdp-1-domain-data/evidence.yaml",
      ".product-experience/pdp-1-domain-data/interoperability.yaml",
      ".product-experience/pdp-1-domain-data/offline-sync.yaml",
      ".product-experience/pdp-1-domain-data/relationships.yaml",
      ".product-experience/pdp-1-domain-data/states.yaml",
      ".product-experience/pdp-1-domain-data/transitions.yaml",
      ".product-experience/pdp-1-domain-data/transition-guard-contracts.yaml",
      ".product-experience/pdp-1-domain-data/value-objects.yaml",
      ".product-experience/pdp-1-domain-data/versioning.yaml",
      ".product-experience/pdp-2-design-interface-system/accessibility.yaml",
      ".product-experience/pdp-2-design-interface-system/animation-simulation-grammar.yaml",
      ".product-experience/pdp-2-design-interface-system/localization-content.yaml",
      ".product-experience/pdp-2-design-interface-system/typography-layout.yaml",
      "docs/implementation/verification/pdp-38/feature-review-45-clause-material-review.json",
      "docs/implementation/verification/pdp-38/feature-review-45-clause-reference-correction.json",
      "docs/implementation/verification/pdp-38/feature-review-quality-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-audio-defects-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-audio-naturalness-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-animation-property-owner-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-policy-authority-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-cli-channel-current-source-observation.json",
      "docs/implementation/verification/pdp-38/feature-review-qualification-policy-current-source-observation.json",
      "docs/implementation/verification/pdp-38/p0-capability-intent-owner-binding-current-source-observation.json",
      "docs/implementation/verification/pdp-38/p0-capability-semantic-current-source-review.json",
      "docs/implementation/verification/pdp-38/p0-existing-operation-semantic-corrections-current-source-review.json",
      "docs/implementation/verification/pdp-38/p0-upload-byte-length-minimum-current-source-review.json",
      "docs/implementation/verification/pdp-38/p0-capability-corrections-current-source-review-current.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review.json",
      "docs/implementation/verification/pdp-38/p0-quality-current-source-review-current.json",
      ".product-experience/explorer/tools-binding.yaml",
    ],
    candidate: async (sources) => {
      const source = (name) => sources.find((entry) => entry.sourceRef.endsWith(`/${name}`))?.content ?? {};
      const textSource = (name) => sources.find((entry) => entry.sourceRef.endsWith(`/${name}`))?.text ?? "";
      const productTruth = textSource("PRODUCT-TRUTH.md");
      const missionSection = productTruth.match(/## Mission and intended outcomes\s+([\s\S]*?)(?=\n## )/u)?.[1] ?? "";
      const missionStatement = missionSection.split(/\n\s*\n/u)[0]?.replace(/\s+/gu, " ").trim() ?? "";
      const goals = source("goals-jtbd.yaml");
      const constitution = source("constitution.yaml");
      const stateAdjudication = source("state-adjudication.yaml");
      const intentResolutions = source("intent-resolutions.yaml");
      const actorSource = source("actors-responsibilities.yaml");
      const p1Authority = source("authority.yaml");
      const p1Privacy = source("privacy.yaml");
      const capabilities = source("capabilities.yaml");
      const requirements = source("requirements.yaml");
      const journeys = source("journey-catalog.yaml");
      const journeyActorResolutions = source("journey-actor-resolutions.yaml");
      const p0SecurityProjection = resolvePdp05InvariantTrustOwnershipProjection({
        constitution,
        p0Actors: actorSource,
        privacy: p1Privacy,
        authority: p1Authority,
        sourceDocuments: Object.fromEntries(sources.filter((entry) => entry.sourceRef.endsWith(".yaml")).map((entry) => [entry.sourceRef, entry.content])),
      });
      const invariantRecords = p0SecurityProjection.invariants;
      const trustContextRecords = p0SecurityProjection.trustContexts;
      const ownershipRuleRecords = p0SecurityProjection.ownershipRules;
      const nfr = source("nonfunctional-requirements.yaml");
      const policy = source("policy-authority-model.yaml");
      const featureReviewSource = source("applications-channels.yaml");
      const reviewedFeatureArtifactText = textSource("feature-review-45-clause-material-review.json");
      const reviewedFeatureArtifact = JSON.parse(reviewedFeatureArtifactText);
      const reviewedFeatureReferenceCorrectionText = textSource("feature-review-45-clause-reference-correction.json");
      const reviewedFeatureReferenceCorrection = JSON.parse(reviewedFeatureReferenceCorrectionText);
      const qualityMetricObservationPaths = [
        "feature-review-quality-current-source-observation.json",
        "feature-review-audio-defects-current-source-observation.json",
        "feature-review-audio-naturalness-current-source-observation.json",
      ];
      const qualityMetricObservations = qualityMetricObservationPaths.map((name) => {
        const text = textSource(name);
        return { text, artifact: JSON.parse(text) };
      });
      const qualityPolicySourceText = textSource("quality-policy.yaml");
      const qualityCurrentSourceReviewText = textSource("p0-quality-current-source-review-current.json");
      const qualityCurrentSourceReview = JSON.parse(qualityCurrentSourceReviewText);
      const captionImportCurrentSourceReviewText = textSource("p0-caption-import-current-source-review-pxd209.json");
      const captionImportCurrentSourceReview = JSON.parse(captionImportCurrentSourceReviewText);
      const pxd222QualityCurrentSourceReviewText = textSource("p0-quality-current-source-review-pxd222.json");
      const pxd222QualityCurrentSourceReview = JSON.parse(pxd222QualityCurrentSourceReviewText);
      const pxd225QualityCurrentSourceReviewText = textSource("p0-quality-current-source-review-pxd225.json");
      const pxd225QualityCurrentSourceReview = JSON.parse(pxd225QualityCurrentSourceReviewText);
      const pxd213CaptionImportCurrentSourceReviewText = textSource("p0-caption-import-current-source-review-pxd213.json");
      const pxd213CaptionImportCurrentSourceReview = JSON.parse(pxd213CaptionImportCurrentSourceReviewText);
      const qualityCurrentSourceFingerprintPaths = [
        ".product-experience/pdp-0-product-truth/requirements.yaml",
        ".product-experience/pdp-0-product-truth/campaign-extensions.yaml",
        ".product-experience/pdp-0-product-truth/capabilities.yaml",
        ".product-experience/pdp-0-product-truth/quality-policy.yaml",
        ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml",
        ".product-experience/pdp-0-product-truth/applications-channels.yaml",
        "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-501-disposition-crosswalk.json",
        "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-audit-aq-traceability.json",
        "docs/implementation/verification/pdp-38/p0-caption-import-current-source-review-pxd209.json",
      ];
      const qualityCurrentSourceFingerprints = qualityCurrentSourceFingerprintPaths.map((sourceRef) => [sourceRef,
        createHash("sha256").update(textSource(sourceRef.split("/").at(-1)), "utf8").digest("hex")]);
      const decisionLogText = textSource("decision-log.md");
      for (const decisionId of ["PXD-207", "PXD-208", "PXD-209"]) qualityCurrentSourceFingerprints.push([
        `.product-experience/decision-log.md#${decisionId}-section`, fingerprintPxdDecisionSection(decisionLogText, decisionId).sha256,
      ]);
      const pxd222CurrentSourcePaths = [
        ".product-experience/pdp-0-product-truth/capabilities.yaml",
        ".product-experience/pdp-0-product-truth/quality-policy.yaml",
        ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml",
        ".product-experience/pdp-0-product-truth/goals-jtbd.yaml",
        ".product-experience/pdp-0-product-truth/requirements.yaml",
        "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-501-disposition-crosswalk.json",
        "docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-audit-aq-traceability.json",
        "docs/implementation/verification/pdp-38/p0-caption-import-current-source-review-pxd213.json",
        "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd212.json",
        "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd213.json",
        "docs/implementation/verification/pdp-38/p0-capability-meaning-20-leaf-current-source-review-pxd216.json",
        "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd216.json",
        "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd218.json",
        "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd223.json",
        "docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd222.json",
        "docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd225.json",
      ];
      const pxd222CurrentSourceTexts = Object.fromEntries(pxd222CurrentSourcePaths.map((sourceRef) => [sourceRef, textSource(sourceRef.split("/").at(-1))]));
      pxd222CurrentSourceTexts[".product-experience/source-manifest.yaml"] = textSource("source-manifest.yaml");
      pxd222CurrentSourceTexts[".product-experience/pdp-0-product-truth/reuse-decisions.yaml"] = textSource("reuse-decisions.yaml");
      pxd222CurrentSourceTexts[".product-experience/decision-log.md"] = decisionLogText;
      const qualificationPolicyObservationText = textSource("feature-review-qualification-policy-current-source-observation.json");
      const qualificationPolicyObservation = JSON.parse(qualificationPolicyObservationText);
      const qualificationPolicySourceText = textSource("qualification-policy.yaml");
      const capabilityIntentOwnerBindingObservationText = textSource("p0-capability-intent-owner-binding-current-source-observation.json");
      const capabilityIntentOwnerBindingObservation = JSON.parse(capabilityIntentOwnerBindingObservationText);
      const capabilitiesSourceText = textSource("capabilities.yaml");
      const capabilitySemanticReviewText = textSource("p0-capability-semantic-current-source-review.json");
      const capabilitySemanticReview = JSON.parse(capabilitySemanticReviewText);
      const p0CurrentSourceCorrectionText = textSource("p0-existing-operation-semantic-corrections-current-source-review.json");
      const p0CurrentSourceCorrection = JSON.parse(p0CurrentSourceCorrectionText);
      const p0UploadByteLengthCorrectionText = textSource("p0-upload-byte-length-minimum-current-source-review.json");
      const p0UploadByteLengthCorrection = JSON.parse(p0UploadByteLengthCorrectionText);
      const p0CapabilityCorrectionsCurrentSourceReviewText = textSource("p0-capability-corrections-current-source-review-current.json");
      const p0CapabilityCorrectionsCurrentSourceReview = JSON.parse(p0CapabilityCorrectionsCurrentSourceReviewText);
      const animationRelationshipObservationText = textSource("feature-review-animation-property-owner-current-source-observation.json");
      const animationRelationshipObservation = JSON.parse(animationRelationshipObservationText);
      const textToImageObservationText = textSource("feature-review-current-source-observation.json");
      const textToImageObservation = JSON.parse(textToImageObservationText);
      const policyAuthorityObservationText = textSource("feature-review-policy-authority-current-source-observation.json");
      const policyAuthorityObservation = JSON.parse(policyAuthorityObservationText);
      const policyAuthoritySourceText = textSource("policy-authority-model.yaml");
      const cliChannelObservationText = textSource("feature-review-cli-channel-current-source-observation.json");
      const cliChannelObservation = JSON.parse(cliChannelObservationText);
      const applicationsChannelsSourceText = textSource("applications-channels.yaml");
      const relationshipSourceText = textSource("relationships.yaml");
      resolvePdp0FeatureReviewApplicability({
        applicability: featureReviewSource.ownerFeatureReviewApplicability,
        requirements,
        capabilities,
        requirePxd225Currentness: true,
        capabilityCrosswalk: source("capability-leaf-review.yaml").ownerCapabilityLeafAdjudication,
        channels: [...featureReviewSource.channels, ...featureReviewSource.ownerDefinedChannels.records],
        sourceDocuments: Object.fromEntries(sources.filter((entry) => entry.sourceRef.endsWith(".yaml")).map((entry) => [entry.sourceRef, entry.content])),
        reviewedMaterialArtifact: reviewedFeatureArtifact,
        reviewedMaterialArtifactText: reviewedFeatureArtifactText,
        capabilityIntentOwnerBindingObservation,
        capabilityIntentOwnerBindingObservationText,
        capabilitySemanticReview,
        capabilitySemanticReviewText,
        p0CurrentSourceCorrection,
        p0CurrentSourceCorrectionText,
        p0UploadByteLengthCorrection,
        p0UploadByteLengthCorrectionText,
        p0CapabilityCorrectionsCurrentSourceReview,
        p0CapabilityCorrectionsCurrentSourceReviewText,
        capabilitiesSourceText,
        qualityPolicySourceText,
        qualityMetricObservations,
        qualityCurrentSourceReview,
        qualityCurrentSourceReviewText,
        qualityCurrentSourceFingerprints,
        captionImportCurrentSourceReview,
        captionImportCurrentSourceReviewText,
        pxd222QualityCurrentSourceReview,
        pxd222QualityCurrentSourceReviewText,
        pxd225QualityCurrentSourceReview,
        pxd225QualityCurrentSourceReviewText,
        pxd213CaptionImportCurrentSourceReview,
        pxd213CaptionImportCurrentSourceReviewText,
        pxd222CurrentSourceTexts,
        requirementsSourceText: textSource("requirements.yaml"),
        decisionLogSourceText: textSource("decision-log.md"),
        animationRelationshipObservation,
        animationRelationshipObservationText,
        relationshipSourceText,
        textToImageObservation,
        textToImageObservationText,
        qualificationPolicyObservation,
        qualificationPolicyObservationText,
        qualificationPolicySourceText,
        policyAuthorityObservation,
        policyAuthorityObservationText,
        policyAuthoritySourceText,
        cliChannelObservation,
        cliChannelObservationText,
        applicationsChannelsSourceText,
        reviewedReferenceCorrectionArtifact: reviewedFeatureReferenceCorrection,
        reviewedReferenceCorrectionArtifactText: reviewedFeatureReferenceCorrectionText,
      });
      const intentResolutionById = new Map((intentResolutions.intents ?? []).map((resolution) => [resolution.id, resolution]));
      const resolvedUserIntents = (goals.intents ?? []).flatMap((intent) => {
        const resolution = intentResolutionById.get(intent.id);
        if (resolution?.actorStatus !== "resolved" || typeof resolution.actorRef !== "string" || !["must", "should", "could", "wont"].includes(resolution.priority)) return [];
        return [{ id: intent.id, actor: resolution.actorRef, intent: intent.description, priority: resolution.priority }];
      });
      const resolvedUserIntentIds = new Set(resolvedUserIntents.map((intent) => intent.id));
      const unresolvedUserIntentIds = (goals.intents ?? []).filter((intent) => !resolvedUserIntentIds.has(intent.id)).map((intent) => intent.id);
      const userIntentsFullyResolved = unresolvedUserIntentIds.length === 0;
      const intentTracesWithUnresolvedTargets = (requirements.requirements ?? []).flatMap((requirement) => {
        const unresolvedIntentRefs = (requirement.traceToIntentIds ?? []).filter((intentId) => !resolvedUserIntentIds.has(intentId));
        return unresolvedIntentRefs.length ? [{ requirementId: requirement.id, unresolvedIntentRefs }] : [];
      });
      const unresolvedIntentTraceRefCount = intentTracesWithUnresolvedTargets.reduce((count, entry) => count + entry.unresolvedIntentRefs.length, 0);
      const requirementsFullyResolved = intentTracesWithUnresolvedTargets.length === 0;
      const requirementTraceDispositionCounts = (requirements.requirements ?? []).reduce((counts, requirement) => {
        const refs = requirement.traceToIntentIds ?? [];
        const resolvedCount = refs.filter((intentId) => resolvedUserIntentIds.has(intentId)).length;
        if (refs.length && resolvedCount === refs.length) counts.fullyResolved++;
        else if (resolvedCount > 0) counts.partial++;
        else counts.unresolved++;
        return counts;
      }, { fullyResolved: 0, partial: 0, unresolved: 0 });
      const journeyResolutionById = new Map((journeyActorResolutions.journeys ?? []).map((resolution) => [resolution.id, resolution]));
      const projectedJourneys = (journeys.journeys ?? []).flatMap((journey) => {
        const resolution = journeyResolutionById.get(journey.id);
        if (!resolution || !Array.isArray(resolution.collaboratorActorRefs) || resolution.collaboratorActorRefs.length === 0) return [];
        return [{
          id: journey.id,
          name: journey.title,
          ...(resolution.actorStatus === "resolved" && typeof resolution.initiatingActorRef === "string"
            ? { actorRef: resolution.initiatingActorRef }
            : {}),
          actorRefs: resolution.collaboratorActorRefs,
          steps: [journey.preconditions, journey.completion],
          ...(journey.outcomeRefs?.length === 1 ? { desiredOutcomeRef: journey.outcomeRefs[0] } : {}),
        }];
      });
      const unresolvedJourneyIds = (journeys.journeys ?? []).filter((journey) => journeyResolutionById.get(journey.id)?.actorStatus !== "resolved").map((journey) => journey.id);
      const journeyInitiatorsFullyResolved = unresolvedJourneyIds.length === 0;
      const businessIntentMeasureProposals = (goals.businessIntents ?? [])
        .filter(({ measuredBy }) => typeof measuredBy === "string" && measuredBy.trim().length > 0)
        .map(({ id, measuredBy }) => ({
          businessIntentId: id,
          successMeasureId: businessIntentMeasureId(id),
          description: measuredBy,
        }));
      const businessIntentMeasureIdById = new Map(businessIntentMeasureProposals
        .map(({ businessIntentId, successMeasureId }) => [businessIntentId, successMeasureId]));
      validateBusinessMeasureDefinitions(goals, capabilities, source("profile-semantics.yaml"),
        Object.fromEntries(sources.filter((entry) => entry.sourceRef.endsWith(".yaml")).map((entry) => [entry.sourceRef, entry.content])));
      const businessMeasureContracts = new Map((goals.successMeasureContracts?.records ?? [])
        .map((record) => [record.id, record]));
      const domainRuleRecords = resolvePdp05DomainRuleProjection({
        p0Records: constitution.domainRules?.records ?? [],
        p1Projection: stateAdjudication.ownerDefinedProductDefinitionDomainRules,
        ownerDecisions: stateAdjudication.ownerAcceptedPolicyDecisions,
        sourceDocuments: Object.fromEntries(sources.map(({ sourceRef, content }) => [sourceRef, content])),
      });
      const actors = actorSource.actors ?? [];
      return {
        id: "media.product-definition",
        subjectId: capabilities.productId,
        schemaVersion: productDefinitionContract.module.PRODUCT_DEFINITION_SCHEMA_VERSION,
        purpose: {
          id: "media.purpose",
          statement: missionStatement,
          forWhom: `Canonical actor records: ${actors.map((actor) => actor.id).join(", ")}.`,
        },
        scope: {
          id: "media.scope",
          description: goals.scopeStatement,
          inclusions: goals.scope?.includedFamilies ?? [],
          exclusions: goals.scope?.exclusionsFromMediaAuthority ?? [],
        },
        nonGoals: (goals.nonGoals ?? []).map(({ id, description, reason }) => ({ id, description, reason })),
        actors: actors.map((actor) => ({
          id: actor.id,
          name: actor.id.replace(/^media\./u, "").replaceAll("-", " "),
          kind: ({ human: "person", "machine-client": "system", "product-runtime": "system", "external-service": "external-service" })[
            actorSource.principals?.find((principal) => principal.id === actor.principalRef)?.kind
          ] ?? "system",
          description: `${actor.outcome} ${actor.authorityBoundary}`,
          responsibilities: actor.responsibilities ?? [],
        })),
        responsibilities: actors.flatMap((actor) => (actor.responsibilities ?? []).map((description, index) => ({
          id: `${actor.id}.responsibility.${index + 1}`,
          description,
          owner: actor.id,
        }))),
        userIntents: resolvedUserIntents,
        businessIntents: (goals.businessIntents ?? []).map(({ id, description }) => ({
          id,
          description,
          ...(businessIntentMeasureIdById.has(id) ? { measuredBy: businessIntentMeasureIdById.get(id) } : {}),
        })),
        desiredOutcomes: (goals.outcomes ?? []).map((outcome) => ({
          id: outcome.id,
          description: outcome.outcome,
          ...(outcome.actorRefs?.length === 1 ? { actorRef: outcome.actorRefs[0] } : {}),
        })),
        capabilities: (capabilities.capabilities ?? []).map((capability) => ({
          id: capability.id,
          name: capability.label,
          description: capability.outcome,
          requirementRefs: capability.requirementIds ?? [],
        })),
        requirements: [
          ...(requirements.requirements ?? []).map((requirement) => ({
          id: requirement.id,
          statement: requirement.statement,
          kind: requirement.kind,
          priority: requirement.priority,
            traceToIntentIds: (requirement.traceToIntentIds ?? []).filter((intentId) => resolvedUserIntentIds.has(intentId)),
          })),
          ...(nfr.requirements ?? []).map((requirement) => ({
            id: requirement.id,
            statement: requirement.statement,
            kind: "non-functional",
            priority: requirement.priority,
            traceToIntentIds: [],
          })),
        ],
        domainRules: domainRuleRecords.map(({ id, name, rule, rationale }) => ({ id, name, rule, rationale })),
        policies: (policy.productPolicy?.enforcementPoints ?? []).map((point, index) => ({
          id: `media.policy.enforcement.${index + 1}`,
          name: point.point,
          description: `Required checks: ${(point.requiredChecks ?? []).join(", ")}. Failure behavior: ${point.failure}`,
          enforcement: "strict",
        })),
        invariants: invariantRecords.map(({ id, statement, violation }) => ({ id, statement, violation })),
        journeys: projectedJourneys,
        trustContexts: trustContextRecords.map((context) => ({
          id: context.id,
          level: context.trustLevel,
          description: `${context.dataSensitivity}; ${context.effectScope}. ${context.auditRationale}`,
          auditRequired: context.auditRequired,
        })),
        successMeasures: businessIntentMeasureProposals.map(({ businessIntentId, successMeasureId, description }) => {
          const contract = businessMeasureContracts.get(successMeasureId);
          return {
            id: successMeasureId,
            description,
            ...(contract ? {
              metric: `${contract.metric} (unit: ${contract.unit}; denominator: ${contract.denominator}; applicability: ${contract.applicability}; acceptance: ${contract.acceptanceCriterion}; evidence: ${contract.evidenceMethod}; numerator: ${contract.numerator}; calculation: ${contract.calculation}; value unit: ${contract.valueUnit}; outcomes: ${contract.outcomeRefs.join(", ")}; capability trace: ${contract.capabilityRefs.join(", ")}; profile axes: ${contract.profileAxisRefs.join(", ")}; profile binding: ${contract.profileBinding}; baseline policy: ${contract.baselinePolicy}; target policy: ${contract.targetPolicy}; population: ${contract.populationEnumeration})`,
              baseline: contract.baseline,
              target: contract.target,
            } : {}),
          };
        }),
        ownershipRules: ownershipRuleRecords.map((rule) => ({
          id: rule.id,
          concern: rule.concern,
          owner: rule.accountableRoleRef,
        })),
        _mappingReview: {
          omittedCollections: {
            domainRules: `${domainRuleRecords.length} source rules map from bounded PDP-1 owner definitions joined field-for-field to constitution.yaml#domainRules/records and exact state-adjudication.yaml#ownerAcceptedPolicyDecisions values under PXD-035. PDP-1 remains semantic authority; this is a ProductDefinition projection only. Proposal-only machine/transition records remain excluded; P0-010 independent review remains pending.`,
            journeys: journeyInitiatorsFullyResolved
              ? `All ${(journeys.journeys ?? []).length} initiating actorRefs have source-bound P0-04 decisions; all collaborator actorRefs are directly projected. Independent review remains pending.`
              : `${unresolvedJourneyIds.length} initiating actorRefs remain omitted because P0-04 did not select one; all collaborator actorRefs are directly projected. Independent review remains pending.`,
            timestamps: "createdAt and updatedAt are optional authored metadata; omitted intentionally because no Media source provides timestamp provenance.",
            userIntents: `${resolvedUserIntents.length} of ${(goals.intents ?? []).length} intents map from explicit P0-04 actor/priority decisions; ${unresolvedUserIntentIds.length} actor resolutions remain unresolved. Independent review is pending.`,
          },
          mappedCollections: {
            invariants: `${invariantRecords.length} exact statement/violation records from constitution.yaml; P0-010 review pending.`,
            trustContexts: `${trustContextRecords.length} contexts directly map trustLevel, dataSensitivity, effectScope, and auditRequired; P0-010 review pending.`,
            ownershipRules: `${ownershipRuleRecords.length} concerns map to exact accountableRoleRef owner IDs; contractOwner and executionAuthority remain separate source evidence and are not folded into owner/delegatedTo.`,
            userIntents: `${resolvedUserIntents.length} of ${(goals.intents ?? []).length} source intents have exact actor/priority decisions; P0-010 independent review pending.`,
            journeys: `${projectedJourneys.length} of ${(journeys.journeys ?? []).length} source journeys have exact representative initiators; all source collaborator actors remain projected; P0-010 independent review pending.`,
            businessIntentMeasures: `${businessIntentMeasureProposals.length} source businessIntent.measuredBy statements are projected as exact description-only proposals with deterministic IDs; no metric, profile applicability, target, baseline, qualitative acceptance criterion, or qualification is asserted.`,
            successMeasures: `${businessIntentMeasureProposals.length} source-bound measures project their authored metric, unit, denominator, applicability, acceptance criterion, evidence method, and explicit NOT_EVALUATED/NOT_SET baseline/target fields. No numeric result or qualification is asserted; PXD-048 accepts the source crosswalk and calculation definition; measured population, independent calibration, and qualification remain NOT_EVALUATED.`,
          },
          businessIntentMeasureProposals: businessIntentMeasureProposals.map((proposal) => ({
            ...proposal,
            sourceRef: "goals-jtbd.yaml#/businessIntents",
            sourceField: "measuredBy",
            contractRef: `.product-experience/pdp-0-product-truth/goals-jtbd.yaml#/successMeasureContracts/records[${proposal.successMeasureId}]`,
            contract: businessMeasureContracts.get(proposal.successMeasureId) ?? null,
            disposition: "SOURCE_DEFINED_MEASUREMENT_CONTRACT; TARGET_NOT_SET; BASELINE_AND_QUALIFICATION_NOT_EVALUATED; COORDINATOR_AND_INDEPENDENT_REVIEW_PENDING",
          })),
          ownershipRuleDetails: ownershipRuleRecords.map((rule) => ({
            id: rule.id,
            accountableRoleRef: rule.accountableRoleRef,
            executionAuthority: rule.executionAuthority,
            contractOwner: rule.contractOwner ?? null,
            bindingStatus: rule.bindingStatus ?? null,
          })),
          fieldDispositions: {
            id: { status: "DETERMINISTIC_CANDIDATE_IDENTIFIER", source: "projection generator; no canonical ProductDefinition ID source" },
            subjectId: { status: "DIRECT_SOURCE_COPY", source: "capabilities.yaml#productId" },
            schemaVersion: { status: "PUBLIC_CONTRACT_CONSTANT", source: "@ghatana/product-definition#PRODUCT_DEFINITION_SCHEMA_VERSION" },
            purpose: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "PRODUCT-TRUTH.md mission paragraph and actors-responsibilities.yaml actors" },
            scope: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "goals-jtbd.yaml scopeStatement, includedFamilies, exclusionsFromMediaAuthority" },
            nonGoals: { status: "OWNER_SELECTED_DIRECT_MAPPING; P0-010_REVIEW_PENDING", source: "goals-jtbd.yaml#nonGoals explicit Media product-owner decisions with schema reason fields" },
            actors: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "actors-responsibilities.yaml actors and principals" },
            responsibilities: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "actors-responsibilities.yaml actors[].responsibilities" },
            userIntents: { status: userIntentsFullyResolved ? "DIRECT_SOURCE_MAPPING; OWNER_DECISION_RECORDED; INDEPENDENT_REVIEW_PENDING" : `PARTIAL_DIRECT_MAPPING; ${unresolvedUserIntentIds.length}_ACTOR_RESOLUTIONS_OPEN; INDEPENDENT_REVIEW_PENDING`, source: "goals-jtbd.yaml#intents joined by exact id to intent-resolutions.yaml#intents" },
            businessIntents: { status: "OWNER_SELECTED_DIRECT_MAPPING; P0-010_REVIEW_PENDING", source: "goals-jtbd.yaml#businessIntents explicit owner-selected business outcomes and measures" },
            desiredOutcomes: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "goals-jtbd.yaml outcomes" },
            capabilities: { status: "DIRECT_SOURCE_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "capabilities.yaml capability leaves and exact requirementRefs" },
            requirements: { status: requirementsFullyResolved ? "DIRECT_SOURCE_MAPPING; ALL_INTENT_TARGETS_RESOLVED" : `PARTIAL_DIRECT_MAPPING; ${intentTracesWithUnresolvedTargets.length}_REQUIREMENTS_HAVE_UNRESOLVED_INTENT_TARGETS`, source: "requirements.yaml#requirements[].traceToIntentIds filtered to the exact resolved ProductDefinition userIntents" },
            domainRules: { status: `${domainRuleRecords.length}_BOUNDED_PDP1_OWNER_DECISIONS_PROJECTED; PXD-035_ACCEPTED; P0-010_INDEPENDENT_REVIEW_PENDING`, source: "constitution.yaml#domainRules/records joined field-for-field to state-adjudication.yaml#ownerDefinedProductDefinitionDomainRules/records and exact accepted ownerDecision values; proposal-only state/transition records excluded" },
            policies: { status: "DIRECT_FAIL_CLOSED_ENFORCEMENT_MAPPING; OWNER_ACCEPTANCE_PENDING", source: "policy-authority-model.yaml productPolicy.enforcementPoints requiredChecks and explicit failure behavior" },
            invariants: { status: "DIRECT_P0_TEXT_WITH_EXACT_P1_MAPPING_AND_OWNER_BOUNDARIES; P0-010_REVIEW_PENDING", source: "constitution.yaml#invariants.records joined by exact projectionTargetRef to privacy.yaml#ownerDefinedPdp05InvariantMappings/records; source refs resolve against current PDP-1 privacy/authority and P0 policy sources" },
            journeys: { status: `DIRECT_MULTI_ACTOR_MAPPING; ${unresolvedJourneyIds.length}_OPTIONAL_INITIATING_ACTORS_UNRESOLVED; INDEPENDENT_REVIEW_PENDING`, source: "journey-catalog.yaml#journeys joined by exact id to journey-actor-resolutions.yaml#journeys#collaboratorActorRefs; actorRef only when initiatingActorRef is resolved" },
            trustContexts: { status: "DIRECT_P0_CLASS_WITH_EXACT_P1_SOURCE_MAPPING_OR_EXPLICIT_NONAPPLICABILITY; P0-010_REVIEW_PENDING", source: "actors-responsibilities.yaml#trustContexts.contexts joined to authority.yaml#ownerDefinedPdp05TrustAndOwnership/trustContexts by exact target and class; public/admin have explicit P1 non-projection decisions" },
            successMeasures: { status: `${businessIntentMeasureProposals.length}_SOURCE_DEFINED_MEASUREMENT_CONTRACTS_PROJECTED; TARGET_NOT_SET; BASELINE_AND_QUALIFICATION_NOT_EVALUATED; OWNER_ACCEPTED_DEFINITION_SOURCE_CROSSWALK; MEASURED_POPULATION_AND_INDEPENDENT_CALIBRATION_NOT_EVALUATED`, source: "goals-jtbd.yaml#businessIntents[].measuredBy joined by exact successMeasure ID to goals-jtbd.yaml#successMeasureContracts.records; no numeric results inferred" },
            ownershipRules: { status: "DIRECT_ACCOUNTABLE_ROLE_TO_OWNER_MAPPING; EACH_P0_OWNER_HAS_EXACT_P1_SOURCE_OR_EXTERNAL_MECHANICS_BOUNDARY; P0-010_REVIEW_PENDING", source: "actors-responsibilities.yaml#ownershipRules.rules joined to authority.yaml#ownerDefinedPdp05TrustAndOwnership/ownershipRules by exact target, accountable role, and concern; external mechanics owners are not collapsed into Media owner roles" },
            timestamps: { status: "OPTIONAL_AUTHORED_METADATA_OMITTED_INTENTIONALLY", source: "No source timestamp provenance is available; generation time is not authored metadata" },
          },
          requirementCapabilityMap: "No singular capabilityRef is emitted because each requirement may cover multiple leaves/families while the public schema accepts only one; capability requirementRefs preserve exact source links.",
          nonfunctionalRequirementIds: (nfr.requirements ?? []).map((item) => item.id),
          unresolvedUserIntentIds,
          intentTracesWithUnresolvedTargets,
          unresolvedJourneyIds,
          ownerDecisionStatus: "PENDING; structural validity does not establish semantic acceptance or closure.",
          contractPublicationStatus: "PENDING; local public source validated, package publication and isolated installed-artifact verification not performed.",
          policyAuthoritySourceObserved: Boolean(policy.productPolicy),
        },
      };
    },
    candidateFieldSources: {
      id: { sourceRef: null, sourcePath: null, mapping: "deterministic projection identifier; not a canonical product identifier" },
      subjectId: { sourceRef: ".product-experience/pdp-0-product-truth/capabilities.yaml", sourcePath: "productId", mapping: "identity copy" },
      schemaVersion: { sourceRef: "@ghatana/product-definition public export", sourcePath: "PRODUCT_DEFINITION_SCHEMA_VERSION", mapping: "public contract constant" },
      purpose: { sourceRef: ".product-experience/pdp-0-product-truth/PRODUCT-TRUTH.md", sourcePath: "Mission and intended outcomes; actors-responsibilities.yaml#actors", mapping: "exact mission paragraph and generated enumeration of canonical actor IDs" },
      scope: { sourceRef: ".product-experience/pdp-0-product-truth/goals-jtbd.yaml", sourcePath: "scopeStatement, scope.includedFamilies, scope.exclusionsFromMediaAuthority", mapping: "direct source projection" },
      nonGoals: { sourceRef: ".product-experience/pdp-0-product-truth/goals-jtbd.yaml", sourcePath: "nonGoals", mapping: "explicit bounded product non-goals with source-authored reasons" },
      actors: { sourceRef: ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml", sourcePath: "actors and principals", mapping: "direct actor projection with human-to-person kind normalization" },
      responsibilities: { sourceRef: ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml", sourcePath: "actors[].responsibilities", mapping: "actor-assigned responsibility statements with direct actor ownerRef" },
      userIntents: { sourceRef: ".product-experience/pdp-0-product-truth/intent-resolutions.yaml", sourcePath: "intents joined by exact id to goals-jtbd.yaml#intents", mapping: "project only exact resolved actor and priority records; unresolved actor targets remain outside the candidate" },
      businessIntents: { sourceRef: ".product-experience/pdp-0-product-truth/goals-jtbd.yaml", sourcePath: "businessIntents[].id/description/measuredBy", mapping: "direct business intent text; measuredBy links to the exact source-defined measurement contract by deterministic measure ID" },
      desiredOutcomes: { sourceRef: ".product-experience/pdp-0-product-truth/goals-jtbd.yaml", sourcePath: "outcomes", mapping: "direct IDs/outcome text and actorRef only when the source declares one actor" },
      capabilities: { sourceRef: ".product-experience/pdp-0-product-truth/capabilities.yaml", sourcePath: "capabilities", mapping: "all 462 leaf identities, outcomes, and requirementRefs" },
      requirements: { sourceRef: ".product-experience/pdp-0-product-truth/requirements.yaml", sourcePath: "requirements[].traceToIntentIds; goals-jtbd.yaml#intents; intent-resolutions.yaml#intents", mapping: "retain exact refs only for target userIntents resolved to a schema actor and priority; unresolved targets are listed in mapping review" },
      domainRules: { sourceRef: ".product-experience/pdp-0-product-truth/constitution.yaml", sourcePath: "domainRules.records joined field-for-field to PDP-1 state-adjudication.yaml#ownerDefinedProductDefinitionDomainRules/records and exact ownerAcceptedPolicyDecisions values", mapping: "project only six exact P1 records whose statement, violation, trust scope, Media accountability, owner source, fail-closed response, and P0 target match; PXD-035 accepts the bounded projection only, PDP-1 remains semantic authority, proposal-only machine and transition rules are excluded, P0-010 independent review pending" },
      policies: { sourceRef: ".product-experience/pdp-0-product-truth/policy-authority-model.yaml", sourcePath: "productPolicy.enforcementPoints", mapping: "strict classification from explicit required checks and stop/deny/fail-closed behavior" },
      invariants: { sourceRef: ".product-experience/pdp-0-product-truth/constitution.yaml", sourcePath: "invariants.records joined by exact projectionTargetRef to privacy.yaml#ownerDefinedPdp05InvariantMappings/records", mapping: "P0 statement/violation must equal the exact PDP-1 projection record; elaboration and source refs remain PDP-1 owner meaning; all source refs resolve; P0-010 review pending" },
      journeys: { sourceRef: ".product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml", sourcePath: "journeys[].collaboratorActorRefs joined by exact id to journey-catalog.yaml#journeys; initiatingActorRef only when resolved", mapping: "project all exact source collaborator actorRefs; omit actorRef for unresolved initiators" },
      trustContexts: { sourceRef: ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml", sourcePath: "trustContexts.contexts joined by exact projectionTargetRef to authority.yaml#ownerDefinedPdp05TrustAndOwnership/trustContexts; all four P0 rows map or have exact non-applicability", mapping: "P0 trust class, sensitivity, effect scope, and audit requirement are checked field-for-field; no provider/security acceptance inferred" },
      successMeasures: { sourceRef: ".product-experience/pdp-0-product-truth/goals-jtbd.yaml", sourcePath: "businessIntents[].measuredBy joined by exact deterministic measure ID to successMeasureContracts.records", mapping: "project source-authored metric, unit, denominator, applicability, criterion, evidence method, and explicit NOT_EVALUATED baseline/qualification plus NOT_SET target; no measurement result or qualification is inferred; PXD-048 accepts exact definition source crosswalk and percentage/unknown-value semantics; measured profile population and independent calibration remain NOT_EVALUATED" },
      ownershipRules: { sourceRef: ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml", sourcePath: "ownershipRules.rules joined to authority.yaml#ownerDefinedPdp05TrustAndOwnership/ownershipRules; each P0 target has exactly one P1 source", mapping: "accountableRoleRef remains P0 accountability; P1 external mechanics owner and MediaBoundary remain separate and are not collapsed into product owner" },
      createdAt: { sourceRef: null, sourcePath: null, mapping: "optional authored metadata omitted intentionally because no source timestamp provenance exists" },
      updatedAt: { sourceRef: null, sourcePath: null, mapping: "optional authored metadata omitted intentionally because no source timestamp provenance exists" },
    },
    fieldMappingBlockers: {
      requirements: ["Some requirement rows retain partially resolved or unresolved intent targets. Only exact resolved targets are projected; unresolved rows and refs remain recorded in mapping review."],
      userIntents: ["Only exact P0-04 actor and priority resolutions are projected. Unresolved actor targets remain omitted; P0-010 independent review remains pending."],
      domainRules: [],
      successMeasures: [],
    },
    blocker: "The source-backed ProductDefinition shape is structurally complete; omitted collection meanings, narrowed references, and unavailable source facts remain explicitly open in the field mapping review.",
  },
  {
    name: "experience-language",
    output: ".product-experience/pdp-2-design-interface-system/generated/experience-language.candidate.json",
    schemaPackage: "@ghatana/experience-language",
    schemaPath: "../ghatana-tools/libs/product-development/experience-language/schemas/experience-language.v1.schema.json",
    schemaVersion: experienceLanguageContract.module.EXPERIENCE_LANGUAGE_SCHEMA_VERSION,
    validator: experienceLanguageContract.module.validateExperienceLanguage,
    validatorBinding: experienceLanguageContract.binding,
    schemaDialect: "2020",
    sources: [
      ".product-experience/pdp-2-design-interface-system/DESIGN-LANGUAGE.md",
      "docs/migration/expert-reviewed-master-plan.md",
      ".product-experience/pdp-2-design-interface-system/typography-layout.yaml",
      ".product-experience/pdp-2-design-interface-system/semantic-state-grammar.yaml",
      ".product-experience/pdp-2-design-interface-system/responsive-adaptive.yaml",
      ".product-experience/pdp-2-design-interface-system/accessibility.yaml",
      ".product-experience/pdp-2-design-interface-system/localization-content.yaml",
      ".product-experience/pdp-2-design-interface-system/action-finality-grammar.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/layout.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/templates/catalog.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/patterns/catalog.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/recipe-chain-review.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/semantic-component-bindings.yaml",
      ".product-experience/pdp-2-design-interface-system/media-token-aliases.yaml",
      ".product-experience/pdp-2-design-interface-system/component-contracts.yaml",
      ".product-experience/pdp-3-product-experience/navigation-contracts.yaml",
      ".product-experience/pdp-0-product-truth/state-models.yaml",
    ],
    candidate: (sources, generatedAt) => {
      const content = (path) => sources.find((source) => source.sourceRef === path)?.content ?? {};
      const sourceDocuments = Object.fromEntries(sources.map(({ sourceRef, content: sourceContent }) => [sourceRef, sourceContent]));
      const typography = content(".product-experience/pdp-2-design-interface-system/typography-layout.yaml");
      const masterPlan = sources.find((source) => source.sourceRef === "docs/migration/expert-reviewed-master-plan.md")?.text ?? "";
      const states = content(".product-experience/pdp-2-design-interface-system/semantic-state-grammar.yaml");
      const responsive = content(".product-experience/pdp-2-design-interface-system/responsive-adaptive.yaml");
      const accessibility = content(".product-experience/pdp-2-design-interface-system/accessibility.yaml");
      const localization = content(".product-experience/pdp-2-design-interface-system/localization-content.yaml");
      const finality = content(".product-experience/pdp-2-design-interface-system/action-finality-grammar.yaml");
      const layout = content(".product-experience/pdp-2-design-interface-system/gui/layout.yaml");
      const patterns = content(".product-experience/pdp-2-design-interface-system/gui/patterns/catalog.yaml");
      const templates = content(".product-experience/pdp-2-design-interface-system/gui/templates/catalog.yaml");
      const recipeCatalog = content(".product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml");
      const recipeChainReview = content(".product-experience/pdp-2-design-interface-system/gui/recipe-chain-review.yaml");
      const componentBindings = content(".product-experience/pdp-2-design-interface-system/gui/semantic-component-bindings.yaml");
      const componentContracts = content(".product-experience/pdp-2-design-interface-system/component-contracts.yaml");
      const componentErrors = validateTypedComponentContracts(root, componentContracts.components);
      if (componentErrors.length) throw new Error(`Typed Media component contract validation failed: ${componentErrors.join("; ")}`);
      const navigation = content(".product-experience/pdp-3-product-experience/navigation-contracts.yaml");
      const templateIds = new Set((templates.templates ?? []).map((template) => template.id));
      const patternIds = new Set((patterns.patterns ?? []).map((pattern) => pattern.id));
      const recipeRecords = recipeCatalog.recipes ?? [];
      if (recipeCatalog.status?.startsWith("OWNER_APPROVED_AS_DEFINITION_RECIPES") !== true
        || recipeRecords.length !== templateIds.size
        || new Set(recipeRecords.map((recipe) => recipe.id)).size !== recipeRecords.length
        || new Set(recipeRecords.map((recipe) => recipe.templateRef)).size !== templateIds.size
        || recipeRecords.some((recipe) => !templateIds.has(recipe.templateRef)
          || !patternIds.has(recipe.semanticPattern)
          || !(templates.templates.find((template) => template.id === recipe.templateRef)?.patterns ?? []).includes(recipe.semanticPattern))) {
        throw new Error("Media GUI recipe catalog must contain one owner-approved recipe per template and select a registered pattern from that template");
      }
      if (recipeChainReview.recipeCatalog?.status !== "OWNER_APPROVED_AS_DEFINITION_RECIPES"
        || recipeChainReview.recipeCatalog?.records?.length !== recipeRecords.length) {
        throw new Error("GUI recipe chain review must reconcile the owner-approved recipe catalog and preserve its exact record count");
      }
      const reviewedRecipes = new Map((recipeChainReview.recipeCatalog.records ?? []).map((recipe) => [recipe.id, recipe]));
      if (recipeRecords.some((recipe) => {
        const reviewed = reviewedRecipes.get(recipe.id);
        return !reviewed || reviewed.templateRef !== recipe.templateRef || reviewed.semanticPattern !== recipe.semanticPattern;
      })) {
        throw new Error("GUI recipe chain review must preserve exact recipe-to-template-to-pattern links");
      }
      const domainStates = new Set((content(".product-experience/pdp-0-product-truth/state-models.yaml").models ?? [])
        .flatMap((model) => [
          ...(model.states ?? []).filter((state) => state && typeof state === "object" && typeof state.id === "string").map((state) => `${model.modelId}.${state.id}`),
          ...(model.rightsAssertionStates ?? []).map((state) => `${model.modelId}.rights.${state}`),
          ...(model.consentStates ?? []).map((state) => `${model.modelId}.consent.${state}`),
        ]));
      const componentIds = new Set((componentContracts.components ?? []).map((component) => component.id));
      const navigationRules = [
        ...(navigation.rules ?? []),
        ...(navigation.additionalJourneyFlows ?? []).flatMap((flow) => flow.rules ?? []),
      ];
      const bindings = (componentBindings.bindings ?? []).flatMap((binding) =>
        (binding.componentRefs ?? [])
          .filter((componentRef) => componentIds.has(componentRef) && binding.semanticRole)
          .map((componentRef) => ({
            id: `media.language.component-binding.${componentRef.replaceAll(/[^a-zA-Z0-9]+/gu, ".")}`,
            semanticConcept: binding.semanticRole,
            componentRef,
            notes: binding.status ?? "candidate binding; independent Shared owner review pending",
          })),
      );
      const domainStatePresentationMappings = (states.states ?? [])
        .filter((state) => domainStates.has(state.stateRef))
        .map((state) => ({
          id: `media.language.state-presentation.${state.stateRef.replaceAll(/[^a-zA-Z0-9]+/gu, ".")}`,
          domainStateId: state.stateRef,
          presentationEffect: `${state.label}: ${state.explanation}`,
        }));
      const outcomes = finality.rules ?? [];
      const consequentialRule = outcomes.find((rule) => /consequential effects/u.test(rule));
      const disclosureSection = masterPlan.match(/## 14\.1 Small shell, broad capability\s+([\s\S]*?)(?=\n## )/u)?.[1] ?? "";
      const disclosureModes = [
        { sourceLabel: "Simple", id: "simple", reveals: "intent and safe defaults" },
        { sourceLabel: "Guided", id: "guided", reveals: "quality, style, duration, reference, output, and privacy choices" },
        { sourceLabel: "Expert", id: "expert", reveals: "typed graph, curves, solver limits, generation, color, audio, and encoding controls" },
      ];
      const densityEnums = { simple: "minimal", guided: "standard", expert: "rich" };
      const accessibilityTarget = masterPlan.match(/Target WCAG 2\.2 AA for supported Web processes/u)?.[0];
      return {
        id: "media.experience-language.candidate",
        subjectId: typography.productId,
        schemaVersion: experienceLanguageContract.module.EXPERIENCE_LANGUAGE_SCHEMA_VERSION,
        informationHierarchy: {
          id: "media.language.reading-order",
          levels: (typography.readingOrder ?? []).map((label, index) => ({
            level: index + 1,
            label,
            description: `Proposed reading-order level ${index + 1} from typography-layout.yaml.`,
          })),
        },
        densityProfiles: Object.entries(typography.density ?? {}).flatMap(([sourceLabel, description]) => densityEnums[sourceLabel] ? [{
          id: `media.language.density.${sourceLabel}`,
          name: sourceLabel,
          density: densityEnums[sourceLabel],
          description,
        }] : []),
        presentationProfiles: Object.entries(typography.density ?? {}).flatMap(([sourceLabel, description]) => densityEnums[sourceLabel] ? [{
          id: `media.language.presentation.${sourceLabel}`,
          name: sourceLabel,
          densityRef: `media.language.density.${sourceLabel}`,
          description,
        }] : []),
        semanticStates: (states.states ?? []).map((state) => ({
          id: state.stateRef,
          name: state.label,
          description: state.explanation,
        })),
        navigationPrinciples: navigationRules.map((description, index) => ({
          id: `media.language.navigation.${index + 1}`,
          name: `Navigation rule ${index + 1}`,
          description,
        })),
        interactionPatterns: (patterns.patterns ?? []).map((pattern) => ({
          id: pattern.id,
          name: pattern.id,
          description: pattern.intent,
          applicability: (pattern.anatomy ?? []).join(", "),
        })),
        decisionPatterns: consequentialRule ? [{
          id: "media.language.decision.consequential-effect-confirmation",
          name: "Consequential effect confirmation",
          description: consequentialRule,
          consequential: true,
        }] : [],
        recoveryPatterns: (finality.recoveryPatterns ?? []).map((pattern) => ({
          id: pattern.id,
          name: pattern.name,
          description: pattern.description,
          automaticRecovery: pattern.automaticRecovery,
        })),
        progressiveDisclosureRules: disclosureSection && disclosureSection.includes("Switching levels preserves edits and authority")
          ? disclosureModes.map((mode) => ({
            id: `media.language.disclosure.${mode.id}`,
            trigger: `User selects ${mode.sourceLabel} disclosure level.`,
            reveals: mode.reveals,
          })) : [],
        responsiveRules: Object.entries(responsive.variants ?? {}).map(([breakpoint, variant]) => ({
          id: `media.language.responsive.${breakpoint}`,
          breakpoint: (variant.viewports ?? []).join(", "),
          behavior: variant.workMode,
        })),
        accessibilityRules: accessibilityTarget ? (accessibility.requirements ?? []).map((requirement, index) => ({
          id: `media.language.accessibility.${index + 1}`,
          standard: "WCAG 2.2",
          requirement,
          level: "AA",
        })) : [],
        localizationRules: (localization.rules ?? []).map((rule, index) => ({
          id: `media.language.localization.${index + 1}`,
          concern: `Localization rule ${index + 1}`,
          strategy: rule,
        })),
        visualAuthority: {
          id: "media.language.visual-authority",
          description: "Media owns semantic aliases and composition; Shared owns primitive token values and styling behavior.",
        },
        componentBindings: bindings,
        recipeBindings: recipeRecords.map(({ id, semanticPattern }) => ({
          id: `media.language.recipe-binding.${id.slice("media.gui.recipe.".length)}`,
          semanticPattern,
          recipeRef: id,
        })),
        domainStatePresentationMappings,
        createdAt: generatedAt,
        updatedAt: generatedAt,
        _mappingReview: {
          generationTimestampSemantics: "createdAt/updatedAt record this candidate projection build only; they are not canonical Media authority timestamps.",
          mappedFields: ["id", "subjectId", "schemaVersion", "informationHierarchy", "densityProfiles", "presentationProfiles", "semanticStates", "navigationPrinciples", "interactionPatterns", "decisionPatterns", "recoveryPatterns", "progressiveDisclosureRules", "responsiveRules", "accessibilityRules", "localizationRules", "visualAuthority", "componentBindings", "recipeBindings", "domainStatePresentationMappings", "createdAt", "updatedAt"],
          fieldDispositions: {
            id: { status: "DETERMINISTIC_CANDIDATE_IDENTIFIER", source: "projection generator" },
            subjectId: { status: "DIRECT_SOURCE_COPY", source: "typography-layout.yaml#productId" },
            schemaVersion: { status: "PUBLIC_CONTRACT_CONSTANT", source: "@ghatana/experience-language" },
            informationHierarchy: { status: "DIRECT_PROPOSAL_MAPPING", source: "typography-layout.yaml#readingOrder" },
            densityProfiles: { status: "DIRECT_SOURCE_MAPPING_WITH_EXPLICIT_OWNER_SELECTED_ENUM", source: "typography-layout.yaml#density; P2-01 selected mapping simple→minimal, guided→standard, expert→rich" },
            presentationProfiles: { status: "DIRECT_DENSITY_PROFILE_BINDING", source: "typography-layout.yaml#density" },
            semanticStates: { status: "DIRECT_PROPOSAL_MAPPING", source: "semantic-state-grammar.yaml#states" },
            navigationPrinciples: { status: "DIRECT_PROPOSAL_MAPPING", source: "navigation-contracts.yaml#rules" },
            interactionPatterns: { status: "DIRECT_PROPOSAL_MAPPING", source: "gui/patterns/catalog.yaml#patterns" },
            decisionPatterns: { status: "DIRECT_PROPOSAL_MAPPING", source: "action-finality-grammar.yaml#rules" },
            recoveryPatterns: { status: "DIRECT_AUTHORED_RECOVERY_PATTERN_MAPPING", source: "action-finality-grammar.yaml#recoveryPatterns" },
            progressiveDisclosureRules: { status: "DIRECT_MASTER_PLAN_MAPPING", source: "expert-reviewed-master-plan.md#14.1" },
            responsiveRules: { status: "DIRECT_PROPOSAL_MAPPING", source: "responsive-adaptive.yaml#variants" },
            accessibilityRules: { status: "DIRECT_REQUIREMENTS_WITH_SELECTED_TARGET; CONFORMANCE_UNVERIFIED", source: "expert-reviewed-master-plan.md#14.5 WCAG 2.2 AA; accessibility.yaml#requirements" },
            localizationRules: { status: "DIRECT_PROPOSAL_MAPPING", source: "localization-content.yaml#rules" },
            visualAuthority: { status: "DIRECT_OWNERSHIP_BOUNDARY_MAPPING", source: "DESIGN-LANGUAGE.md" },
            componentBindings: { status: "DIRECT_CANDIDATE_BINDING; OWNER_REVIEW_PENDING", source: "gui/semantic-component-bindings.yaml#bindings" },
            recipeBindings: { status: "OWNER_APPROVED_MEDIA_RECIPE_MAPPING; SHARED_AND_SCREEN_INSTANCE_ADMISSION_PENDING", source: "gui/recipes/catalog.yaml#recipes; exact template/pattern links reconciled by gui/recipe-chain-review.yaml" },
            domainStatePresentationMappings: { status: "DIRECT_CANDIDATE_BINDING; PDP-0_STATE_REVIEW_PENDING", source: "semantic-state-grammar.yaml#states" },
            createdAt: { status: "PROJECTION_GENERATION_METADATA", source: "generator event" },
            updatedAt: { status: "PROJECTION_GENERATION_METADATA", source: "generator event" },
          },
          omittedCollections: {
            densityProfiles: "Explicit P2-01 enum selection maps simple→minimal, guided→standard, expert→rich; mapping remains subject to owner acceptance.",
            presentationProfiles: "Presentation profiles bind one-to-one to the three source density descriptions; no additional layouts are implied.",
            progressiveDisclosureRules: "Triggers are selection of each disclosure level; revealed content is taken from master plan §14.1. Concealment is unspecified.",
            accessibilityRules: "WCAG 2.2 AA is the declared target; mapped requirements do not establish conformance or replace specialist review.",
            recoveryPatterns: "Authored recovery IDs, names, descriptions, and automaticRecovery decisions map directly; unknown outcomes require reconciliation and are not automatically recovered.",
            recipeBindings: `${recipeRecords.length} owner-approved GUI recipe identities and their exact primary pattern refs are projected. Shared public-package binding and all 47 screen-instance admissions remain pending.`,
          },
          ownerDecisionStatus: "PENDING; direct source projection and public validation do not establish semantic acceptance or phase closure.",
        },
      };
    },
    ownerResolvers: (sources) => {
      const componentIds = new Set((sources.find((source) => source.sourceRef.endsWith("/component-contracts.yaml"))?.content?.components ?? []).map((component) => component.id));
      const stateIds = new Set((sources.find((source) => source.sourceRef.endsWith("/state-models.yaml"))?.content?.models ?? [])
        .flatMap((model) => [
          ...(model.states ?? []).filter((state) => state && typeof state === "object" && typeof state.id === "string").map((state) => `${model.modelId}.${state.id}`),
          ...(model.rightsAssertionStates ?? []).map((state) => `${model.modelId}.rights.${state}`),
          ...(model.consentStates ?? []).map((state) => `${model.modelId}.consent.${state}`),
        ]));
      const recipeIds = new Set((sources.find((source) => source.sourceRef.endsWith("/gui/recipes/catalog.yaml"))?.content?.recipes ?? []).map((recipe) => recipe.id));
      return {
        resolveComponent: (ref) => componentIds.has(ref),
        resolveDomainState: (ref) => stateIds.has(ref),
        resolveRecipe: (ref) => recipeIds.has(ref),
      };
    },
    candidateFieldSources: {
      id: { sourceRef: null, sourcePath: null, mapping: "deterministic candidate artifact identifier" },
      subjectId: { sourceRef: ".product-experience/pdp-2-design-interface-system/typography-layout.yaml", sourcePath: "productId", mapping: "identity copy" },
      schemaVersion: { sourceRef: "@ghatana/experience-language public export", sourcePath: "EXPERIENCE_LANGUAGE_SCHEMA_VERSION", mapping: "public contract constant" },
      informationHierarchy: { sourceRef: ".product-experience/pdp-2-design-interface-system/typography-layout.yaml", sourcePath: "readingOrder", mapping: "ordered list projected to numbered language hierarchy" },
      densityProfiles: { sourceRef: ".product-experience/pdp-2-design-interface-system/typography-layout.yaml", sourcePath: "density", mapping: "explicit P2-01 enum mapping simple→minimal, guided→standard, expert→rich" },
      presentationProfiles: { sourceRef: ".product-experience/pdp-2-design-interface-system/typography-layout.yaml", sourcePath: "density", mapping: "one presentation profile per density source record" },
      semanticStates: { sourceRef: ".product-experience/pdp-2-design-interface-system/semantic-state-grammar.yaml", sourcePath: "states", mapping: "direct proposed state IDs, labels, and explanations" },
      navigationPrinciples: { sourceRef: ".product-experience/pdp-3-product-experience/navigation-contracts.yaml", sourcePath: "rules and additionalJourneyFlows[].rules", mapping: "direct proposal text with deterministic candidate IDs" },
      interactionPatterns: { sourceRef: ".product-experience/pdp-2-design-interface-system/gui/patterns/catalog.yaml", sourcePath: "patterns", mapping: "direct IDs, intent, and anatomy" },
      decisionPatterns: { sourceRef: ".product-experience/pdp-2-design-interface-system/action-finality-grammar.yaml", sourcePath: "rules", mapping: "direct consequential-effect confirmation rule" },
      recoveryPatterns: { sourceRef: ".product-experience/pdp-2-design-interface-system/action-finality-grammar.yaml", sourcePath: "recoveryPatterns", mapping: "direct authored recovery pattern ID/name/description and automaticRecovery decision" },
      progressiveDisclosureRules: { sourceRef: "docs/migration/expert-reviewed-master-plan.md", sourcePath: "§14.1 disclosure levels", mapping: "level selection triggers and authored revealed content; no concealment claim" },
      responsiveRules: { sourceRef: ".product-experience/pdp-2-design-interface-system/responsive-adaptive.yaml", sourcePath: "variants", mapping: "direct viewport fixture and work-mode projection" },
      accessibilityRules: { sourceRef: ".product-experience/pdp-2-design-interface-system/accessibility.yaml", sourcePath: "requirements; docs/migration/expert-reviewed-master-plan.md#14.5 target", mapping: "requirements tagged WCAG 2.2 AA target; conformance remains unverified" },
      localizationRules: { sourceRef: ".product-experience/pdp-2-design-interface-system/localization-content.yaml", sourcePath: "rules", mapping: "direct proposal statements" },
      visualAuthority: { sourceRef: ".product-experience/pdp-2-design-interface-system/DESIGN-LANGUAGE.md", sourcePath: "Shared/Media ownership boundary", mapping: "direct ownership boundary summary; no token group binding" },
      componentBindings: { sourceRef: ".product-experience/pdp-2-design-interface-system/gui/semantic-component-bindings.yaml", sourcePath: "bindings[].componentRefs and semanticRole", mapping: "exact Media component IDs only; external Shared admission remains pending" },
      recipeBindings: { sourceRef: ".product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml", sourcePath: "recipes[].id/semanticPattern; gui/recipe-chain-review.yaml#recipeCatalog reconciles templateRef and semanticPattern", mapping: "exact owner-approved GUI recipe identities with catalog-validated template and pattern links; Shared and screen-instance admission remain pending" },
      domainStatePresentationMappings: { sourceRef: ".product-experience/pdp-2-design-interface-system/semantic-state-grammar.yaml", sourcePath: "states[].stateRef/label/explanation", mapping: "exact references checked against PDP-0 state source; semantics remain proposal" },
      createdAt: { sourceRef: null, sourcePath: "candidate generation event", mapping: "projection build timestamp, not a product-authority timestamp" },
      updatedAt: { sourceRef: null, sourcePath: "candidate generation event", mapping: "projection build timestamp, not a product-authority timestamp" },
    },
    fieldMappingBlockers: {
      densityProfiles: [],
      presentationProfiles: [],
      progressiveDisclosureRules: [],
      accessibilityRules: [],
      recoveryPatterns: [],
      recipeBindings: [],
    },
    blocker: "The required ExperienceLanguage shape is now populated from exact PDP sources wherever the public contract has a direct mapping; unresolved semantic fields and external review gates remain listed separately.",
  },
  {
    name: "experience-specification",
    output: ".product-experience/pdp-3-product-experience/generated/experience-specification.candidate.json",
    schemaPackage: "@ghatana/experience-specification",
    schemaPath: "../ghatana-tools/libs/product-development/experience-specification/schemas/experience-specification.v1.schema.json",
    schemaVersion: experienceSpecificationContract.module.EXPERIENCE_SPECIFICATION_SCHEMA_VERSION,
    validator: experienceSpecificationContract.module.validateExperienceDefinition,
    validatorBinding: experienceSpecificationContract.binding,
    schemaDialect: "draft7",
    sources: [
      ".product-experience/pdp-3-product-experience/screen-registry.yaml",
      ".product-experience/pdp-3-product-experience/journey-registry.yaml",
      ".product-experience/pdp-3-product-experience/journey-outcome-projection-decisions.yaml",
      ".product-experience/pdp-3-product-experience/journey-scenario-bindings.yaml",
      ".product-experience/pdp-3-product-experience/step-definition-oracles.yaml",
      ".product-experience/pdp-3-product-experience/journey-purpose-bindings.yaml",
      ".product-experience/pdp-3-product-experience/step-version-binding-contracts.yaml",
      ".product-experience/pdp-3-product-experience/local-step-effect-contracts.yaml",
      ".product-experience/pdp-3-product-experience/action-registry.yaml",
      ".product-experience/pdp-3-product-experience/public-effect-finality-taxonomy.yaml",
      ".product-experience/pdp-1-domain-data/operations.yaml",
      ".product-experience/pdp-1-domain-data/transitions.yaml",
      ".product-experience/pdp-1-domain-data/privacy.yaml",
      ".product-experience/pdp-3-product-experience/state-transition-bindings.yaml",
      ".product-experience/pdp-3-product-experience/scenario-fixture-registry.yaml",
      ".product-experience/pdp-3-product-experience/simulation-semantics.yaml",
      ".product-experience/pdp-3-product-experience/recovery-finality-contracts.yaml",
      ".product-experience/pdp-3-product-experience/experience-source-bindings.yaml",
      ".product-experience/pdp-3-product-experience/view-state-binding-dispositions.yaml",
      ".product-experience/pdp-3-product-experience/view-observation-input-contracts.yaml",
      ".product-experience/pdp-3-product-experience/view-observation-predicates.yaml",
      "libs/media-experience-simulation/src/fixtures.ts",
      ".product-experience/pdp-3-product-experience/screen-contract-schema.yaml",
      ".product-experience/pdp-3-product-experience/application-channel-registry.yaml",
      ".product-experience/pdp-3-product-experience/interaction-registry.yaml",
      ".product-experience/pdp-3-product-experience/search-inspection-contracts.yaml",
      ".product-experience/pdp-2-design-interface-system/component-contracts.yaml",
      ".product-experience/pdp-2-design-interface-system/component-value-types.yaml",
      ".product-experience/pdp-2-design-interface-system/gui/reuse-audit.yaml",
      ".product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml",
      ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml",
      ".product-experience/pdp-0-product-truth/goals-jtbd.yaml",
      ".product-experience/pdp-0-product-truth/journey-catalog.yaml",
      ".product-experience/pdp-0-product-truth/state-models.yaml",
      ".product-experience/pdp-0-product-truth/policy-authority-model.yaml",
      ".product-experience/pdp-0-product-truth/requirements.yaml",
      ".product-experience/pdp-1-domain-data/domain-objects.yaml",
      ".product-experience/pdp-1-domain-data/states.yaml",
      ".product-experience/pdp-1-domain-data/authority.yaml",
    ],
    candidate: (sources, generatedAt) => {
      const content = (path) => sources.find((source) => source.sourceRef === path)?.content ?? {};
      const sourceDocuments = Object.fromEntries(sources.map(({ sourceRef, content: sourceContent }) => [sourceRef, sourceContent]));
      const screenRegistry = content(".product-experience/pdp-3-product-experience/screen-registry.yaml");
      const journeys = content(".product-experience/pdp-3-product-experience/journey-registry.yaml");
      const journeyOutcomeDecisions = content(".product-experience/pdp-3-product-experience/journey-outcome-projection-decisions.yaml");
      const journeyScenarioBindings = content(".product-experience/pdp-3-product-experience/journey-scenario-bindings.yaml");
      const stepDefinitionOracles = content(".product-experience/pdp-3-product-experience/step-definition-oracles.yaml");
      const stepPurposeBindings = content(".product-experience/pdp-3-product-experience/journey-purpose-bindings.yaml");
      const stepVersionBindings = content(".product-experience/pdp-3-product-experience/step-version-binding-contracts.yaml");
      const actions = content(".product-experience/pdp-3-product-experience/action-registry.yaml");
      const publicTaxonomy = content(".product-experience/pdp-3-product-experience/public-effect-finality-taxonomy.yaml");
      const domainOperations = content(".product-experience/pdp-1-domain-data/operations.yaml");
      const domainTransitions = content(".product-experience/pdp-1-domain-data/transitions.yaml");
      const transitionBindings = content(".product-experience/pdp-3-product-experience/state-transition-bindings.yaml");
      const interactions = content(".product-experience/pdp-3-product-experience/interaction-registry.yaml");
      const channels = content(".product-experience/pdp-3-product-experience/application-channel-registry.yaml");
      const recovery = content(".product-experience/pdp-3-product-experience/recovery-finality-contracts.yaml");
      const actionRecords = [...(actions.actions ?? []), ...(actions.ownerDefinedActions ?? [])];
      if (new Set(actionRecords.map(action => action.id)).size !== actionRecords.length) throw new Error("Duplicate action identity across observed and owner-defined action collections");
      const definedSemantics = resolveExperienceDefinitionSemantics(actionRecords, recovery.contracts ?? [], publicTaxonomy);
      const effectRefsByAction = definedSemantics.effectRefsByAction;
      const finalityRefsByAction = new Map(definedSemantics.finality.map((entry) => [entry.actionRef, [entry.id]]));
      const recoveryRefsByAction = new Map();
      const failureRecoverySourceRefsByAction = new Map();
      for (const contract of recovery.contracts ?? []) {
        if (!contract.definitionSemantics?.publicRecovery) continue;
        for (const actionRef of contract.actionRefs ?? []) {
          recoveryRefsByAction.set(actionRef, [...(recoveryRefsByAction.get(actionRef) ?? []), contract.id]);
        }
      }
      const actionCollectionById = new Map([
        ...(actions.actions ?? []).map((action) => [action.id, "actions"]),
        ...(actions.ownerDefinedActions ?? []).map((action) => [action.id, "ownerDefinedActions"]),
      ]);
      for (const action of actionRecords) {
        const collection = actionCollectionById.get(action.id);
        const recoverySelector = `.product-experience/pdp-3-product-experience/action-registry.yaml#${collection}/@id=${action.id}/actionDefinitionSemantics/typedDefinition/failureRecovery`;
        if (typeof action.actionDefinitionSemantics?.typedDefinition?.failureRecovery === "string") {
          failureRecoverySourceRefsByAction.set(action.id, [recoverySelector]);
        }
      }
      const experienceBindings = content(".product-experience/pdp-3-product-experience/experience-source-bindings.yaml");
      const viewStateDispositions = content(".product-experience/pdp-3-product-experience/view-state-binding-dispositions.yaml");
      const viewObservationInputs = content(".product-experience/pdp-3-product-experience/view-observation-input-contracts.yaml");
      const viewObservationPredicates = content(".product-experience/pdp-3-product-experience/view-observation-predicates.yaml");
      const scenarioFixtures = content(".product-experience/pdp-3-product-experience/scenario-fixture-registry.yaml");
      const fixtureSource = sources.find((source) => source.sourceRef === "libs/media-experience-simulation/src/fixtures.ts")?.text ?? "";
      const searchInspections = content(".product-experience/pdp-3-product-experience/search-inspection-contracts.yaml");
      const searchInspection = { ...searchInspections, search: searchInspections.searches ?? searchInspections.search ?? [] };
      const componentContracts = content(".product-experience/pdp-2-design-interface-system/component-contracts.yaml");
      const componentReuseAudit = content(".product-experience/pdp-2-design-interface-system/gui/reuse-audit.yaml");
      const p0JourneyActorResolutions = content(".product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml");
      const p0Actors = content(".product-experience/pdp-0-product-truth/actors-responsibilities.yaml");
      const p0Goals = content(".product-experience/pdp-0-product-truth/goals-jtbd.yaml");
      const p0JourneyCatalog = content(".product-experience/pdp-0-product-truth/journey-catalog.yaml");
      const stateModels = content(".product-experience/pdp-0-product-truth/state-models.yaml");
      const projectedTransitions = projectPdp3TransitionCandidates({
        bindingDocument: transitionBindings,
        transitions: domainTransitions,
        actions,
        stateMachines: sources.find((source) => source.sourceRef === ".product-experience/pdp-1-domain-data/states.yaml")?.content,
      });
      const transitionBindingById = new Map((transitionBindings.ownerTransitionProjectionCandidates?.records ?? [])
        .map((binding) => [binding.publicTransition?.id, binding]));
      const p0InitiatorResolutions = (p0JourneyActorResolutions.journeys ?? [])
        .filter(({ actorStatus, initiatingActorRef }) => actorStatus === "resolved" && typeof initiatingActorRef === "string");
      const p3JourneyCoverage = journeys.coverageObservation ?? {};
      const journeyStepBindings = p3JourneyCoverage.stepBindings ?? {};
      const journeyContracts = sources
        .filter((source) => source.sourceRef.startsWith(".product-experience/pdp-3-product-experience/journey-contracts/") && source.content?.journeyId)
        .map((source) => source.content);
      const p3Steps = journeyContracts.reduce((count, contract) => count + (contract.steps?.length ?? 0), 0);
      const journeyStepGapCounts = {
        stepViewLinked: journeyStepBindings.screenContractRef?.linked ?? 0,
        stepViewUnresolved: journeyStepBindings.screenContractRef?.unresolved ?? 0,
        stepActionLinked: journeyStepBindings.action?.linked ?? 0,
        stepActionUnresolved: journeyStepBindings.action?.unresolved ?? 0,
        stepObjectRefsEmpty: journeyStepBindings.objectRefs?.empty ?? 0,
        stepStateRefsEmpty: journeyStepBindings.stateRefs?.empty ?? 0,
        canonicalOperationRefsNull: journeyStepBindings.canonicalOperationRef?.[""] ?? journeyStepBindings.canonicalOperationRef?.null ?? journeyStepBindings.canonicalOperationRef?.["null"] ?? 0,
        canonicalOperationCandidateRefs: journeyStepBindings.canonicalOperationRef?.nonNullCandidateRefs ?? 0,
        authorityRefsNull: journeyStepBindings.authorityRef?.[""] ?? journeyStepBindings.authorityRef?.null ?? journeyStepBindings.authorityRef?.["null"] ?? 0,
        transitionRefsNull: journeyStepBindings.transitionRef?.[""] ?? journeyStepBindings.transitionRef?.null ?? journeyStepBindings.transitionRef?.["null"] ?? 0,
        requirementRefsEmpty: journeyStepBindings.requirementRefs?.empty ?? 0,
        verificationNotRun: journeyStepBindings.verification?.notRun ?? 0,
        verificationEvidencePresent: journeyStepBindings.verification?.evidenceRefsPresent ?? 0,
        verificationAccepted: journeyStepBindings.verification?.accepted ?? 0,
      };
      // coverageObservation is a preserved historical inventory. The current
      // registry observation carries the source-backed scenario coverage.
      const p3ScenarioCoverage = journeys.currentStepBindingObservation?.scenarioReferences ?? {};
      const p3JourneysWithScenarioRefs = p3ScenarioCoverage.journeysWithRefs ?? 0;
      const p3JourneysWithoutScenarioRefs = p3ScenarioCoverage.journeysWithoutRefs ?? 0;
      const screenContractByViewId = new Map(sources
        .filter((source) => source.sourceRef.startsWith(".product-experience/pdp-3-product-experience/screen-contracts/") && source.content?.screenId)
        .map((source) => [source.content.screenId, source.content]));
      const journeyScenarioReferenceCount = new Set(journeyContracts.flatMap((contract) => [
        ...(contract.scenarioRefs ?? []),
        ...(contract.steps ?? []).flatMap((step) => step.scenarioRefs ?? []),
      ])).size;
      const journeyContractById = new Map(journeyContracts.map((contract) => [contract.journeyId, contract]));
      const scenarioBindingsByJourney = new Map();
      for (const binding of journeyScenarioBindings.records ?? []) {
        if (!scenarioBindingsByJourney.has(binding.journeyRef)) scenarioBindingsByJourney.set(binding.journeyRef, []);
        scenarioBindingsByJourney.get(binding.journeyRef).push(binding);
      }
      const oracleStepBySourceRef = new Map((stepDefinitionOracles.journeys ?? []).flatMap((oracleJourney, journeyIndex) =>
        (oracleJourney.steps ?? []).map((oracleStep, stepIndex) => [oracleStep.sourceRef, {
          ...oracleStep,
          journeyId: oracleJourney.journeyId,
          sessionRecoveryDefinitionSourceRef: oracleStep.sessionRecoveryDefinition
            ? `.product-experience/pdp-3-product-experience/step-definition-oracles.yaml#journeys/${journeyIndex}/steps/${stepIndex}/sessionRecoveryDefinition`
            : undefined,
        }])));
      const purposeBindingBySourceRef = new Map((stepPurposeBindings.records ?? []).map((binding) => [binding.stepRef, binding]));
      const versionBindingBySourceRef = new Map((stepVersionBindings.records ?? []).map((binding) => [binding.stepRef, binding]));
      const p1JourneyOperationBindings = domainOperations.ownerDefinedJourneyOperationBindings?.records ?? [];
      const ownerBindingBySourceRef = new Map(p1JourneyOperationBindings.map((binding) => [binding.journeyStepRef.replace(/#\/?steps\//u, "#/steps/"), binding]));
      const operationKindsByRef = new Map();
      const addOperationKind = (record, fallbackKind) => {
        if (!record || typeof record !== "object") return;
        const kind = record.operationKind ?? record.ownerDefinition?.operationKind ?? fallbackKind;
        if (kind !== "COMMAND" && kind !== "QUERY") return;
        for (const ref of [record.id, ...(record.operationRefs ?? [])]) {
          if (typeof ref !== "string") continue;
          const prior = operationKindsByRef.get(ref);
          if (prior && prior !== kind) throw new Error(`Conflicting exact operation kind declarations for ${ref}`);
          operationKindsByRef.set(ref, kind);
        }
      };
      for (const record of domainOperations.operations ?? []) addOperationKind(record);
      for (const collectionName of ["individualOperationContracts", "ownerDefinedOperationContracts", "capabilityOperationContracts"]) {
        for (const record of domainOperations[collectionName]?.records ?? []) addOperationKind(record);
      }
      for (const record of domainOperations.ownerTypedObservationContracts?.records ?? []) {
        if (typeof record.operationRef === "string") operationKindsByRef.set(record.operationRef, "QUERY");
      }
      const sourceViews = [...(screenRegistry.screens ?? []), ...(screenRegistry.laneViews ?? [])];
      const sourceViewById = new Map(sourceViews.map((view) => [view.id, view]));
      const p0ActorIds = new Set((p0Actors.actors ?? []).map((actor) => actor.id));
      const p0OutcomeIds = new Set((p0Goals.outcomes ?? []).map((outcome) => outcome.id));
      const p0JourneyById = new Map((p0JourneyCatalog.journeys ?? []).map((journey, index) => [journey.id, { journey, index }]));
      const primaryOutcomeDecisionByJourney = new Map((journeyOutcomeDecisions.records ?? []).map((record) => [record.journeyRef, record]));
      const p0InitiatorByJourneyId = new Map(p0InitiatorResolutions.map((resolution) => [resolution.id, resolution]));
      const journeyProjectionAudit = { projected: [], omitted: [], sourceNullTransitions: [], stepSemanticsProjected: 0, stepSemanticsUnresolved: 0, stepBindingDispositionCounts: {}, stepSemanticsFailureCounts: {}, stepSemanticsFailures: [] };
      const classifyStepTransition = (step, candidateTransition, ownerBinding) => {
        if (candidateTransition) return "EXACT_BOUND_TRANSITION_CANDIDATE";
        const ownerStateDisposition = String(ownerBinding?.stateBindingDisposition ?? "").toUpperCase();
        if (ownerStateDisposition.includes("SESSION_LOCAL_REVISION_ONLY; NO CANONICAL DOMAIN-STATE TRANSITION")
          && Array.isArray(ownerBinding.stateRefs) && ownerBinding.stateRefs.length === 0) {
          return "SOURCE_BACKED_LOCAL_NO_CANONICAL_TRANSITION";
        }
        if (/INITIAL_STATE_ON_COMMITTED_SUCCESS|INITIAL_AGGREGATE_ADMISSION/u.test(ownerStateDisposition)) return "SOURCE_BACKED_INITIAL_ADMISSION_NO_EXISTING_TRANSITION";
        if (/APPEND_ONLY_VERSION|IMMUTABLE_RECORD/u.test(ownerStateDisposition)) return "SOURCE_BACKED_NO_TRANSITION";
        if (ownerBinding?.operationKind === "QUERY") return "SOURCE_BACKED_NO_TRANSITION";
        if (ownerBinding?.operationKind === "COMMAND" && /LOGICAL REQUEST.*RECEIPT|ACCEPTANCE IS NOT A JOB STATE|NO JOB.STATE OR ATTEMPT TRANSITION/iu.test(ownerBinding.ownerResultSemantics ?? "")) {
          return "CONDITIONAL_OR_REQUEST_OBSERVATION";
        }
        if (/LOCAL_SELECTION_ONLY_NO_CANONICAL_TRANSITION/iu.test(JSON.stringify(step.stepDefinitionSemantics?.transitionApplicability ?? step.transitionApplicability ?? ""))) {
          return "SOURCE_BACKED_LOCAL_NO_CANONICAL_TRANSITION";
        }
        const topLevelTransitionReason = step.transitionDisposition?.reason ?? step.stepDefinitionSemantics?.transitionDisposition?.reason;
        if (step.transitionDisposition?.status === "NOT_APPLICABLE_WITH_REASON" && typeof topLevelTransitionReason === "string"
          && /NO .*TRANSITION|READ[- ]ONLY|EXTERNAL .*HANDOFF|NO MEDIA MUTATION/iu.test(topLevelTransitionReason)) {
          return "SOURCE_BACKED_NO_TRANSITION";
        }
        const authored = [step.transitionDisposition, step.stepDefinitionSemantics?.transitionDisposition,
          step.stepDefinitionSemantics?.action?.transitionDisposition, step.transitionApplicability,
          step.stepDefinitionSemantics?.transitionApplicability]
          .filter((value) => value !== undefined && value !== null);
        const evidenceParts = authored.map((value) => typeof value === "string" ? value : JSON.stringify(value)).map((value) => value.toUpperCase());
        const evidence = evidenceParts.join(" ");
        const requestAction = [step.action, step.actionRef, step.stepDefinitionSemantics?.action?.actionRef,
          step.canonicalOperationRef, step.stepDefinitionSemantics?.action?.operationRef,
          step.stepDefinitionSemantics?.canonicalBindings?.canonicalOperationRef].filter(Boolean).join(" ").toUpperCase();
        if (/REQUEST-CANCELLATION|RETRY-JOB|REQUEST-LIVE-SESSION-RECONNECT|SESSION-RECONNECT/u.test(requestAction)) return "CONDITIONAL_OR_REQUEST_OBSERVATION";
        if (/REQUEST[_ -]?ONLY|CONDITIONAL|REQUEST ACCEPTANCE|RECONNECT REQUEST|ASYNC_COMMAND_WITHOUT_LOCAL_DOMAIN_TRANSITION/iu.test(evidence)) return "CONDITIONAL_OR_REQUEST_OBSERVATION";
        const actionScopeParts = [step.stepDefinitionSemantics?.action?.effectKind,
          step.stepDefinitionSemantics?.action?.effect, step.stepDefinitionSemantics?.action?.finality]
          .filter((value) => value !== undefined && value !== null)
          .map((value) => String(value).toUpperCase());
        const reasonParts = [step.transitionDisposition?.reason, step.stepDefinitionSemantics?.transitionDisposition?.reason]
          .filter((value) => typeof value === "string").map((value) => value.toUpperCase());
        const explicitNoTransition = [...evidenceParts, ...actionScopeParts, ...reasonParts].some((part) => /NOT[_ -]?APPLICABLE|NO (?:[A-Z0-9_-]+ )?(?:[A-Z0-9_-]+ )?(?:DOMAIN )?TRANSITION|NO[_ -]MUTATING[_ -]TRANSITION|OBSERVATION[_ -]ONLY|READ[_ -]ONLY|QUERY|LOCAL[_ -](?:DRAFT|REVISION)|LOCAL_SESSION_OR_DRAFT_EFFECT|LOCAL_DRAFT_UPDATE|SESSION.LOCAL.DRAFT|LOCAL_SELECTION_ONLY_NO_CANONICAL_TRANSITION|NO MUTATION/iu.test(part)
          && !/UNRESOLVED|PENDING/u.test(part));
        const hasUnresolvedApplicability = /TRANSITION_APPLICABILITY_UNRESOLVED|UNRESOLVED_APPLICABLE/iu.test(evidence);
        const hasUnboundCanonicalEdge = /CANONICAL_STATES_BOUND; EXACT_LEGAL_TRANSITION_REF_UNBOUND/iu.test(evidence);
        const operationRefs = [step.canonicalOperationRef, ...(step.requiredOperationRefs ?? []),
          ...(step.resumeWorkflow?.orderedOperationRefs ?? []), ...(step.stepDefinitionSemantics?.action?.operationRefs ?? []),
          step.stepDefinitionSemantics?.canonicalBindings?.canonicalOperationRef,
          step.stepDefinitionSemantics?.transitionApplicability?.operationRef, step.transitionApplicability?.operationRef]
          .flatMap((value) => typeof value === "string" ? value.split(/[;,]/u).map((ref) => ref.trim()) : []);
        const hasCommandOperation = operationRefs.some((ref) => operationKindsByRef.get(ref) === "COMMAND");
        const hasQueryOperation = operationRefs.some((ref) => operationKindsByRef.get(ref) === "QUERY");
        if (/INITIAL_AGGREGATE_ADMISSION/iu.test(evidence)) return "SOURCE_BACKED_INITIAL_ADMISSION_NO_EXISTING_TRANSITION";
        if (/APPLICABLE_WITH_BOUNDS|APPLICABLE TRANSITION/iu.test(evidence)) return "APPLICABLE_BOUNDED_CANDIDATE";
        if (hasUnresolvedApplicability && explicitNoTransition) return "MIXED_OR_OTHER_SOURCE_DISPOSITION";
        if (hasUnboundCanonicalEdge) return "UNRESOLVED_APPLICABLE_COMMAND";
        if (hasUnresolvedApplicability && hasCommandOperation) return "UNRESOLVED_APPLICABLE_COMMAND";
        if (hasUnresolvedApplicability) return "MIXED_OR_OTHER_SOURCE_DISPOSITION";
        if (explicitNoTransition || (hasQueryOperation && /TRANSITION_APPLICABILITY_UNRESOLVED/iu.test(evidence))) return "SOURCE_BACKED_NO_TRANSITION";
        if (hasCommandOperation && (step.transitionRef == null || /UNRESOLVED|PENDING/iu.test(evidence))) return "UNRESOLVED_APPLICABLE_COMMAND";
        if (authored.length > 0) return "MIXED_OR_OTHER_SOURCE_DISPOSITION";
        return step.transitionRef == null ? "MIXED_OR_OTHER_SOURCE_DISPOSITION" : "UNRESOLVED_TRANSITION_REFERENCE";
      };
      const projectedJourneys = (journeys.journeys ?? []).flatMap((journey) => {
        const actorResolution = p0InitiatorByJourneyId.get(journey.pdp0JourneyRef);
        const sourceJourneyEntry = p0JourneyById.get(journey.pdp0JourneyRef);
        const contract = journeyContractById.get(journey.pdp0JourneyRef);
        const sourceRef = sourceJourneyEntry ? `.product-experience/pdp-0-product-truth/journey-catalog.yaml#/journeys/${sourceJourneyEntry.index}` : null;
        const actorIsGrounded = actorResolution?.actorStatus === "resolved"
          && typeof actorResolution.initiatingActorRef === "string"
          && actorResolution.sourceRef === `journey-catalog.yaml#/journeys/${sourceJourneyEntry?.index}`
          && sourceJourneyEntry?.journey?.actors?.includes(actorResolution.initiatingActorRef)
          && p0ActorIds.has(actorResolution.initiatingActorRef)
          && contract?.journeyId === journey.pdp0JourneyRef;
        if (!actorIsGrounded) {
          journeyProjectionAudit.omitted.push({ journeyId: journey.id, reason: "actorRef lacks a valid bounded P0-04 resolution, matching catalog source and PDP-0/contract actor membership", sourceRef });
          return [];
        }
        const outcomeRefs = sourceJourneyEntry.journey.outcomeRefs ?? [];
        const contractOutcomes = contract.outcomes ?? [];
        const outcomeDecision = primaryOutcomeDecisionByJourney.get(journey.pdp0JourneyRef);
        const desiredOutcomeRef = outcomeDecision
          && outcomeDecision.sourceJourneyRef === `.product-experience/pdp-0-product-truth/journey-catalog.yaml#journeys/@id=${journey.pdp0JourneyRef}`
          && JSON.stringify(outcomeDecision.sourceOutcomeRefs) === JSON.stringify(outcomeRefs)
          && JSON.stringify(contractOutcomes) === JSON.stringify(outcomeRefs)
          && p0OutcomeIds.has(outcomeDecision.primaryDesiredOutcomeRef)
          && outcomeRefs.includes(outcomeDecision.primaryDesiredOutcomeRef)
          && outcomeDecision.selectionStatus === "MEDIA_OWNER_EXPLICIT_PRIMARY_OUTCOME_SELECTION; REVIEW_PENDING"
          && outcomeDecision.runtimeAdmission === "NOT_ADMITTED" && outcomeDecision.acceptanceEffect === "none"
          ? outcomeDecision.primaryDesiredOutcomeRef : undefined;
        const projectedSteps = [];
        let projectedExplicitIntentCount = 0;
        let projectedViewPurposeIntentCount = 0;
        const sourceSteps = contract.steps ?? [];
        const authoredStepIdCounts = new Map();
        for (const sourceStep of sourceSteps) if (typeof sourceStep.stepId === "string") authoredStepIdCounts.set(sourceStep.stepId, (authoredStepIdCounts.get(sourceStep.stepId) ?? 0) + 1);
        for (const [index, step] of (contract.steps ?? []).entries()) {
          const viewRef = typeof step.view === "string" ? step.view : (typeof step.viewRef === "string" ? step.viewRef : undefined);
          const view = viewRef ? sourceViewById.get(viewRef) : undefined;
          const hasUniqueAuthoredId = typeof step.stepId === "string" && authoredStepIdCounts.get(step.stepId) === 1;
          const stepId = hasUniqueAuthoredId ? step.stepId : `${journey.id}.step-${String(index + 1).padStart(2, "0")}`;
          const explicitIntent = typeof step.intent === "string" ? step.intent
            : typeof step.viewIntent === "string" ? step.viewIntent
              : typeof step.label === "string" ? step.label : undefined;
          const intent = explicitIntent ?? (view && typeof view.purpose === "string" ? view.purpose : undefined);
          const stepSourceRef = `.product-experience/pdp-3-product-experience/${journey.contract}#/steps/${index}`;
          const ownerBinding = ownerBindingBySourceRef.get(stepSourceRef);
          if (typeof intent !== "string" || intent.trim().length === 0) {
            journeyProjectionAudit.sourceNullTransitions.push({ journeyId: journey.id, stepOrdinal: index + 1, sourceStepId: step.stepId ?? null, projectedStepId: null, sourceTransitionRef: step.transitionRef ?? null, sourceTransitionDisposition: step.transitionDisposition ?? null, nestedStepTransitionDisposition: step.stepDefinitionSemantics?.transitionDisposition ?? null, nestedActionTransitionDisposition: step.stepDefinitionSemantics?.action?.transitionDisposition ?? null, stepDefinitionTransitionApplicability: step.stepDefinitionSemantics?.transitionApplicability ?? null, transitionApplicability: step.transitionApplicability ?? null, p1OwnerBindingId: ownerBinding?.id ?? null, p1JourneyStepRef: ownerBinding?.journeyStepRef ?? null, p1OperationRef: ownerBinding?.operationRef ?? null, p1OperationKind: ownerBinding?.operationKind ?? null, p1OperationDefinitionRef: ownerBinding?.operationDefinitionRef ?? null, p1StateRefs: ownerBinding?.stateRefs ?? null, p1StateBindingDisposition: ownerBinding?.stateBindingDisposition ?? null, p1OwnerResultSemantics: ownerBinding?.ownerResultSemantics ?? null, p1FailClosedCases: ownerBinding?.failClosedCases ?? null, projectedTransitionRefs: null, disposition: classifyStepTransition(step, undefined, ownerBinding) });
            journeyProjectionAudit.omitted.push({ journeyId: journey.id, stepOrdinal: index + 1, sourceStepId: step.stepId ?? null, projectionStepIdCandidate: stepId, reason: "no exact authored intent, label, or directly linked view purpose; result text is not an intent", sourceRef: `${journey.contract}#/steps/${index}` });
            continue;
          }
          const candidateTransition = projectedTransitions.find((row) => {
            const binding = transitionBindingById.get(row.id);
            return binding && binding.stepRef === `.product-experience/pdp-3-product-experience/${journey.contract}#steps/${index}`
              && step.transitionDisposition?.transitionRef === "media-upload-and-artifact/T01"
              && step.resumeWorkflow?.orderedOperationRefs?.join("\u0000") === binding.workflowOperationRefs.join("\u0000")
              && step.requiredOperationRefs?.join("\u0000") === binding.workflowOperationRefs.join("\u0000");
          });
          const transitionRefs = candidateTransition ? [candidateTransition.id] : [];
          const transitionDisposition = classifyStepTransition(step, candidateTransition, ownerBinding);
          if (explicitIntent) projectedExplicitIntentCount += 1;
          else projectedViewPurposeIntentCount += 1;
          journeyProjectionAudit.sourceNullTransitions.push({ journeyId: journey.id, stepOrdinal: index + 1, sourceStepId: step.stepId ?? null, projectedStepId: stepId, sourceTransitionRef: step.transitionRef ?? null, sourceTransitionDisposition: step.transitionDisposition ?? null, nestedStepTransitionDisposition: step.stepDefinitionSemantics?.transitionDisposition ?? null, nestedActionTransitionDisposition: step.stepDefinitionSemantics?.action?.transitionDisposition ?? null, stepDefinitionTransitionApplicability: step.stepDefinitionSemantics?.transitionApplicability ?? null, transitionApplicability: step.transitionApplicability ?? null, p1OwnerBindingId: ownerBinding?.id ?? null, p1JourneyStepRef: ownerBinding?.journeyStepRef ?? null, p1OperationRef: ownerBinding?.operationRef ?? null, p1OperationKind: ownerBinding?.operationKind ?? null, p1OperationDefinitionRef: ownerBinding?.operationDefinitionRef ?? null, p1StateRefs: ownerBinding?.stateRefs ?? null, p1StateBindingDisposition: ownerBinding?.stateBindingDisposition ?? null, p1OwnerResultSemantics: ownerBinding?.ownerResultSemantics ?? null, p1FailClosedCases: ownerBinding?.failClosedCases ?? null, projectedTransitionRefs: transitionRefs, disposition: transitionDisposition });
          const oracleStep = oracleStepBySourceRef.get(stepSourceRef);
          const purposeBinding = purposeBindingBySourceRef.get(stepSourceRef);
          const versionBinding = versionBindingBySourceRef.get(stepSourceRef);
          const domainObjectSource = sources.find((source) => source.sourceRef === ".product-experience/pdp-1-domain-data/domain-objects.yaml")?.content ?? {};
          const semantics = projectPdp3JourneyStepSemantics({
            sourceRef: stepSourceRef,
            oracleStep,
            ownerBinding: ownerBinding ?? purposeBinding,
            sourceBindingRef: ownerBinding
              ? `.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedJourneyOperationBindings/records/@id=${ownerBinding.id}`
              : purposeBinding
                ? `.product-experience/pdp-3-product-experience/journey-purpose-bindings.yaml#records/@id=${purposeBinding.id}`
                : null,
            versionBinding,
            actionIds: new Set(actionRecords.map((action) => action.id)),
            operationKindsByRef,
            effectRefsByAction,
            finalityByAction: finalityRefsByAction,
            recoveryRefsByAction,
            failureRecoverySourceRefsByAction,
            validObjectRefs: new Set((domainObjectSource.objects ?? []).map((record) => record.id)),
            resolveDefinitionRef: (ref) => resolvePdp3BindingSourceRef(ref, sourceDocuments)
              ?? ((sources.find((source) => source.sourceRef === ".product-experience/pdp-0-product-truth/requirements.yaml")?.content?.requirements ?? [])
                .find((requirement) => requirement.id === ref)),
            onReject: (reason) => {
              journeyProjectionAudit.stepSemanticsFailureCounts[reason] = (journeyProjectionAudit.stepSemanticsFailureCounts[reason] ?? 0) + 1;
              journeyProjectionAudit.stepSemanticsFailures.push({ sourceRef: stepSourceRef, reason });
            },
          });
          if (semantics) {
            journeyProjectionAudit.stepSemanticsProjected += 1;
            journeyProjectionAudit.stepBindingDispositionCounts[semantics.bindingDisposition] = (journeyProjectionAudit.stepBindingDispositionCounts[semantics.bindingDisposition] ?? 0) + 1;
          } else {
            journeyProjectionAudit.stepSemanticsUnresolved += 1;
          }
          projectedSteps.push({ stepId, intent, ...(view ? { viewRef: view.id } : {}), transitionRefs, ...(semantics ? { semantics } : {}) });
        }
        const sourceScenarioRefs = [...new Set([
          ...(contract.scenarioRefs ?? []),
          ...(contract.steps ?? []).flatMap((sourceStep) => sourceStep.scenarioRefs ?? []),
        ])].filter((scenarioRef) => typeof scenarioRef === "string" && scenarioRef.length > 0);
        const bindings = scenarioBindingsByJourney.get(journey.pdp0JourneyRef) ?? [];
        const boundScenarioRefs = [...new Set(bindings.map((binding) => binding.scenarioRef))].sort();
        if (JSON.stringify(boundScenarioRefs) !== JSON.stringify([...sourceScenarioRefs].sort())) {
          throw new Error(`Journey scenario binding source mismatch for ${journey.pdp0JourneyRef}`);
        }
        const scenarioRefs = boundScenarioRefs;
        const projected = { id: journey.id, name: journey.title, actorRef: actorResolution.initiatingActorRef, steps: projectedSteps, ...(desiredOutcomeRef ? { desiredOutcomeRef } : {}), ...(scenarioRefs.length ? { scenarioRefs } : {}) };
        journeyProjectionAudit.projected.push({ journeyId: journey.id, sourceRef, actorRef: projected.actorRef, projectedStepCount: projectedSteps.length, sourceOutcomeRefs: outcomeRefs, desiredOutcomeRef: desiredOutcomeRef ?? null, primaryOutcomeDecisionRef: outcomeDecision ? `.product-experience/pdp-3-product-experience/journey-outcome-projection-decisions.yaml#records/@id=${outcomeDecision.id}` : null, intentSources: { explicit: projectedExplicitIntentCount, linkedViewPurposeProposalOnly: projectedViewPurposeIntentCount } });
        return [projected];
      });
      const projectedJourneyIds = new Set(projectedJourneys.map((journey) => journey.id));
      const journeyProjectionBlocker = `The candidate projects ${projectedJourneys.length}/${(journeys.journeys ?? []).length} journeys, ${projectedJourneys.reduce((count, journey) => count + journey.steps.length, 0)}/${p3Steps} steps, and typed step semantics for ${journeyProjectionAudit.stepSemanticsProjected}/${p3Steps} projected steps (${journeyProjectionAudit.stepSemanticsUnresolved} could not be resolved from the exact step-oracle source). Binding dispositions: ${JSON.stringify(journeyProjectionAudit.stepBindingDispositionCounts)}. Step semantics join each exact contract-step sourceRef to step-definition-oracles.yaml and the 19 exact P1 owner operation bindings; source actor/action/operation/guard/effect/finality/recovery references are projected only where declared, and local/session/no-dispatch and unresolved source cases stay explicit. ${journeyProjectionAudit.omitted.length} steps remain omitted for missing exact intent; step-view ${journeyStepGapCounts.stepViewLinked} linked/${journeyStepGapCounts.stepViewUnresolved} unresolved; ${p3JourneysWithScenarioRefs}/${(journeys.journeys ?? []).length} journeys have scenario refs. Candidate source mapping does not evaluate guard facts, dispatch operations, prove runtime observation, or establish independent PDP acceptance or lifecycle phase receipts.`;
      const componentIds = new Set((componentContracts.components ?? []).map((component) => component.id));
      const renderKind = (channelRef) => ({
        "media.channel.web": "web",
        "media.channel.cli": "cli",
        "media.channel.grpc-api": "api",
        "media.channel.http-api": "api",
        "media.channel.sdk": "other",
      })[channelRef] ?? "other";
      validateMediaPublicTaxonomyCandidates({ taxonomy: publicTaxonomy, actions, operations: domainOperations });
      const candidateActions = actionRecords.map((action) => ({
        id: action.id,
        name: action.label,
        kind: "user",
        description: action.effect,
        preconditions: action.preconditions ?? [],
        producesEffectRefs: definedSemantics.effectRefsByAction.get(action.id) ?? [],
      }));
      const canonicalStates = (stateModels.models ?? []).flatMap((model) => (model.states ?? [])
        .filter((state) => state && typeof state === "object" && typeof state.id === "string" && typeof state.terminal === "boolean" && typeof state.meaning === "string")
        .map((state) => ({
        id: `${model.modelId}.${state.id}`,
        name: `${model.modelId}: ${state.id}`,
        description: `${model.purpose}: ${state.meaning}`,
        isTerminal: state.terminal,
        invariants: model.invariants ?? [],
      })));
      const localViewProjection = buildLocalViewObservationStateProjection({
        predicates: viewObservationPredicates.predicates ?? [],
        factSchemas: viewObservationInputs.factSchemas ?? [],
        views: sourceViews,
        viewDispositions: viewStateDispositions.views ?? [],
      });
      const localViewStates = localViewProjection.states;
      if (viewObservationPredicates.viewCount !== sourceViews.length || viewObservationPredicates.predicateCount !== localViewStates.length) {
        throw new Error("View-state projection source census mismatch");
      }
      const localScenarioContextBindings = experienceBindings.scenarioStartingContextBindings?.records ?? [];
      const localScenarioContextStates = localScenarioContextBindings.map((binding) => ({
        id: binding.localContextRef,
        name: binding.contextKind.replaceAll("_", " ").toLowerCase(),
        description: `${binding.meaning} Local synthetic context only; this is not a canonical PDP-1 domain state or runtime observation.`,
        isTerminal: false,
        invariants: ["LOCAL_SYNTHETIC_CONTEXT_ONLY", "NOT_A_PDP1_DOMAIN_STATE", "RUNTIME_ADMISSION_NOT_ADMITTED"],
      }));
      const allStates = [...canonicalStates, ...localViewStates, ...localScenarioContextStates];
      const localViewStateRefs = localViewProjection.refsByView;
      const screens = [
        ...(screenRegistry.screens ?? []).map((screen) => ({
          id: screen.id,
          name: screen.label,
          intent: screen.purpose,
          componentRefs: (screenContractByViewId.get(screen.id)?.componentIds ?? []).filter((componentRef) => componentIds.has(componentRef)),
          journeyRefs: (screen.journeyRefs ?? []).filter((journeyRef) => projectedJourneyIds.has(journeyRef)),
          stateRefs: localViewStateRefs.get(screen.id) ?? [],
        })),
        ...(screenRegistry.laneViews ?? []).map((view) => ({
          id: view.id,
          name: view.label,
          intent: view.purpose,
          componentRefs: (screenContractByViewId.get(view.id)?.componentIds ?? []).filter((componentRef) => componentIds.has(componentRef)),
          journeyRefs: (view.journeyRefs ?? []).filter((journeyRef) => projectedJourneyIds.has(journeyRef)),
          stateRefs: localViewStateRefs.get(view.id) ?? [],
        })),
      ];
      const componentSourceDispositions = buildPdp3ComponentSourceDispositions(
        componentContracts.components ?? [], componentReuseAudit,
      );
      const stateIds = new Set(allStates.map((state) => state.id));
      const linkedScenarioIds = new Set([
        ...journeyContracts.flatMap((journey) => journey.scenarioRefs ?? []),
        ...journeyContracts.flatMap((journey) => (journey.steps ?? []).flatMap((step) => step.scenarioRefs ?? [])),
        ...actionRecords.flatMap((action) => action.scenarioRefs ?? []),
      ]);
      const fixtureByScenarioId = new Map((scenarioFixtures.fixtures ?? []).map((fixture) => [fixture.id, fixture]));
      const bindingsByScenarioId = new Map((experienceBindings.scenarioStartingStateBindings ?? []).map((binding) => [binding.scenarioRef, binding]));
      const contextBindingsByScenarioId = new Map(localScenarioContextBindings.map((binding) => [binding.scenarioRef, binding]));
      const scenarioRecords = [...linkedScenarioIds].flatMap((scenarioId) => {
        const fixture = fixtureByScenarioId.get(scenarioId);
        const canonicalBinding = bindingsByScenarioId.get(scenarioId);
        const contextBinding = contextBindingsByScenarioId.get(scenarioId);
        const startingStateRef = canonicalBinding?.startingStateRef ?? contextBinding?.localContextRef;
        const sourceFixtureKey = canonicalBinding?.sourceFixtureKey ?? contextBinding?.fixtureKey;
        if (!fixture || !sourceFixtureKey || !startingStateRef || !stateIds.has(startingStateRef)) return [];
        const sourceKeyExists = new RegExp(`^[ \\t]*["']${sourceFixtureKey}["']:[ \\t]*`, "mu").test(fixtureSource);
        if (!sourceKeyExists) return [];
        return [{
          scenario: {
            id: fixture.id,
            name: fixture.id,
            contextDimensions: {},
            startingStateRef,
            description: fixture.initialConditions,
          },
          fixture: {
            id: `media.fixture.${fixture.id.slice("media.scenario.".length)}`,
            scenarioRef: fixture.id,
            data: {
              sourceFixtureRef: fixture.sourceFixtureRef,
              sourcePath: "libs/media-experience-simulation/src/fixtures.ts",
              sourceFixtureKey,
              initialConditions: fixture.initialConditions,
              expected: fixture.expected,
              ...(contextBinding ? {
                localContextRef: contextBinding.localContextRef,
                startingStateDisposition: "LOCAL_SYNTHETIC_CONTEXT_ONLY; NOT_A_PDP1_STATE_OR_RUNTIME_OBSERVATION",
              } : { startingStateDisposition: "EXACT_CANONICAL_PDP1_STATE_REFERENCE" }),
            },
          },
        }];
      });
      const recoverySourceProposals = (recovery.contracts ?? []).map((contract) => ({
        id: contract.id,
        stateProposal: contract.state,
        allowedProposal: contract.allowed,
        blockedProposal: contract.blocked,
      }));
      const legacyFinalityMappings = actionRecords
        .filter((action) => typeof action.finality === "string" && typeof action.reversible === "boolean"
          && typeof action.confirmation === "string"
          && /require a separate explicit confirmation before dispatch/iu.test(action.confirmation))
        .map((action) => ({
          id: `${action.id}.finality`,
          actionRef: action.id,
          description: action.finality,
          confirmationRequired: true,
          undoable: action.reversible,
        }));
      const explicitFinalityActions = new Set(definedSemantics.finality.map((entry) => entry.actionRef));
      const finalityMappings = [...legacyFinalityMappings.filter((entry) => !explicitFinalityActions.has(entry.actionRef)), ...definedSemantics.finality];
      const recoveryMappingComplete = (recovery.contracts ?? []).length > 0 && definedSemantics.recoveries.length === recovery.contracts.length;
      return {
        id: "media.experience-definition.candidate",
        subjectId: screenRegistry.productId,
        schemaVersion: experienceSpecificationContract.module.EXPERIENCE_SPECIFICATION_SCHEMA_VERSION,
        contextDimensions: channels.channels?.length ? [{
          id: "media.context.application-channel",
          semanticKind: "application-channel",
          displayName: "Application channel",
          importance: "primary",
          valueType: "enum",
          allowedValues: channels.channels.map((channel) => channel.channelRef),
        }] : [],
        renderTargets: (channels.channels ?? []).map((channel) => ({
          id: channel.channelRef,
          kind: renderKind(channel.channelRef),
          displayName: channel.channelRef.replace(/^media\.channel\./u, "").toUpperCase(),
          description: `${channel.role}; ${channel.support}`,
        })),
        componentContracts: (componentContracts.components ?? []).map((component) => ({
          id: component.id,
          name: component.id,
          semanticPurpose: component.purpose,
          // PXD-083 approves candidate required-prop mapping for the exact
          // 28-family Media-owned formal-schema population. This is source
          // projection only; public implementation and admission remain open.
          requiredProps: component.typedDefinition
            ? component.typedDefinition.props.filter((prop) => prop.required === true).map((prop) => prop.name)
            : component.requiredProps ?? [],
        })),
        views: screens,
        journeys: projectedJourneys,
        interactions: (interactions.interactions ?? []).filter((interaction) => actionRecords.some((action) => action.id === interaction.effectRef)).map((interaction) => ({
          id: interaction.id,
          name: interaction.id,
          trigger: interaction.input,
          preconditions: actionRecords.find((action) => action.id === interaction.effectRef)?.preconditions ?? [],
          actionRef: interaction.effectRef,
        })),
        states: allStates,
        transitions: projectedTransitions,
        actions: candidateActions,
        effects: definedSemantics.effects,
        finality: finalityMappings,
        recovery: definedSemantics.recoveries,
        scenarios: scenarioRecords.map((record) => record.scenario),
        fixtures: scenarioRecords.map((record) => record.fixture),
        search: (searchInspection.search ?? []).map((entry) => ({
          id: entry.id,
          name: entry.name,
          searchableTypes: entry.searchableTypes,
          description: entry.description,
        })),
        inspections: (searchInspection.inspections ?? []).map((entry) => ({
          id: entry.id,
          projectionKind: entry.projectionKind,
          description: entry.description,
        })),
        createdAt: generatedAt,
        updatedAt: generatedAt,
        _mappingReview: {
          generationTimestampSemantics: "createdAt/updatedAt record this candidate projection build only; they are not canonical Media authority timestamps.",
            mappedFields: ["id", "subjectId", "schemaVersion", "contextDimensions", "renderTargets", "componentContracts", "views", "journeys", "interactions", "states", "actions", "effects", "finality", "recovery", "scenarios", "fixtures", "search", "inspections", "createdAt", "updatedAt"],
          fieldDispositions: {
            id: { status: "DETERMINISTIC_CANDIDATE_IDENTIFIER", source: "projection generator" },
            subjectId: { status: "DIRECT_SOURCE_COPY", source: "screen-registry.yaml#productId" },
            schemaVersion: { status: "PUBLIC_CONTRACT_CONSTANT", source: "@ghatana/experience-specification" },
            contextDimensions: { status: "DIRECT_PROPOSAL_MAPPING", source: "application-channel-registry.yaml#channels" },
            renderTargets: { status: "DIRECT_PROPOSAL_MAPPING", source: "application-channel-registry.yaml#channels" },
            componentContracts: { status: "PXD-083-BOUNDED-MEDIA-SOURCE-REQUIRED-PROP-CANDIDATES; PUBLIC-IMPLEMENTATION-AND-ADMISSION-SEPARATE", source: "component-contracts.yaml#components[].typedDefinition.props; component-value-types.yaml#/$defs; exact 28-family denominator enforced by validateTypedComponentContracts" },
      views: { status: `DIRECT_VIEW_IDENTITY_AND_LOCAL_OBSERVATION_STATE_MAPPING_${localViewStates.length}_PREDICATES; CANONICAL_PDP1_STATE_BINDINGS_REMAIN_SEPARATE`, source: "screen-registry.yaml#screens,laneViews; view-observation-predicates.yaml#predicates; view-observation-input-contracts.yaml#factSchemas; view-state-binding-dispositions.yaml#views" },
            journeys: { status: `PARTIAL_SOURCE_PROJECTION_${projectedJourneys.length}_OF_${(journeys.journeys ?? []).length}_JOURNEYS_${projectedJourneys.reduce((count, journey) => count + journey.steps.length, 0)}_OF_${p3Steps}_STEPS; OWNER_REVIEW_PENDING`, source: "journey-registry.yaml#journeys; journey-contracts/*.yaml#steps; pdp-0-product-truth/journey-actor-resolutions.yaml#journeys; journey-catalog.yaml#journeys; goals-jtbd.yaml#outcomes; screen-registry.yaml#screens,laneViews" },
            interactions: { status: "DIRECT_INTERACTION_AND_ACTION_PRECONDITION_MAPPING", source: "interaction-registry.yaml#interactions; action-registry.yaml#actions[].preconditions" },
            states: { status: `PDP0_DOMAIN_STATE_PROPOSALS_PLUS_${localViewStates.length}_TYPED_LOCAL_VIEW_OBSERVATION_STATES; CANONICAL_PDP1_STATE_ACCEPTANCE_SEPARATE`, source: "state-models.yaml#models[].states; view-observation-predicates.yaml#predicates joined to view-observation-input-contracts.yaml#factSchemas" },
            transitions: { status: `EXACT_SOURCE_EDGE_CANDIDATES_${projectedTransitions.length}; UNRESOLVED_APPLICABLE_COMMANDS_${journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "UNRESOLVED_APPLICABLE_COMMAND").length}`, source: "transitions.yaml#transitionRecords joined to state-transition-bindings.yaml#ownerTransitionProjectionCandidates.records and effective journey-step transition dispositions" },
            actions: { status: `DIRECT_UI_PROPOSAL_MAPPING; ${candidateActions.filter((action) => action.producesEffectRefs.length).length}_BOUNDED_PUBLIC_TAXONOMY_CANDIDATES_INCLUDING_THREE_PXD-281_ACTIONS; TWO_SHARED_HANDOFFS_EXPLICITLY_UNADMITTED_EXTERNAL_OWNER_ROLES`, source: "action-registry.yaml#actions and #ownerDefinedActions; public-effect-finality-taxonomy.yaml#records" },
            effects: { status: `${definedSemantics.effects.length}_BOUNDED_ENUM_CANDIDATES_INCLUDING_THREE_PXD-281_ACTIONS_PLUS_HISTORICAL_PUBLIC_RECORDS; RUNTIME_AND_PHASE_ACCEPTANCE_PENDING`, source: "public-effect-finality-taxonomy.yaml#records[].publicEffectCandidate" },
            finality: { status: `${finalityMappings.length}_BOUNDED_ENUM_CANDIDATES_INCLUDING_THREE_PXD-281_ACTIONS_PLUS_HISTORICAL_PUBLIC_RECORDS; RUNTIME_AND_PHASE_ACCEPTANCE_PENDING`, source: "public-effect-finality-taxonomy.yaml#records[].publicFinalityCandidate" },
            recovery: { status: recoveryMappingComplete ? "OWNER_ACCEPTED_DEFINITION_RECORDS; RUNTIME_AND_INDEPENDENT_ACCEPTANCE_NOT_ADMITTED" : "SOURCE_PROPOSALS_AND_CROSS-REFERENCES_RECORDED; PUBLIC_BOOLEAN_BINDINGS_UNRESOLVED", source: "recovery-finality-contracts.yaml#contracts[].definitionSemantics.publicRecovery; experience-source-bindings.yaml#recoveryCrossReferences" },
            scenarios: { status: `DIRECT_${scenarioRecords.length}_OF_${scenarioFixtures.fixtures?.length ?? 0}_SCENARIO_START_BINDINGS; CANONICAL_AND_LOCAL_SYNTHETIC_CONTEXTS_EXPLICITLY_DISTINCT`, source: "scenario-fixture-registry.yaml#fixtures; experience-source-bindings.yaml#scenarioStartingStateBindings and #scenarioStartingContextBindings.records; journey-contracts/*.yaml#scenarioRefs" },
            fixtures: { status: `DIRECT_${scenarioRecords.length}_OF_${scenarioFixtures.fixtures?.length ?? 0}_EXECUTABLE_SOURCE_FIXTURE_BINDINGS`, source: "scenario-fixture-registry.yaml#fixtures; libs/media-experience-simulation/src/fixtures.ts" },
            search: { status: "DIRECT_SOURCE_PROPOSAL; TYPE_OWNER_AND_QUERY_REVIEW_PENDING", source: "search-inspection-contracts.yaml#search and sourceBindings.searches" },
            inspections: { status: "DIRECT_SOURCE_PROPOSAL; SOURCE_OWNER_REVIEW_PENDING", source: "search-inspection-contracts.yaml#inspections and sourceBindings.inspections" },
            createdAt: { status: "PROJECTION_GENERATION_METADATA", source: "generator event" },
            updatedAt: { status: "PROJECTION_GENERATION_METADATA", source: "generator event" },
          },
          collectionCounts: {
            componentSourceDispositions: {
              contractOnly: componentSourceDispositions.filter((row) => row.disposition === "MEDIA_CONTRACT_ONLY_DEFINITION").length,
              sourceAndPublicExportIdentityObserved: componentSourceDispositions.filter((row) => row.disposition === "EXACT_SOURCE_AND_PUBLIC_EXPORT_IDENTITY_OBSERVED").length,
            },
            views: screens.length,
            localViewObservationStates: localViewStates.length,
            localViewObservationPredicates: viewObservationPredicates.predicates?.length ?? 0,
            registryJourneys: (journeys.journeys ?? []).length,
            projectedJourneys: projectedJourneys.length,
            registryActions: candidateActions.length,
              registryInteractions: (interactions.interactions ?? []).length,
              projectedStates: allStates.length,
              explicitFinalityCandidates: finalityMappings.length,
              linkedScenarioCandidates: scenarioRecords.length,
              linkedFixtureCandidates: scenarioRecords.length,
            searchContracts: (searchInspection.search ?? []).length,
            inspectionContracts: (searchInspection.inspections ?? []).length,
          },
          journeyBindingAudit: {
            p0InitiatorAvailability: {
              sourceRef: ".product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml",
              resolvedCount: p0InitiatorResolutions.length,
              sourceCount: (p0JourneyActorResolutions.journeys ?? []).length,
              projectedAsCandidateActorRefs: projectedJourneys.length,
              disposition: "BOUNDED_MEDIA_OWNER_REPRESENTATIVE_INITIATORS_PROJECTED_AS_CANDIDATE_ACTOR_REFS; COLLABORATORS_AND_AUTHORIZATION_UNCHANGED; P0-010_AND_PDP3_OWNER_REVIEW_PENDING",
            },
            p3OrderedStepCount: p3Steps,
            sourceJourneyCount: (journeys.journeys ?? []).length,
            projectedJourneyCount: projectedJourneys.length,
            projectedStepCount: projectedJourneys.reduce((count, journey) => count + journey.steps.length, 0),
            typedStepSemanticsProjected: journeyProjectionAudit.stepSemanticsProjected,
            typedStepSemanticsUnresolved: journeyProjectionAudit.stepSemanticsUnresolved,
            stepBindingDispositionCounts: journeyProjectionAudit.stepBindingDispositionCounts,
            stepSemanticsFailureCounts: journeyProjectionAudit.stepSemanticsFailureCounts,
            stepSemanticsFailures: journeyProjectionAudit.stepSemanticsFailures,
            desiredOutcomeProjection: { projectedCount: projectedJourneys.filter((journey) => journey.desiredOutcomeRef).length, omittedMultipleOrMismatchedSourceOutcomeCount: projectedJourneys.filter((journey) => !journey.desiredOutcomeRef).length, source: "exact PDP-0 full outcomeRefs plus P3 explicit primary-outcome decision; full plural source refs retained in projectedSourceRows; owner review pending" },
            stepIntentProjection: {
              explicitSourceIntentCount: journeyProjectionAudit.projected.reduce((count, item) => count + item.intentSources.explicit, 0),
              linkedViewPurposeProposalOnlyCount: journeyProjectionAudit.projected.reduce((count, item) => count + item.intentSources.linkedViewPurposeProposalOnly, 0),
              omitted: journeyProjectionAudit.omitted,
              viewPurposeDisposition: "SOURCE_PROPOSAL_ONLY; DIRECT_VIEW_PURPOSE_TEXT_COPIED_VERBATIM; OWNER_REVIEW_AND_SEMANTIC_ACCEPTANCE_PENDING; RESULT_TEXT_NEVER_USED_AS_INTENT",
              idTransformation: "Preserve unique source-authored stepId; otherwise use <journeyId>.step-<two-digit source ordinal> as deterministic projection-only ID, including missing or repeated IDs.",
            },
            transitionProjection: {
              sourceNullCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.sourceTransitionRef == null).length,
              sourceNoMutationReasonCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "SOURCE_BACKED_NO_TRANSITION").length,
              sourceInitialAdmissionCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "SOURCE_BACKED_INITIAL_ADMISSION_NO_EXISTING_TRANSITION").length,
              sourceLocalNoCanonicalTransitionCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "SOURCE_BACKED_LOCAL_NO_CANONICAL_TRANSITION").length,
              conditionalOrRequestObservationCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "CONDITIONAL_OR_REQUEST_OBSERVATION" || step.disposition === "SOURCE_BACKED_CONDITIONAL_OR_NONTRANSITION").length,
              unresolvedApplicableCommandCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "UNRESOLVED_APPLICABLE_COMMAND").length,
              mixedOrOtherDispositionCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "MIXED_OR_OTHER_SOURCE_DISPOSITION").length,
              unresolvedSourceDispositionCount: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "MIXED_OR_OTHER_SOURCE_DISPOSITION" || step.disposition === "UNRESOLVED_APPLICABLE_COMMAND" || step.disposition === "UNRESOLVED_TRANSITION_REFERENCE").length,
              unresolvedSourceDispositionRows: journeyProjectionAudit.sourceNullTransitions.filter((step) => step.disposition === "MIXED_OR_OTHER_SOURCE_DISPOSITION" || step.disposition === "UNRESOLVED_APPLICABLE_COMMAND" || step.disposition === "UNRESOLVED_TRANSITION_REFERENCE").map(({ journeyId, stepOrdinal, sourceStepId, sourceTransitionRef, disposition }) => ({ journeyId, stepOrdinal, sourceStepId, sourceTransitionRef, disposition })),
              rows: journeyProjectionAudit.sourceNullTransitions,
              disposition: "Effective source transition dispositions include top-level step.transitionDisposition, stepDefinitionSemantics.transitionDisposition, nested stepDefinitionSemantics.action.transitionDisposition, step.transitionApplicability, and stepDefinitionSemantics.transitionApplicability. Explicit no-transition/query/local/observation definitions and request-only/conditional definitions are classified from source evidence when legacy transitionRef is null. Mixed source evidence, unresolved applicability, and unbound applicable command edges remain visible as transition blockers; request acceptance does not project CANCELLED, RUNNING, or restored state. Public transitionRefs: [] remains the schema-required candidate placeholder.",
            },
            projectedSourceRows: journeyProjectionAudit.projected,
            omittedJourneys: journeyProjectionAudit.omitted.filter((entry) => !entry.stepOrdinal),
            stepBindingCounts: journeyStepGapCounts,
            stepBindingCountsBasis: "HISTORICAL_COVERAGE_OBSERVATION_NOT_CURRENT; inventory counts are not acceptance or gap-closure evidence",
            stepViewBindingSourceAudit: journeyStepBindings.screenContractRef ?? {},
            journeyScenarioReferenceCounts: {
              withRefs: p3JourneysWithScenarioRefs,
              withoutRefs: p3JourneysWithoutScenarioRefs,
              referenceCount: journeyScenarioReferenceCount,
              source: "currentStepBindingObservation.scenarioReferences plus exact journey-contract scenarioRefs and steps[].scenarioRefs",
            },
            remainingGap: journeyProjectionBlocker,
          },
          ownerDecisionStatus: "PENDING; directly projected records and schema validation do not establish semantic acceptance or phase closure.",
          definitionSemantics: { projectedEffects: definedSemantics.effects.length, projectedExplicitFinality: definedSemantics.finality.length, conditionalOrUnknownActions: definedSemantics.conditionalActions, unmappedPublicActions: definedSemantics.unmappedPublicActions, unmappedApplicableActions: definedSemantics.unmappedApplicableActions, explicitUnadmittedExternalOwnerActions: definedSemantics.explicitUnadmittedExternalOwnerActions, projectedRecoveries: definedSemantics.recoveries.length, recoverySourceCount: (recovery.contracts ?? []).length, recoveryMappingComplete, mappingDecisionRef: ".product-experience/decision-log.md#PXD-078", additionalMappingDecisionRefs: [".product-experience/decision-log.md#PXD-281"], mappingDecisionScope: "PXD-078 keeps its original 144-action cohort; PXD-281 maps exactly three named actions; Shared handoffs remain explicitly unmapped external-owner roles.", admission: "NOT_ADMITTED; DEFINITION_ONLY" },
          componentSourceDispositions,
          recoverySourceProposals,
          recoverySourceCrossReferences: experienceBindings.recoveryCrossReferences ?? [],
        },
      };
    },
    ownerResolvers: (sources) => {
      const sourceDocuments = Object.fromEntries(sources.map((source) => [source.sourceRef, source.content]));
      const domainObjectDocument = sources.find((source) => source.sourceRef.endsWith("/domain-objects.yaml"))?.content ?? {};
      const domainObjects = domainObjectDocument.objects ?? domainObjectDocument.domainObjects ?? [];
      const searchableTypeIds = new Set(domainObjects.map((object) => object.id));
      const actorIds = new Set(sources.find((source) => source.sourceRef.endsWith("/actors-responsibilities.yaml"))?.content?.actors?.map((actor) => actor.id) ?? []);
      const outcomeIds = new Set(sources.find((source) => source.sourceRef.endsWith("/goals-jtbd.yaml"))?.content?.outcomes?.map((outcome) => outcome.id) ?? []);
      const requirementIds = new Set(sources.find((source) => source.sourceRef.endsWith("/requirements.yaml"))?.content?.requirements?.map((requirement) => requirement.id) ?? []);
      const transitionGuardIds = new Set(sources.find((source) => source.sourceRef.endsWith("/state-transition-bindings.yaml"))?.content?.ownerTransitionProjectionCandidates?.records?.flatMap((record) => record.publicTransition?.guards ?? []) ?? []);
      const stepOracle = sources.find((source) => source.sourceRef.endsWith("/step-definition-oracles.yaml"))?.content ?? {};
      const sourceGuardIds = new Set((stepOracle.journeys ?? []).flatMap((journey) => (journey.steps ?? []).flatMap((step) => step.canonicalBindings?.guardRefs ?? [])));
      const operationKinds = new Map();
      const addKind = (record) => {
        if (!record || typeof record !== "object") return;
        const kind = record.operationKind ?? record.ownerDefinition?.operationKind;
        if (kind !== "COMMAND" && kind !== "QUERY") return;
        for (const ref of [record.id, ...(record.operationRefs ?? [])]) if (typeof ref === "string") operationKinds.set(ref, kind);
      };
      const operationDocument = sourceDocuments[".product-experience/pdp-1-domain-data/operations.yaml"] ?? {};
      const versionBindingDocument = sourceDocuments[".product-experience/pdp-3-product-experience/step-version-binding-contracts.yaml"] ?? {};
      const validationJourneyContractById = new Map(Object.entries(sourceDocuments)
        .filter(([sourceRef, content]) => sourceRef.startsWith(".product-experience/pdp-3-product-experience/journey-contracts/")
          && typeof content?.journeyId === "string")
        .map(([, content]) => [content.journeyId, content]));
      const publicStepOwner = (binding) => {
        const match = binding?.stepRef?.match(/#\/steps\/(\d+)$/u);
        const sourceContract = validationJourneyContractById.get(binding?.journeyRef);
        if (!match || !Array.isArray(sourceContract?.steps)) return null;
        const ordinal = Number(match[1]);
        const step = sourceContract.steps[ordinal];
        if (!step) return null;
        const authoredIdCount = typeof step.stepId === "string"
          ? sourceContract.steps.filter((candidate) => candidate.stepId === step.stepId).length : 0;
        const stepId = typeof step.stepId === "string" && authoredIdCount === 1
          ? step.stepId : `${binding.journeyRef}.step-${String(ordinal + 1).padStart(2, "0")}`;
        return `journey '${binding.journeyRef}' step '${stepId}'`;
      };
      const versionBindingByRef = new Map((versionBindingDocument.records ?? []).flatMap((binding) => {
        const recordRef = `.product-experience/pdp-3-product-experience/step-version-binding-contracts.yaml#records/@id=${binding.id}`;
        const owner = publicStepOwner(binding);
        return (binding.versionFieldBindings ?? []).map((field) => {
          const ref = `${recordRef}/versionFieldBindings/@id=${field.id}`;
          const resolved = resolvePdp3BindingSourceRef(ref, sourceDocuments);
          const localSelectionCoverage = resolved?.coverageDisposition === "VERSIONED_OBJECT_HAS_NO_SOURCE_BOUND_REQUEST_OR_RESULT_VERSION_FIELD; KEEP_VERSION_OBSERVATION_UNKNOWN"
            && Array.isArray(resolved.fields) && resolved.fields.length > 0
            && binding.localDraftRevisionContractRef?.endsWith("/localRevisionRule")
            && Boolean(resolvePdp3BindingSourceRef(binding.localDraftRevisionContractRef, sourceDocuments))
            && resolved.fields.every((versionField) => versionField.direction === "LOCAL_SELECTION"
              && versionField.requiredVersionBinding === "LOCAL_EXACT_ARTIFACT_VERSION_IDENTITY_SELECTION; NO_DOMAIN_DISPATCH"
              && versionField.boundObjectRefs?.includes(resolved.objectRef)
              && Boolean(resolvePdp3BindingSourceRef(versionField.requestSchemaRef, sourceDocuments))
              && versionField.fieldSelector === ".product-experience/pdp-2-design-interface-system/component-value-types.yaml#/$defs/ExactArtifactVersionRef"
              && Boolean(resolvePdp3BindingSourceRef(versionField.fieldSelector, sourceDocuments))
              && ["media.component-value-types.v1#/$defs/ArtifactVersionCandidate", "media.component-value-types.v1#/$defs/SourceVersionCandidate"].includes(versionField.candidateSchemaRef)
              && versionField.versionRule?.includes("full artifact version identity tuple"))
            && resolved.objectRef === "media.domain.artifact-version"
            && JSON.stringify(resolved.exactVersionTupleRequirement) === JSON.stringify(["versionId"])
            && JSON.stringify(resolved.canonicalVersionIdentityRequirement?.exactTupleFields) === JSON.stringify(["tenantId", "artifactId", "versionId"]);
          const explicitUnknownVersion = resolved?.coverageDisposition === "VERSIONED_OBJECT_HAS_NO_SOURCE_BOUND_REQUEST_OR_RESULT_VERSION_FIELD; KEEP_VERSION_OBSERVATION_UNKNOWN"
            && Array.isArray(resolved.fields) && resolved.fields.length === 0
            && Array.isArray(resolved.exactVersionTupleRequirement) && resolved.exactVersionTupleRequirement.length > 0
            && resolved.canonicalVersionIdentityRequirement?.missingOrStaleDisposition === "UNKNOWN"
            && resolved.canonicalVersionIdentityRequirement?.foreignTenantOrMixedVersionDisposition === "UNKNOWN";
          const supported = ["EXACT_VERSION_REQUEST_OR_RESULT_FIELD_BOUND", "EXACT_VERSION_REQUEST_FIELD_BOUND",
            "EXACT_VERSION_RESULT_FIELD_BOUND",
            "EXACT_TYPED_CONSENT_REVISION_OBSERVATION; LOGICAL_DEFINITION_ONLY; TRANSPORT_NOT_ADMITTED"].includes(resolved?.coverageDisposition)
            || (resolved?.coverageDisposition === "ARTIFACT_VERSION_IS_TRANSITIVE_THROUGH_EXACT_CAPTION_VERSION_IDENTITY; COMPARISON_RESULT_HAS_NO_DIRECT_TYPED_SOURCE_VERSION_FIELD; DO_NOT_INFER_SOURCE_VERSION"
              && Array.isArray(resolved.transitiveVersionJoins) && resolved.transitiveVersionJoins.length > 0)
            || (resolved?.applicabilityContract?.disposition === "NOT_YET_ISSUED_AT_THIS_STEP"
              && resolved.applicabilityContract.runtimeAdmission === "NOT_ADMITTED"
              && Boolean(resolvePdp3BindingSourceRef(resolved.applicabilityContract.sourceContractRef, sourceDocuments))
              && Boolean(resolvePdp3BindingSourceRef(resolved.applicabilityContract.exactDeferredResultRef, sourceDocuments)))
            || (Array.isArray(resolved?.logicalVersionJoin?.canonicalTuple)
              && resolved.logicalVersionJoin.canonicalTuple.includes("tenantId")
              && resolved.logicalVersionJoin.runtimeAdmission === "NOT_ADMITTED"
              && Boolean(resolvePdp3BindingSourceRef(resolved.logicalVersionJoin.candidateObservationContractRef, sourceDocuments)))
            || localSelectionCoverage || explicitUnknownVersion;
          return [ref, supported ? owner : null];
        }).filter(([, owner]) => owner !== null);
      }));
      const stepScopedSemanticRefs = new Map();
      for (const oracleJourney of stepOracle.journeys ?? []) {
        const sourceContract = validationJourneyContractById.get(oracleJourney.journeyId);
        for (const oracleStep of oracleJourney.steps ?? []) {
          const match = oracleStep.sourceRef?.match(/#\/steps\/(\d+)$/u);
          if (!match || !Array.isArray(sourceContract?.steps)) continue;
          const ordinal = Number(match[1]);
          const sourceStep = sourceContract.steps[ordinal];
          if (!sourceStep) continue;
          const duplicateIdCount = typeof sourceStep.stepId === "string"
            ? sourceContract.steps.filter((candidate) => candidate.stepId === sourceStep.stepId).length : 0;
          const stepId = typeof sourceStep.stepId === "string" && duplicateIdCount === 1
            ? sourceStep.stepId : `${oracleJourney.journeyId}.step-${String(ordinal + 1).padStart(2, "0")}`;
          const owner = `journey '${oracleJourney.journeyId}' step '${stepId}'`;
          for (const ref of oracleStep.actorRefs ?? []) {
            if (!actorIds.has(ref)) continue;
            const scopedRef = `actor:${ref}`;
            if (!stepScopedSemanticRefs.has(scopedRef)) stepScopedSemanticRefs.set(scopedRef, new Set());
            stepScopedSemanticRefs.get(scopedRef).add(owner);
          }
        }
      }
      for (const versionBinding of versionBindingDocument.records ?? []) {
        const owner = publicStepOwner(versionBinding);
        if (!owner) continue;
        const oracleStep = (stepOracle.journeys ?? []).flatMap((journey) => journey.steps ?? []).find((step) => step.sourceRef === versionBinding.stepRef);
        const ownerBinding = (operationDocument.ownerDefinedJourneyOperationBindings?.records ?? [])
          .find((binding) => binding.journeyStepRef.replace("#steps/", "#/steps/") === versionBinding.stepRef);
        const resolveSourceDefinition = (ref) => resolvePdp3BindingSourceRef(ref, sourceDocuments);
        const stateRefs = (ownerBinding?.stateRefs ?? oracleStep?.canonicalBindings?.ownerStateRefs ?? oracleStep?.canonicalBindings?.stateRefs ?? [])
          .map((ref) => resolvePdp1StateReference(ref, resolveSourceDefinition));
        const authorityRefs = ownerBinding?.authorityRefs ?? oracleStep?.canonicalBindings?.ownerAuthorityRefs ?? oracleStep?.canonicalBindings?.authorityRefs ?? [];
        const actorRefs = oracleStep?.actorRefs ?? oracleStep?.canonicalBindings?.actorRefs ?? [];
        for (const [kind, refs] of [["actor", actorRefs], ["state", stateRefs], ["authority", authorityRefs]]) {
          for (const ref of refs) {
            const resolved = resolvePdp3BindingSourceRef(ref, sourceDocuments);
            if (resolved === undefined) continue;
            const scopedRef = `${kind}:${ref}`;
            if (!stepScopedSemanticRefs.has(scopedRef)) stepScopedSemanticRefs.set(scopedRef, new Set());
            stepScopedSemanticRefs.get(scopedRef).add(owner);
          }
        }
      }
      // Journey-level actor refs are resolved from the exact P0 actor
      // resolution, while step-level actor refs remain scoped to each source
      // step. This lets the public Journey.actorRef use the same authored
      // representative initiator without broadening the step actor set.
      const journeyActorResolutions = Object.values(sourceDocuments)
        .find((document) => Array.isArray(document?.journeys)
          && document.journeys.some((journey) => Object.hasOwn(journey, "initiatingActorRef")))?.journeys ?? [];
      for (const journey of journeyActorResolutions) {
        if (journey.actorStatus !== "resolved" || typeof journey.initiatingActorRef !== "string") continue;
        const owner = `journey '${journey.journeyRef ?? journey.journeyId ?? journey.id}'`;
        const refs = [journey.initiatingActorRef, ...(journey.collaboratorActorRefs ?? [])];
        for (const ref of refs) {
          if (!actorIds.has(ref)) continue;
          const scopedRef = `actor:${ref}`;
          if (!stepScopedSemanticRefs.has(scopedRef)) stepScopedSemanticRefs.set(scopedRef, new Set());
          stepScopedSemanticRefs.get(scopedRef).add(owner);
        }
      }
      for (const record of operationDocument.operations ?? []) addKind(record);
      for (const name of ["individualOperationContracts", "ownerDefinedOperationContracts", "capabilityOperationContracts"]) {
        for (const record of operationDocument[name]?.records ?? []) addKind(record);
      }
      for (const record of operationDocument.ownerTypedObservationContracts?.records ?? []) {
        if (typeof record.operationRef === "string") operationKinds.set(record.operationRef, "QUERY");
      }
      return {
        resolveReference: (kind, ref, context) => {
          if (kind === "searchable-type" || kind === "domain-object") return searchableTypeIds.has(ref);
          if (kind === "actor") return actorIds.has(ref)
            && isPdp3ReferenceInStepScope({ ref: `actor:${ref}`, owner: context?.owner, ownersByReference: stepScopedSemanticRefs });
          if (kind === "desired-outcome") return outcomeIds.has(ref);
          if (kind === "guard") return transitionGuardIds.has(ref) || sourceGuardIds.has(ref);
          if (kind === "operation") return operationKinds.has(ref);
          if (kind === "object-version") {
            const versionField = resolvePdp3BindingSourceRef(ref, sourceDocuments);
            const directlyBound = ["EXACT_VERSION_REQUEST_OR_RESULT_FIELD_BOUND", "EXACT_VERSION_REQUEST_FIELD_BOUND",
              "EXACT_VERSION_RESULT_FIELD_BOUND",
              "EXACT_TYPED_CONSENT_REVISION_OBSERVATION; LOGICAL_DEFINITION_ONLY; TRANSPORT_NOT_ADMITTED"].includes(versionField?.coverageDisposition);
            const transitiveCaptionJoin = versionField?.coverageDisposition === "ARTIFACT_VERSION_IS_TRANSITIVE_THROUGH_EXACT_CAPTION_VERSION_IDENTITY; COMPARISON_RESULT_HAS_NO_DIRECT_TYPED_SOURCE_VERSION_FIELD; DO_NOT_INFER_SOURCE_VERSION"
              && Array.isArray(versionField.transitiveVersionJoins) && versionField.transitiveVersionJoins.length > 0;
            const deferredVersionApplicability = versionField?.applicabilityContract?.disposition === "NOT_YET_ISSUED_AT_THIS_STEP"
              && versionField.applicabilityContract.runtimeAdmission === "NOT_ADMITTED"
              && Boolean(resolvePdp3BindingSourceRef(versionField.applicabilityContract.sourceContractRef, sourceDocuments))
              && Boolean(resolvePdp3BindingSourceRef(versionField.applicabilityContract.exactDeferredResultRef, sourceDocuments));
            const logicalVersionJoin = versionField?.logicalVersionJoin;
            const logicalTupleDefinition = Array.isArray(logicalVersionJoin?.canonicalTuple)
              && logicalVersionJoin.canonicalTuple.includes("tenantId")
              && logicalVersionJoin.runtimeAdmission === "NOT_ADMITTED"
              && Boolean(resolvePdp3BindingSourceRef(logicalVersionJoin.candidateObservationContractRef, sourceDocuments));
            const explicitUnknownVersion = versionField?.coverageDisposition === "VERSIONED_OBJECT_HAS_NO_SOURCE_BOUND_REQUEST_OR_RESULT_VERSION_FIELD; KEEP_VERSION_OBSERVATION_UNKNOWN"
              && Array.isArray(versionField.fields) && versionField.fields.length === 0
              && Array.isArray(versionField.exactVersionTupleRequirement) && versionField.exactVersionTupleRequirement.length > 0
              && versionField.canonicalVersionIdentityRequirement?.missingOrStaleDisposition === "UNKNOWN"
              && versionField.canonicalVersionIdentityRequirement?.foreignTenantOrMixedVersionDisposition === "UNKNOWN";
            const localSelectionVersion = versionField?.coverageDisposition === "VERSIONED_OBJECT_HAS_NO_SOURCE_BOUND_REQUEST_OR_RESULT_VERSION_FIELD; KEEP_VERSION_OBSERVATION_UNKNOWN"
              && Array.isArray(versionField.fields) && versionField.fields.length > 0
              && versionField.fields.every((field) => field.direction === "LOCAL_SELECTION"
                && field.requiredVersionBinding === "LOCAL_EXACT_ARTIFACT_VERSION_IDENTITY_SELECTION; NO_DOMAIN_DISPATCH"
                && field.boundObjectRefs?.includes(versionField.objectRef)
                && Boolean(resolvePdp3BindingSourceRef(field.requestSchemaRef, sourceDocuments))
                && field.fieldSelector === ".product-experience/pdp-2-design-interface-system/component-value-types.yaml#/$defs/ExactArtifactVersionRef"
                && Boolean(resolvePdp3BindingSourceRef(field.fieldSelector, sourceDocuments)))
              && versionField.objectRef === "media.domain.artifact-version"
              && JSON.stringify(versionField.exactVersionTupleRequirement) === JSON.stringify(["versionId"])
              && JSON.stringify(versionField.canonicalVersionIdentityRequirement?.exactTupleFields) === JSON.stringify(["tenantId", "artifactId", "versionId"])
              && Boolean(versionBindingDocument.records.find((record) => ref.startsWith(`.product-experience/pdp-3-product-experience/step-version-binding-contracts.yaml#records/@id=${record.id}/`)
                && record.localDraftRevisionContractRef?.endsWith("/localRevisionRule")
                && resolvePdp3BindingSourceRef(record.localDraftRevisionContractRef, sourceDocuments)));
            return isPdp3ReferenceInStepScope({ ref, owner: context?.owner, ownersByReference: versionBindingByRef })
              && (directlyBound || transitiveCaptionJoin || deferredVersionApplicability || logicalTupleDefinition
                || explicitUnknownVersion || localSelectionVersion);
          }
          if (kind === "requirement") return requirementIds.has(ref) || resolvePdp3BindingSourceRef(ref, sourceDocuments) !== undefined;
          if (kind === "state" || kind === "authority") return resolvePdp3BindingSourceRef(ref, sourceDocuments) !== undefined
            && isPdp3ReferenceInStepScope({ ref: `${kind}:${ref}`, owner: context?.owner, ownersByReference: stepScopedSemanticRefs });
          return false;
        },
        resolveOperationKind: (ref) => operationKinds.get(ref),
      };
    },
    candidateFieldSources: {
      id: { sourceRef: null, sourcePath: null, mapping: "deterministic candidate artifact identifier" },
      subjectId: { sourceRef: ".product-experience/pdp-3-product-experience/screen-registry.yaml", sourcePath: "productId", mapping: "identity copy" },
      schemaVersion: { sourceRef: "@ghatana/experience-specification public export", sourcePath: "EXPERIENCE_SPECIFICATION_SCHEMA_VERSION", mapping: "public contract constant" },
      contextDimensions: { sourceRef: ".product-experience/pdp-3-product-experience/application-channel-registry.yaml", sourcePath: "channels[].channelRef", mapping: "one typed enum context dimension over the exact selected-lane channel IDs" },
      renderTargets: { sourceRef: ".product-experience/pdp-3-product-experience/application-channel-registry.yaml", sourcePath: "channels", mapping: "direct channel target records; support disposition remains proposal" },
      componentContracts: { sourceRef: ".product-experience/pdp-2-design-interface-system/component-contracts.yaml", sourcePath: "components[].id, purpose, requiredProps, typedDefinition.props[].{name,required}", decisionRef: ".product-experience/decision-log.md#PXD-083", mapping: "direct identity and purpose; derive required prop names only from the exact validated typedDefinition schema for the 28-family Media-owned population, preserve three existing public-source-bound prop inventories; no public implementation, package consumption, or runtime admission is inferred" },
      views: { sourceRef: ".product-experience/pdp-3-product-experience/view-observation-predicates.yaml", sourcePath: "predicates[].{id,viewRef,label,meaning,factKind,factSchemaRef}, joined to view-observation-input-contracts.yaml#factSchemas and screen-registry.yaml#screens,laneViews", mapping: "project exact Media-local observation predicate IDs as UI stateRefs with closed fact-schema refs and display-only invariants; canonical PDP1 lifecycle states remain a separate namespace and are not inferred from local labels" },
      journeys: { sourceRef: ".product-experience/pdp-3-product-experience/step-definition-oracles.yaml", sourcePath: "exact sourceRef joins to journey-contracts/*.yaml#steps; exact operation kinds from pdp-1 operations.yaml; exact object/state/authority/requirement joins from ownerDefinedJourneyOperationBindings.records; exact primary desiredOutcomeRef from journey-outcome-projection-decisions.yaml with full plural P0 outcomeRefs preserved; exact 31 scenarioRef joins from journey-scenario-bindings.yaml", mapping: "project all source-backed JourneyStep binding dispositions, actors/actions/operations, separate supporting QUERY refs, object/state/authority/requirement refs, and reviewed effect/finality/recovery identities; preserve local/no-domain/unresolved cases explicitly; scenarioRef rows are checked against source contract declarations; candidate-only, guards are not executed and admission/currentness/independent acceptance stay separate" },
      interactions: { sourceRef: ".product-experience/pdp-3-product-experience/interaction-registry.yaml", sourcePath: "interactions[].effectRef; action-registry.yaml#actions[].preconditions", mapping: "direct exact action linkage and the referenced action's authored preconditions" },
      states: { sourceRef: ".product-experience/pdp-3-product-experience/view-observation-predicates.yaml", sourcePath: "PDP0 state-model proposals plus predicates[].{id,meaning,factKind,factSchemaRef} joined to view-observation-input-contracts.yaml#factSchemas", mapping: "project domain proposals and exact Media-local view observation identities in separate ID namespaces; local refs are display-only and do not become PDP1 machine states or runtime proof" },
      transitions: { sourceRef: ".product-experience/pdp-1-domain-data/transitions.yaml", sourcePath: "transitionRecords plus state-transition-bindings.yaml#ownerTransitionProjectionCandidates.records", mapping: "project only the exact RECEIVING→VERIFYING successful-finalization edge after joining its exact P1 transition, edge bounds, P1 states, P3 resume action/workflow, and journey step; all other edges remain unprojected without a complete exact action/guard binding" },
      actions: { sourceRef: ".product-experience/pdp-3-product-experience/action-registry.yaml", sourcePath: "actions; ownerDefinedActions", mapping: "direct authored action identity, label, effect prose, and preconditions; user kind is a proposal classification" },
      effects: { sourceRef: ".product-experience/pdp-3-product-experience/public-effect-finality-taxonomy.yaml", sourcePath: "records[].publicEffectCandidate", mapping: "project 144 original actions under bounded PXD-078 plus the exact reconnect action under bounded PXD-077 using enum fields; preserve three historical public IDs; two Shared identity handoffs remain unmapped pending external-owner evidence" },
      finality: { sourceRef: ".product-experience/pdp-3-product-experience/public-effect-finality-taxonomy.yaml", sourcePath: "records[].publicFinalityCandidate", mapping: "project bounded PXD-078 and PXD-077 confirmation and undoability enum dispositions; preserve three historical public IDs; acceptance remains separate" },
      recovery: { sourceRef: ".product-experience/pdp-3-product-experience/recovery-finality-contracts.yaml", sourcePath: "contracts[].definitionSemantics.publicRecovery plus experience-source-bindings.yaml#recoveryCrossReferences", mapping: "exact owner-reviewed public recovery definitions with authored booleans; source applicability and blocked behavior remain in review metadata, not runtime or evidence admission" },
      scenarios: { sourceRef: ".product-experience/pdp-3-product-experience/journey-scenario-bindings.yaml", sourcePath: "31 exact scenarioRef→journeyRef links copied from journey-contract scenarioRefs; experience-source-bindings.yaml#scenarioStartingStateBindings and #scenarioStartingContextBindings.records joined by exact scenarioRef", mapping: "project only exact owner-declared scenario links; exact canonical state starts where source-bound, otherwise typed Media-local synthetic scenario-context state with canonicalStateRefs empty; no name-based association, runtime evidence, or phase acceptance" },
      fixtures: { sourceRef: ".product-experience/pdp-3-product-experience/scenario-fixture-registry.yaml", sourcePath: "fixtures joined to exact scenario source key in libs/media-experience-simulation/src/fixtures.ts", mapping: "all 31 linked fixture descriptors reference an executable synthetic seed and exact initial/expected conditions; local context is not canonical domain state or runtime evidence" },
      search: { sourceRef: ".product-experience/pdp-3-product-experience/search-inspection-contracts.yaml", sourcePath: "search[] and sourceBindings.searches", mapping: "schema-shaped search records with exact PDP-1 type refs; query execution and owner acceptance remain pending" },
      inspections: { sourceRef: ".product-experience/pdp-3-product-experience/search-inspection-contracts.yaml", sourcePath: "inspections[] and sourceBindings.inspections", mapping: "schema-shaped projection-kind records; source review and runtime admission remain pending" },
      createdAt: { sourceRef: null, sourcePath: "candidate generation event", mapping: "projection build timestamp, not a product-authority timestamp" },
      updatedAt: { sourceRef: null, sourcePath: "candidate generation event", mapping: "projection build timestamp, not a product-authority timestamp" },
    },
    fieldMappingBlockers: {
      // PXD-083 resolves the source-to-public requiredProps mapping for the
      // exact 28-family population. Public implementation, Shared composition,
      // renderer behavior, and admission remain separate acceptance gates; do
      // not report those dependencies as a source-mapping blocker.
      componentContracts: [],
      views: [],
      // Experience-step blockers are derived below from candidateModel._mappingReview
      // inside the generation loop. Those builder-local audit variables are not
      // in scope here; leave this static default empty and let the per-projection
      // source audit populate the current blocker record.
      journeys: [],
      interactions: [],
      states: [],
      transitions: [],
      actions: ["Applicability-specific action mappings are derived from exact action roles; explicitly unadmitted external-owner roles remain unadmitted and are not projected as Media effects."],
      effects: ["Applicable action effect mappings must be exact; explicitly unadmitted external-owner roles remain unadmitted and are not projected as Media effects."],
      finality: ["Applicable action finality mappings must be exact; explicitly unadmitted external-owner roles remain unadmitted and are not projected as Media finality."],
      recovery: ["Five recovery narratives and exact action/scenario cross-references are retained in source review metadata; the source does not provide the public automaticRecovery/userActionRequired booleans or all canonical state/finality references."],
      scenarios: [],
      fixtures: [],
    },
    blocker: "The required ExperienceDefinition shape is populated from exact PDP sources wherever direct mappings exist; exact remaining semantic, cross-reference, and acceptance blockers stay listed separately.",
  },
];

const cache = new Map();
const experienceDefinition = definitions.find((definition) => definition.name === "experience-specification");
for (const directory of ["screen-contracts", "journey-contracts"]) {
  const sourceDirectory = `.product-experience/pdp-3-product-experience/${directory}`;
  const entries = await readdir(resolve(root, sourceDirectory), { withFileTypes: true });
  experienceDefinition.sources.push(...entries
    .filter((entry) => entry.isFile() && /\.ya?ml$/u.test(entry.name))
    .map((entry) => `${sourceDirectory}/${entry.name}`)
    .sort());
}

async function loadSource(sourceRef) {
  if (cache.has(sourceRef)) return cache.get(sourceRef);
  const text = await readFile(resolve(root, sourceRef), "utf8");
  const content = sourceRef.endsWith(".yaml") || sourceRef.endsWith(".yml") ? parse(text)
    : sourceRef.endsWith(".json") ? JSON.parse(text) : null;
  const record = Object.freeze({ sourceRef, text, content });
  cache.set(sourceRef, record);
  return record;
}

function scalar(sources, path, key) {
  const value = sources.find((source) => source.sourceRef === path)?.content?.[key];
  return typeof value === "string" ? value : "";
}

function observeSource({ sourceRef, text, content }) {
  const observed = {
    sourceRef,
    sha256: createHash("sha256").update(text).digest("hex"),
    bytes: Buffer.byteLength(text),
    format: content === null ? "markdown" : "yaml",
  };
  if (content && typeof content === "object" && !Array.isArray(content)) {
    observed.schemaVersion = typeof content.schemaVersion === "string" ? content.schemaVersion : null;
    observed.authority = typeof content.authority === "string" ? content.authority : null;
    observed.status = typeof content.status === "string" ? content.status : null;
    observed.topLevelFields = Object.keys(content).sort();
    const ids = [];
    const visit = (value) => {
      if (Array.isArray(value)) return value.forEach(visit);
      if (!value || typeof value !== "object") return;
      if (typeof value.id === "string") ids.push(value.id);
      Object.values(value).forEach(visit);
    };
    visit(content);
    observed.declaredIds = [...new Set(ids)].sort();
  }
  return observed;
}

async function validationFor(definition, candidate, sources) {
  const schema = JSON.parse(await readFile(resolve(root, definition.schemaPath), "utf8"));
  const schemaTarget = resolveTopLevelSchema(schema);
  const projectionFieldInventory = {
    schemaId: schema.$id,
    fields: Object.entries(schemaTarget.properties ?? {}).map(([name]) => ({
      name,
      required: (schemaTarget.required ?? []).includes(name),
    })),
  };
  const Validator = definition.schemaDialect === "2020" ? Ajv2020 : Ajv;
  const ajv = new Validator({ allErrors: true, strict: false });
  addFormats(ajv);
  const validateSchema = ajv.compile(schema);
  const schemaValid = Boolean(validateSchema(candidate));
  const schemaBlockers = schemaValid ? [] : (validateSchema.errors ?? []).map((error) => `${error.instancePath || "/"} ${error.message}`);
  let publicValidatorBlockers = [];
  try {
    const ownerResolvers = definition.ownerResolvers?.(sources);
    definition.validator(candidate, ...(ownerResolvers === undefined ? [] : [ownerResolvers]));
  } catch (error) {
    publicValidatorBlockers = [error instanceof Error ? error.message : String(error)];
  }
  return {
    schemaPackage: definition.schemaPackage,
    schemaContract: relative(root, resolve(root, definition.schemaPath)),
    schemaId: schema.$id,
    projectionFieldInventory,
    schemaValid,
    schemaBlockers,
    publicValidator: definition.validatorBinding,
    publicValidatorPassed: publicValidatorBlockers.length === 0,
    publicValidatorBlockers,
  };
}

function resolveTopLevelSchema(schema) {
  let current = schema;
  const visited = new Set();
  while (typeof current?.$ref === "string") {
    const reference = current.$ref;
    if (!reference.startsWith("#/")) throw new Error(`Projection schema has an unsupported top-level reference: ${reference}`);
    if (visited.has(reference)) throw new Error(`Projection schema has a recursive top-level reference: ${reference}`);
    visited.add(reference);
    current = reference.slice(2).split("/").map((part) => part.replaceAll("~1", "/").replaceAll("~0", "~"))
      .reduce((value, part) => value?.[part], schema);
    if (!current || typeof current !== "object") throw new Error(`Projection schema reference does not resolve: ${reference}`);
  }
  return current;
}

function candidateFieldCoverageDiagnostics(inventory, candidateModel, candidateFieldSources, candidateMappingReview, fieldMappingBlockers) {
  const diagnostics = [];
  const schemaFields = inventory.fields.map(({ name }) => name);
  const schemaFieldSet = new Set(schemaFields);
  const sourceFieldSet = new Set(Object.keys(candidateFieldSources));
  const dispositionFields = candidateMappingReview?.fieldDispositions ?? {};
  const blockers = new Set(Object.entries(fieldMappingBlockers)
    .filter(([, reasons]) => Array.isArray(reasons)
      && reasons.some((reason) => typeof reason === "string" && reason.trim()))
    .map(([field]) => field));
  const emptyCollectionDispositions = candidateMappingReview?.emptyCollectionDispositions ?? {};

  for (const field of schemaFields) {
    const mapping = candidateFieldSources[field];
    if (!mapping || typeof mapping.mapping !== "string" || !mapping.mapping.trim()) {
      diagnostics.push(`${field} has no source-mapping record for its public schema field`);
    }
    const disposition = dispositionFields[field]
      ?? (["createdAt", "updatedAt"].includes(field) ? dispositionFields.timestamps : undefined);
    if (!disposition?.status || !disposition?.source) {
      diagnostics.push(`${field} has no mapping disposition for its public schema field`);
    }
    if (!Object.hasOwn(candidateModel, field)) {
      const inventoryField = inventory.fields.find(({ name }) => name === field);
      const intentionalOmission = inventoryField && !inventoryField.required
        && disposition?.status === "OPTIONAL_AUTHORED_METADATA_OMITTED_INTENTIONALLY"
        && /omitted intentionally/iu.test(mapping?.mapping ?? "");
      if (inventoryField?.required || !intentionalOmission) {
        diagnostics.push(`${field} is omitted from candidateModel without an explicit optional omission disposition`);
      }
    } else if (Array.isArray(candidateModel[field]) && candidateModel[field].length === 0
      && !blockers.has(field)
      && !(emptyCollectionDispositions[field]?.status === "EMPTY_SOURCE_SET_CONFIRMED" && emptyCollectionDispositions[field]?.source)) {
      diagnostics.push(`${field} is an empty candidate collection without a blocker or explicit empty-source disposition`);
    }
  }

  for (const field of Object.keys(candidateModel)) {
    if (!schemaFieldSet.has(field)) diagnostics.push(`${field} is present in candidateModel but absent from the public schema field inventory`);
  }
  for (const field of sourceFieldSet) {
    if (!schemaFieldSet.has(field)) diagnostics.push(`${field} has a candidate field source but is absent from the public schema field inventory`);
  }
  for (const field of Object.keys(dispositionFields)) {
    if (!schemaFieldSet.has(field) && field !== "timestamps") {
      diagnostics.push(`${field} has a mapping disposition but is absent from the public schema field inventory`);
    }
  }
  for (const field of Object.keys(fieldMappingBlockers)) {
    if (!schemaFieldSet.has(field)) diagnostics.push(`${field} has blocker metadata but is absent from the public schema field inventory`);
  }
  for (const field of Object.keys(emptyCollectionDispositions)) {
    if (!schemaFieldSet.has(field)) diagnostics.push(`${field} has an empty-source disposition but is absent from the public schema field inventory`);
  }
  return diagnostics;
}

const outputs = [];
const generationTimestamp = new Date().toISOString();
if (onlyDefinition && !definitions.some((definition) => definition.name === onlyDefinition)) throw new Error(`Unknown --only definition ${onlyDefinition}`);
for (const definition of definitions.filter((entry) => !onlyDefinition || entry.name === onlyDefinition)) {
  const sources = await Promise.all(definition.sources.map(loadSource));
  const candidateModel = await definition.candidate(sources, generationTimestamp);
  if (definition.name === "product-definition") {
    validateProductDefinitionTimestampProvenance(candidateModel, definition.candidateFieldSources,
      Object.fromEntries(sources.map(({ sourceRef, content }) => [sourceRef, content])));
  }
  const fieldMappingBlockersForProjection = { ...definition.fieldMappingBlockers };
  if (definition.name === "product-definition") {
    const byRef = new Map(sources.map(({ sourceRef, content }) => [sourceRef, content]));
    const goals = byRef.get(".product-experience/pdp-0-product-truth/goals-jtbd.yaml") ?? {};
    const intentResolutions = byRef.get(".product-experience/pdp-0-product-truth/intent-resolutions.yaml") ?? {};
    const requirements = byRef.get(".product-experience/pdp-0-product-truth/requirements.yaml") ?? {};
    const resolvedIntentIds = new Set((intentResolutions.intents ?? [])
      .filter((resolution) => resolution.actorStatus === "resolved"
        && typeof resolution.actorRef === "string"
        && ["must", "should", "could", "wont"].includes(resolution.priority))
      .map(({ id }) => id));
    const unresolvedIntentIds = (goals.intents ?? [])
      .filter(({ id }) => !resolvedIntentIds.has(id))
      .map(({ id }) => id);
    const unresolvedRequirementTargets = (requirements.requirements ?? []).flatMap((requirement) =>
      (requirement.traceToIntentIds ?? []).filter((intentId) => !resolvedIntentIds.has(intentId))
        .map((intentId) => ({ requirementId: requirement.id, intentId })));
    if (unresolvedIntentIds.length === 0) delete fieldMappingBlockersForProjection.userIntents;
    else fieldMappingBlockersForProjection.userIntents = [
      `${unresolvedIntentIds.length} of ${(goals.intents ?? []).length} ProductDefinition userIntents lack exact resolved actor/priority records.`,
    ];
    if (unresolvedRequirementTargets.length === 0) delete fieldMappingBlockersForProjection.requirements;
    else fieldMappingBlockersForProjection.requirements = [
      `${unresolvedRequirementTargets.length} requirement trace refs target unresolved or absent ProductDefinition userIntents.`,
    ];
  }
  if (definition.name === "experience-specification") {
    const scenarioFixtureRegistry = sources.find((source) => source.sourceRef === ".product-experience/pdp-3-product-experience/scenario-fixture-registry.yaml")?.content;
    const registeredScenarioCount = scenarioFixtureRegistry?.fixtures?.length ?? 0;
    const projectedScenarioCount = candidateModel.scenarios?.length ?? 0;
    const journeyAudit = candidateModel._mappingReview.journeyBindingAudit;
    if (journeyAudit.projectedStepCount !== journeyAudit.p3OrderedStepCount || journeyAudit.typedStepSemanticsUnresolved > 0) {
      fieldMappingBlockersForProjection.journeys = [journeyAudit.remainingGap];
    } else delete fieldMappingBlockersForProjection.journeys;
    const unresolvedApplicableCommandCount = journeyAudit.transitionProjection.unresolvedApplicableCommandCount;
    const unresolvedSourceDispositionCount = journeyAudit.transitionProjection.unresolvedSourceDispositionCount;
    if (unresolvedApplicableCommandCount > 0 || unresolvedSourceDispositionCount > 0) {
      fieldMappingBlockersForProjection.transitions = [`${unresolvedApplicableCommandCount} applicable journey command step(s) lack an exact PDP-1 transition binding; ${unresolvedSourceDispositionCount} source step(s) still lack a resolved transition applicability disposition.`];
    } else delete fieldMappingBlockersForProjection.transitions;
    const definitionReview = candidateModel._mappingReview.definitionSemantics;
    if (definitionReview.recoveryMappingComplete) delete fieldMappingBlockersForProjection.recovery;
    else fieldMappingBlockersForProjection.recovery = [`${definitionReview.recoverySourceCount - definitionReview.projectedRecoveries} existing recovery records lack reviewed typed definition mappings; no booleans inferred from prose.`];
    if (definitionReview.unmappedApplicableActions.length > 0) {
      fieldMappingBlockersForProjection.actions = [`${definitionReview.unmappedApplicableActions.length} applicable actions lack an exact effect/finality disposition: ${definitionReview.unmappedApplicableActions.join(", ")}.`];
      fieldMappingBlockersForProjection.effects = [`${definitionReview.unmappedApplicableActions.length} applicable actions lack an exact effect mapping; explicitly unadmitted external-owner roles are listed separately.`];
      fieldMappingBlockersForProjection.finality = [`${definitionReview.unmappedApplicableActions.length} applicable actions lack an exact finality mapping; explicitly unadmitted external-owner roles are listed separately.`];
    } else {
      delete fieldMappingBlockersForProjection.actions;
      delete fieldMappingBlockersForProjection.effects;
      delete fieldMappingBlockersForProjection.finality;
    }
    if (projectedScenarioCount !== registeredScenarioCount) {
      fieldMappingBlockersForProjection.scenarios = [
        `Only ${projectedScenarioCount} of ${registeredScenarioCount} registry records have exact canonical or typed local-context start bindings plus source-fixture seeds.`,
      ];
    } else delete fieldMappingBlockersForProjection.scenarios;
  }
  const candidateMappingReview = candidateModel._mappingReview;
  delete candidateModel._mappingReview;
  const { projectionFieldInventory, ...validation } = await validationFor(definition, candidateModel, sources);
  const fieldCoverageDiagnostics = candidateFieldCoverageDiagnostics(
    projectionFieldInventory,
    candidateModel,
    definition.candidateFieldSources,
    candidateMappingReview,
    fieldMappingBlockersForProjection,
  );
  if (fieldCoverageDiagnostics.length > 0) {
    throw new Error(`${definition.name} projection field coverage failed:\n${fieldCoverageDiagnostics.map((entry) => `- ${entry}`).join("\n")}`);
  }
  const fieldMappingBlockers = Object.entries(fieldMappingBlockersForProjection)
    .filter(([, reasons]) => reasons.some((reason) => typeof reason === "string" && reason.trim()))
    .map(([field, reasons]) => ({
    field,
    status: candidateMappingReview?.fieldDispositions?.[field]?.status ?? "BLOCKED_NO_DIRECT_LOSSLESS_MAPPING",
    ...(candidateMappingReview?.fieldDispositions?.[field]?.source ? { sourceDisposition: candidateMappingReview.fieldDispositions[field].source } : {}),
    reasons: reasons.length > 0 ? reasons : (candidateMappingReview?.fieldDispositions?.[field]?.source ? [candidateMappingReview.fieldDispositions[field].source] : []),
    sourceAuthoritiesReviewed: definition.sources,
    }));
  const projection = {
    projectionKind: definition.name,
    projectionStatus: "GENERATED_CANDIDATE_NOT_ACCEPTED_NOT_CURRENT",
    subjectId: candidateModel.subjectId,
    sourceAuthorities: sources.map(observeSource),
    candidateModel,
    ...(candidateMappingReview ? { candidateMappingReview } : {}),
    projectionFieldInventory,
    candidateFieldSources: definition.candidateFieldSources,
    fieldMappingBlockers,
    derivationBoundary: "candidateModel is a structurally conformant partial projection populated from direct source records where mappings exist. Empty collections represent unresolved mappings, never accepted non-applicability. Where a contract requires generated timestamps, they are projection-build metadata rather than canonical product timestamps; optional ProductDefinition timestamps are omitted when source provenance is absent. Source facts remain proposals until owners accept the mappings; this artifact does not claim semantic completeness, phase acceptance, or currentness.",
    knownBlockers: [definition.blocker],
    validation,
    ...(definition.name === "product-definition" ? {
      installedArtifactVerification: "PENDING; candidate validated against sibling public source entrypoint; installed package publication and isolated consumer verification remain open.",
    } : {}),
    acceptance: "NOT_CLAIMED",
    currentness: "NOT_GENERATED; Lifecycle authority required",
  };
  const outputPath = resolve(root, definition.output);
  const current = await readFile(outputPath, "utf8").catch(() => null);
  if (current !== null) preserveGeneratedProjectionTimestamps(current, projection);
  const bytes = `${JSON.stringify(projection, null, 2)}\n`;
  if (checkOnly) {
    const current = await readFile(outputPath, "utf8").catch(() => null);
    if (current !== bytes) throw new Error(`${definition.output} is stale; run node scripts/generate-media-phase-projections.mjs`);
  } else {
    await (await import("node:fs/promises")).mkdir(dirname(outputPath), { recursive: true });
    await writeFile(outputPath, bytes);
  }
  outputs.push({ name: definition.name, output: definition.output, validation });
}

for (const output of outputs) {
  console.log(`${output.name}: ${output.output}`);
  console.log(`  schema: ${output.validation.schemaValid ? "VALID" : `BLOCKED (${output.validation.schemaBlockers.length} structural errors)`}`);
  console.log(`  public validator: ${output.validation.publicValidatorPassed ? "PASS" : `BLOCKED: ${output.validation.publicValidatorBlockers.join(" | ")}`}`);
}
const blocked = outputs.some(({ validation }) => !validation.schemaValid || !validation.publicValidatorPassed);
if (strict && blocked) process.exitCode = 1;
