import test from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";

const root = resolve(new URL("..", import.meta.url).pathname);
const require = createRequire(resolve(root, "../ghatana-tools/package.json"));
const { parse } = require("yaml");
const read = (path) => readFileSync(resolve(root, path), "utf8");
const readYaml = (path) => parse(read(path));

function normalizedChannelRefs(capability, aliases) {
  return [...new Set((capability.supportedChannels ?? []).map((alias) => {
    assert.ok(aliases[alias], `${capability.id} channel alias ${alias} has a canonical mapping`);
    return aliases[alias];
  }))].sort();
}

function resolveOwnerWebContext(capabilityId, familyRef, mappingByFamily) {
  const familyConsumer = mappingByFamily.get(familyRef);
  assert.ok(familyConsumer, `${familyRef} has a current Web applicability partition`);
  if (familyConsumer.webApplicableCapabilityRefs.includes(capabilityId)) {
    return { applicable: true, disposition: "SOURCE_DECLARED_DEFINITION_APPLICABLE", viewRefs: familyConsumer.viewRefs };
  }
  assert.ok(familyConsumer.webNonApplicableCapabilityRefs.includes(capabilityId),
    `${capabilityId} is explicitly classified in its family's Web applicability partition`);
  return { applicable: false, disposition: "OWNER_SELECTED_NOT_APPLICABLE_TO_THIS_LEAF", viewRefs: [] };
}

test("the native P0 feature review source defines all 15 review dimensions", () => {
  const channels = readYaml(".product-experience/pdp-0-product-truth/applications-channels.yaml");
  const review = channels.ownerFeatureReviewApplicability;
  const dimensions = review.dimensions;
  const expectedDimensionIds = [
    "ingestion-source-preservation", "time-synchronization", "audio-workflows",
    "speech-workflows", "video-image", "animation-spatial", "generative-media",
    "quality-scientific-truth", "rights-safety-audit", "review-collaboration",
    "asynchronous-jobs-streaming", "offline-reconnect", "api-sdk-cli-events-tools",
    "accessibility-internationalization", "security-operations",
  ].map((id) => `media.feature-review-dimension.${id}`);
  assert.equal(review.id, "media.feature-review-applicability.v1");
  assert.equal(review.coverageDimensions, 15, "the canonical source declares 15 feature review dimensions");
  assert.deepEqual(dimensions.map(({ id }) => id), expectedDimensionIds,
    "all expected review dimensions are present once in canonical order");
  assert.equal(new Set(dimensions.map(({ id }) => id)).size, dimensions.length,
    "review dimension identities are unique");

  const p0Requirements = readYaml(".product-experience/pdp-0-product-truth/requirements.yaml").requirements;
  const p0Capabilities = readYaml(".product-experience/pdp-0-product-truth/capabilities.yaml").capabilities;
  const requirementIds = new Set(p0Requirements.map(({ id }) => id));
  const capabilityIds = new Set(p0Capabilities.map(({ id }) => id));
  const allBoundRequirements = new Set();
  for (const dimension of dimensions) {
    assert.equal(dimension.scopeStatus, "OWNER_DEFINED_APPLICABILITY_ONLY");
    assert.ok(dimension.scopeRationale?.trim(), `${dimension.id} explains its review scope`);
    assert.ok(dimension.dimensionEvidenceRefs.length > 0, `${dimension.id} has source evidence`);
    assert.equal(dimension.reviewClauseContracts.length, 3, `${dimension.id} has three exact review criteria`);
    assert.deepEqual(dimension.reviewClauseRefs,
      dimension.reviewClauseContracts.map(({ id }) => id), `${dimension.id} exposes its clause identities`);
    for (const clause of dimension.reviewClauseContracts) {
      assert.ok(clause.criterion?.trim(), `${clause.id} states the semantic review criterion`);
      assert.ok(clause.reviewRule?.trim(), `${clause.id} defines how to apply the criterion`);
      assert.ok(clause.sourceRefs.length > 0, `${clause.id} cites source evidence`);
    }
    for (const binding of dimension.applicableRequirementBindings) {
      assert.ok(requirementIds.has(binding.requirementRef), `${dimension.id} binds a current requirement`);
      allBoundRequirements.add(binding.requirementRef);
      assert.ok(binding.capabilityRefs.length > 0, `${binding.id} identifies exact capability leaves`);
      for (const capabilityId of binding.capabilityRefs) {
        assert.ok(capabilityIds.has(capabilityId), `${binding.id} resolves ${capabilityId} to a current P0 leaf`);
      }
    }
    for (const sourceRef of dimension.sourceRefs) {
      const path = sourceRef.split("#", 1)[0];
      assert.ok(existsSync(resolve(root, path)), `${dimension.id} source ${sourceRef} resolves`);
    }
  }
  assert.equal(allBoundRequirements.size, p0Requirements.length,
    "the review dimension bindings cover the complete P0 requirement denominator");

  const coverage = readYaml(".product-experience/vision-requirements-coverage.yaml");
  const capabilities = readYaml(".product-experience/pdp-0-product-truth/capabilities.yaml");
  const requirements = readYaml(".product-experience/pdp-0-product-truth/requirements.yaml");
  const journeys = readYaml(".product-experience/pdp-0-product-truth/journey-catalog.yaml");
  const capabilityReview = readYaml(".product-experience/pdp-0-product-truth/capability-leaf-review.yaml");
  const campaignExtensions = readYaml(".product-experience/pdp-0-product-truth/campaign-extensions.yaml");
  const canonicalCapabilityIds = new Set(capabilityReview.ownerCapabilityLeafAdjudication.records.map(({ capabilityRef }) => capabilityRef));
  const extensionIds = new Set(campaignExtensions.currentDefinitionPopulation.records.map(({ capabilityId }) => capabilityId));
  const sourceSuccessorIds = new Set(campaignExtensions.currentDefinitionPopulation.pdp0SourceSuccessors.records.map(({ capabilityId }) => capabilityId));
  assert.equal(coverage.coverageChecks.capabilities.expected, canonicalCapabilityIds.size);
  assert.equal(coverage.coverageChecks.requirements.expected, requirements.requirements.length);
  assert.equal(coverage.coverageChecks.journeys.expected, journeys.journeys.length);
  assert.equal(canonicalCapabilityIds.size, 462, "the canonical coverage denominator remains the owner-adjudicated leaf population");
  assert.equal(extensionIds.size, 7, "seven coordinator proposals remain separately pending owner review");
  assert.equal(capabilities.capabilities.length, 470, "the current catalog includes seven PXD-207 extensions and one PXD-283 successor");
  assert.equal(campaignExtensions.currentDefinitionPopulation.currentCapabilityDefinitions, 469, "PXD-226 retains its frozen seven-extension population");
  assert.equal(campaignExtensions.currentDefinitionPopulation.pdp0SourceSuccessors.aggregateCapabilityDefinitionCount, 470);
  assert.deepEqual([...sourceSuccessorIds], ["media.job.reconcile-outcome"]);
  assert.ok([...extensionIds].every((id) => !canonicalCapabilityIds.has(id)), "proposals do not alter the canonical owner-adjudicated population");
  assert.ok([...sourceSuccessorIds].every((id) => !canonicalCapabilityIds.has(id) && !extensionIds.has(id)),
    "PXD-283 is disjoint from the historical and PXD-207 populations");
  const representedIds = new Set([...canonicalCapabilityIds, ...extensionIds, ...sourceSuccessorIds]);
  assert.deepEqual([...representedIds].sort(), capabilities.capabilities.map(({ id }) => id).sort(),
    "historical, PXD-207, and PXD-283 identities exactly partition the current catalog");
  assert.equal(requirements.requirements.length, 38);
  assert.equal(journeys.journeys.length, 30);
  const currentApplicability = journeys.capabilityApplicabilityDecision;
  assert.equal(currentApplicability.status, "OWNER_DEFINED_CURRENT_COMPLETE_DEFINITION_ONLY; independent acceptance, implementation, qualification, and runtime admission remain separate");
  assert.equal(Object.values(currentApplicability.dispositions).reduce((sum, count) => sum + count, 0), 462);
  assert.equal(currentApplicability.dispositions.MACHINE_CAPABILITY_WITH_EXPLICIT_CHANNEL_APPLICABILITY, 383);
  assert.equal(currentApplicability.historicalOperationEvidenceAudit.gatingForPdp0, false);
  assert.equal(currentApplicability.historicalOperationEvidenceAudit.dispositions.UNRESOLVED, 383);
  assert.match(journeys.dependencies["p0-003"], /resolved/u);
  assert.match(journeys.dependencies["p0-008"], /downstream-and-non-gating/u);
});

test("every active P0 capability adjudication has an exact channel disposition, with unsupported admission left explicit", () => {
  const capabilitySource = readYaml(".product-experience/pdp-0-product-truth/capabilities.yaml");
  const capabilities = capabilitySource.capabilities;
  const requirements = readYaml(".product-experience/pdp-0-product-truth/requirements.yaml").requirements;
  const channels = readYaml(".product-experience/pdp-0-product-truth/applications-channels.yaml");
  const review = readYaml(".product-experience/pdp-0-product-truth/capability-leaf-review.yaml");
  const campaignExtensions = readYaml(".product-experience/pdp-0-product-truth/campaign-extensions.yaml");
  const extensionIds = new Set(campaignExtensions.currentDefinitionPopulation.records.map(({ capabilityId }) => capabilityId));
  const sourceSuccessorIds = new Set(campaignExtensions.currentDefinitionPopulation.pdp0SourceSuccessors.records.map(({ capabilityId }) => capabilityId));
  const canonicalCapabilityIds = new Set(review.ownerCapabilityLeafAdjudication.records.map(({ capabilityRef }) => capabilityRef));
  const canonicalCapabilities = capabilities.filter(({ id }) => canonicalCapabilityIds.has(id));
  const channelIds = new Set(channels.channels.map(({ id }) => id));
  const aliases = channels.capabilityChannelAliases.mapping;
  const capabilityById = new Map(capabilities.map((capability) => [capability.id, capability]));
  const familyByCapability = new Map();
  for (const family of capabilitySource.families) {
    for (const capabilityId of family.capabilityIds) {
      assert.ok(!familyByCapability.has(capabilityId), `${capabilityId} belongs to one exact capability family`);
      familyByCapability.set(capabilityId, family.id);
    }
  }
  assert.equal(familyByCapability.size, capabilities.length, "all 470 current definitions join exactly one family");
  assert.equal(canonicalCapabilities.length, 462, "exact owner applicability remains bounded to 462 canonical leaves");
  assert.deepEqual([...extensionIds].filter((id) => canonicalCapabilityIds.has(id)), [], "proposal leaves remain outside owner adjudication");
  assert.deepEqual([...sourceSuccessorIds], ["media.job.reconcile-outcome"]);
  assert.deepEqual([...sourceSuccessorIds].filter((id) => canonicalCapabilityIds.has(id) || extensionIds.has(id)), [],
    "PXD-283 remains disjoint from historical and PXD-207 identities");
  const web = channels.channels.find(({ id }) => id === "media.channel.web");
  const webContract = web.ownerDefinitionApplicability;
  assert.equal(webContract.status, "OWNER_DEFINED_LEAF_WEB_JOURNEY_CONTEXT; DEFINITION_ONLY");
  assert.equal(webContract.capabilityLeafCount, 462);
  assert.equal(webContract.webApplicableLeafCount, 77);
  assert.equal(webContract.webNonApplicableLeafCount, 385);
  assert.equal(webContract.phase0Admission, "pending");
  assert.equal(webContract.executionAdmission, "NOT_ADMITTED");
  assert.equal(webContract.exactScreenAndJourneyBinding, "deferred-to-PDP-3");
  assert.equal(webContract.leafIntentRule, "OWNER_LINKED_JOURNEY_PROPOSES_WEB");
  assert.equal(webContract.nonApplicabilityRule, "NO_OWNER_LINKED_WEB_JOURNEY");
  assert.equal(webContract.leafJourneyBindingSourceRef,
    ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml#ownerCapabilityLeafAdjudication/records/@capabilityRef=<capabilityIntentId>/journeyRefs");
  assert.equal(webContract.journeyChannelAndViewSourceRef,
    ".product-experience/pdp-0-product-truth/journey-catalog.yaml#journeys/@id=<journeyId>");
  assert.equal(webContract.authorityBoundary.decisionStatus, "CURRENT_P0_OWNER_APPLICABILITY_OVERLAY");
  assert.equal(webContract.authorityBoundary.sourceProposalRole,
    "INHERITED_CHANNEL_LABEL_ONLY; NON_GATING_FOR_CURRENT_WEB_APPLICABILITY");
  const webViewIds = new Set(web.viewReferences);
  const familyConsumers = webContract.familyConsumers;
  const mappingByFamily = new Map(familyConsumers.map((entry) => [entry.familyRef, entry]));
  assert.equal(mappingByFamily.size, familyConsumers.length, "Web family consumer map has no duplicate family rows");
  const capabilityFamilies = new Set(familyByCapability.values());
  assert.equal(mappingByFamily.size, capabilityFamilies.size, "every capability family has one Web context decision");
  const leafReviewById = new Map(review.ownerCapabilityLeafAdjudication.records.map((row) => [row.capabilityRef, row]));
  const journeyCatalog = readYaml(".product-experience/pdp-0-product-truth/journey-catalog.yaml");
  const journeyById = new Map(journeyCatalog.journeys.map((journey) => [journey.id, journey]));
  const webApplicableIds = new Set();
  const webNonApplicableIds = new Set();
  for (const familyRef of capabilityFamilies) {
    const entry = mappingByFamily.get(familyRef);
    assert.ok(entry, `${familyRef} has an explicit Web consumer context or reasoned exclusion`);
    const family = capabilitySource.families.find(({ id }) => id === familyRef);
    assert.deepEqual([...entry.webApplicableCapabilityRefs, ...entry.webNonApplicableCapabilityRefs].sort(),
      family.capabilityIds.filter((id) => canonicalCapabilityIds.has(id)).sort(), `${familyRef} partitions every canonical owner-adjudicated leaf once`);
    assert.equal(new Set(entry.webApplicableCapabilityRefs).size, entry.webApplicableCapabilityRefs.length,
      `${familyRef} has no duplicate Web-applicable leaves`);
    assert.equal(new Set(entry.webNonApplicableCapabilityRefs).size, entry.webNonApplicableCapabilityRefs.length,
      `${familyRef} has no duplicate Web-non-applicable leaves`);
    assert.equal(entry.definitionApplicabilityState, "OWNER_DEFINED_DEFINITION_ONLY");
    assert.equal(entry.phase0Admission, "pending");
    assert.equal(entry.executionAdmission, "NOT_ADMITTED");
    const expectedJourneyRefs = new Set();
    const expectedViewRefs = new Set();
    for (const capabilityId of entry.webApplicableCapabilityRefs) {
      const leaf = leafReviewById.get(capabilityId);
      for (const id of leaf.journeyRefs ?? []) {
        const journey = journeyById.get(id);
        if (!journey?.proposedChannels?.includes("media.channel.web")) continue;
        expectedJourneyRefs.add(id);
        for (const viewRef of journey.viewRefs ?? []) expectedViewRefs.add(viewRef);
      }
    }
    assert.deepEqual([...entry.journeyRefs].sort(), [...expectedJourneyRefs].sort(),
      `${familyRef} lists exactly the owner-linked Web journeys for its applicable leaves`);
    assert.deepEqual([...entry.viewRefs].sort(), [...expectedViewRefs].sort(),
      `${familyRef} lists only views cited by those exact Web journeys`);
    for (const capabilityId of entry.webApplicableCapabilityRefs) {
      assert.ok(!webApplicableIds.has(capabilityId), `${capabilityId} occurs in one family Web-applicable partition`);
      webApplicableIds.add(capabilityId);
      const leaf = leafReviewById.get(capabilityId);
      assert.ok(leaf, `${capabilityId} resolves to an owner leaf adjudication`);
      const webJourneyRefs = (leaf.journeyRefs ?? []).filter((id) => journeyById.get(id)?.proposedChannels?.includes("media.channel.web"));
      assert.ok(webJourneyRefs.length > 0, `${capabilityId} has an owner-linked Web-proposed journey`);
      assert.ok(webJourneyRefs.every((id) => entry.journeyRefs.includes(id)), `${capabilityId} journey evidence is included in ${familyRef}`);
      for (const id of webJourneyRefs) for (const viewRef of journeyById.get(id).viewRefs ?? []) {
        assert.ok(entry.viewRefs.includes(viewRef), `${familyRef} includes the proposed view ${viewRef} from ${id}`);
      }
    }
    for (const capabilityId of entry.webNonApplicableCapabilityRefs) {
      assert.ok(!webNonApplicableIds.has(capabilityId), `${capabilityId} occurs in one family Web-non-applicable partition`);
      webNonApplicableIds.add(capabilityId);
      assert.equal(entry.nonApplicabilityRuleRef, "NO_OWNER_LINKED_WEB_JOURNEY");
      assert.ok(entry.nonApplicabilityRationale.includes("inherited supportedChannels proposal label"),
        `${capabilityId} has a reason that rejects proposal-label and convenient-view inference`);
      const leaf = leafReviewById.get(capabilityId);
      const webJourneyRefs = (leaf?.journeyRefs ?? []).filter((id) => journeyById.get(id)?.proposedChannels?.includes("media.channel.web"));
      assert.deepEqual(webJourneyRefs, [], `${capabilityId} has no owner-linked Web journey; generic views cannot promote it`);
    }
  }
  assert.equal(webApplicableIds.size, 77, "only the 77 exact leaves with owner-linked Web journeys are applicable");
  assert.equal(webNonApplicableIds.size, 385, "all remaining leaves have explicit current Web non-applicability");
  assert.equal(webApplicableIds.size + webNonApplicableIds.size, canonicalCapabilities.length, "all 462 owner-adjudicated leaves are partitioned");
  for (const entry of familyConsumers) {
    if (entry.webApplicableCapabilityRefs.length === 0) {
      assert.deepEqual(entry.viewRefs, [], `${entry.familyRef} has no source-supported Web consumer view`);
      assert.equal(entry.nonApplicabilityRuleRef, "NO_OWNER_LINKED_WEB_JOURNEY");
      assert.ok(entry.nonApplicabilityRationale.includes("inherited supportedChannels proposal label"));
    }
    if (entry.webApplicableCapabilityRefs.length > 0) {
      assert.ok(entry.viewRefs.length > 0, `${entry.familyRef} has cited proposed Web views`);
      assert.ok(entry.consumerRationale.includes("owner-linked journeys that propose media.channel.web"),
        `${entry.familyRef} distinguishes product journey intent from convenient view affordances`);
    }
    for (const viewRef of entry.viewRefs) assert.ok(webViewIds.has(viewRef), `${entry.familyRef} view ${viewRef} is in the Web view registry`);
  }
  const requirementRefs = new Map();
  for (const requirement of requirements) {
    for (const capabilityId of requirement.capabilityIds ?? []) {
      assert.ok(capabilityById.has(capabilityId), `${requirement.id} references an existing feature leaf`);
      assert.ok(!requirementRefs.has(capabilityId), `${capabilityId} has one requirement scope`);
      requirementRefs.set(capabilityId, requirement.id);
    }
  }
  assert.equal(requirementRefs.size, capabilities.length, "no feature leaf is hidden outside the requirement denominator");
  const activeRows = review.ownerCapabilityLeafAdjudication.records;
  assert.equal(activeRows.length, canonicalCapabilities.length, "every canonical feature leaf has an active owner adjudication");
  const reviewById = new Map(activeRows.map((leaf) => [leaf.capabilityRef, leaf]));
  assert.equal(reviewById.size, canonicalCapabilities.length, "active P0 adjudications contain no duplicate or omitted canonical feature leaves");
  const channelMatrixIds = activeRows[0].channelApplicability.map(({ channelRef }) => channelRef).sort();
  assert.equal(channelMatrixIds.length, 11, "the P0 applicability matrix retains all 11 channel identities");

  for (const capability of canonicalCapabilities) {
    const row = reviewById.get(capability.id);
    assert.ok(row, `${capability.id} has a visible scope/channel review row`);
    assert.ok(row, `${capability.id} has an active owner adjudication`);
    assert.equal(row.requirementRefs.includes(requirementRefs.get(capability.id)), true,
      `${capability.id} is linked to its canonical requirement`);
    const expectedSourceChannels = new Set(normalizedChannelRefs(capability, aliases));
    const channelRows = new Map(row.channelApplicability.map((item) => [item.channelRef, item]));
    const dispositions = new Map([...channelRows].map(([channelRef, item]) => [channelRef, item.disposition]));
    assert.equal(dispositions.size, channelMatrixIds.length, `${capability.id} has one disposition for every channel`);
    for (const channelId of channelMatrixIds) assert.ok(dispositions.has(channelId), `${capability.id} disposition covers ${channelId}`);
    for (const [channelId, item] of channelRows) {
      assert.ok(item.ruleRef?.trim(), `${capability.id} ${channelId} has an explicit applicability rule or exclusion reason`);
      assert.equal(item.phase0Admission, "pending", `${capability.id} ${channelId} applicability does not admit the channel`);
      assert.equal(item.executionAdmission, "NOT_ADMITTED", `${capability.id} ${channelId} does not claim execution support`);
    }
    for (const channelId of expectedSourceChannels) {
      if (channelId === "media.channel.web") continue;
      assert.equal(dispositions.get(channelId), "SOURCE_DECLARED_DEFINITION_APPLICABLE",
        `${capability.id} preserves its exact source-declared channel ${channelId}`);
    }
    const familyRef = familyByCapability.get(capability.id);
    const ownerWeb = resolveOwnerWebContext(capability.id, familyRef, mappingByFamily);
    const webDecision = channelRows.get("media.channel.web");
    assert.equal(ownerWeb.applicable, webApplicableIds.has(capability.id),
      `${capability.id} Web applicability agrees with exact owner-linked journey evidence`);
    assert.equal(webDecision.disposition, "SOURCE_DECLARED_DEFINITION_APPLICABLE",
      `${capability.id} raw leaf row retains only its inherited proposal label`);
    assert.equal(webDecision.ruleRef, "EXACT_SOURCE_CHANNEL_LABEL",
      `${capability.id} source-label row is superseded by the exact current owner overlay for Web`);
    assert.equal(webDecision.phase0Admission, "pending");
    assert.equal(webDecision.executionAdmission, "NOT_ADMITTED");
    // A product definition may be machine-only. Only a channel explicitly
    // declared for this leaf is applicable; absence of `web` is a valid scope.
    for (const alias of ["web", "cli", "api", "embedded", "http-api", "grpc-api", "sdk", "product-integration"]) {
      const channelId = aliases[alias];
      if (expectedSourceChannels.has(channelId)) continue;
      const item = channelRows.get(channelId);
      assert.ok(item, `${capability.id} has a decision for undeclared ${alias}`);
      if (["http-api", "grpc-api", "sdk"].includes(alias) && expectedSourceChannels.has(aliases.api)) {
        assert.equal(item.disposition, "PROTOCOL_NEUTRAL_API_APPLICABLE_CONCRETE_BINDING_REQUIRED",
          `${capability.id} protocol-neutral API intent requires an exact ${alias} binding`);
        assert.equal(item.ruleRef, "API_ALIAS_DOES_NOT_ASSERT_HTTP_GRPC_OR_SDK_EQUIVALENCE");
      } else {
        assert.equal(item.disposition, "OWNER_SELECTED_NOT_APPLICABLE_TO_THIS_LEAF",
          `${capability.id} ${alias} is explicitly out of scope when not declared`);
      }
    }
    const legacy = channelRows.get("media.channel.legacy-desktop");
    assert.equal(legacy.disposition, "EXCLUDED_FROM_ACTIVE_PRODUCT_SCOPE");
    assert.equal(legacy.ruleRef, "ARCHIVED_DESKTOP_SOURCE_ONLY");
    const events = channelRows.get("media.channel.event");
    assert.equal(events.disposition, "NOT_A_CAPABILITY_INVOCATION_CHANNEL");
    assert.equal(events.ruleRef, "EVENTS_ARE_VERSIONED_NOTIFICATIONS_NOT_COMMAND_TRANSPORT");
    const agent = channelRows.get("media.channel.agent");
    assert.ok(["OUTSIDE_SELECTED_ACTOR_SCOPE", "DEFINITION_APPLICABLE_REQUIRES_EXACT_AGENT_BINDING"].includes(agent.disposition),
      `${capability.id} agent access is excluded or requires an exact binding`);
    if (agent.disposition === "DEFINITION_APPLICABLE_REQUIRES_EXACT_AGENT_BINDING") {
      assert.equal(agent.ruleRef, "AGENT_ROLE_OR_EXPLICIT_PRODUCT_INTEGRATION");
    }
    assert.equal(row.definitionState, "OWNER_DEFINED_DEFINITION_ONLY", `${capability.id} remains definition-only`);
    assert.equal(row.runtimeAvailability, "UNKNOWN", `${capability.id} does not infer runtime availability`);
  }

  assert.equal(channels.channels.length, 9, "all authored channel identities remain in the denominator");
  assert.equal(channels.channels.filter(({ phase0Admission }) => phase0Admission === "not-admitted").length, 1,
    "only the source-marked archived desktop channel is excluded");
  assert.ok(channels.channels.filter(({ phase0Admission }) => phase0Admission !== "not-admitted")
    .every(({ phase0Admission, runtimeAvailability }) => /pending/u.test(phase0Admission) && runtimeAvailability !== "AVAILABLE"),
  "pending channel proposals never become runtime support claims");
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.deepEqual(review.denominatorReconciliation.leavesWithUnresolvedApplicability, 383,
    "the old leaf review keeps its historical operation-evidence denominator");
  assert.equal(review.authorityBoundary.historicalReviewEvidenceOnly.gating, false,
    "the historical 383 unresolved operation-evidence rows do not gate current P0 applicability");

  const apiCliOnlyBase = capabilities.find(({ id }) => webNonApplicableIds.has(id));
  const apiCliOnly = { ...apiCliOnlyBase, supportedChannels: ["api", "cli"] };
  const apiCliFamily = familyByCapability.get(apiCliOnly.id);
  const apiCliDecision = resolveOwnerWebContext(apiCliOnly.id, apiCliFamily, mappingByFamily);
  assert.equal(apiCliDecision.applicable, false,
    "an API/CLI-only leaf remains Web-non-applicable even when its family has other Web-consumer leaves");
  assert.equal(apiCliDecision.disposition, "OWNER_SELECTED_NOT_APPLICABLE_TO_THIS_LEAF");
  assert.deepEqual(apiCliDecision.viewRefs, []);
});
