#!/usr/bin/env node
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { OBLIGATION_BASE, obligationShardPaths } from './lib/media-product-definition-obligations.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const check = process.argv.includes('--check');
// The registry bytes first consumed at Lifecycle ad29929c4ef868b747304b0ada7621cbe984a12e (unchanged through 9e685279c).
const extensionRegistrySha256 = '9875d2ba9cc3d5d16b7cccf3241cc335da511ed4eab5c9a06596e9b127301d95';
const lifecycleRoot = path.resolve(process.env.MEDIA_LIFECYCLE_CONTRACT_ROOT ?? path.resolve(root, '../ghatana-lifecycle'));
const extensionRegistryPath = 'config/closure/extensions/registry.json';
const extensionRegistryText = readFileSync(path.join(lifecycleRoot, extensionRegistryPath), 'utf8');
const extensionRegistry = JSON.parse(extensionRegistryText);
assert.equal(createHash('sha256').update(extensionRegistryText).digest('hex'), extensionRegistrySha256,
  'Lifecycle extension registry must match the pinned registry content');
const read = (relative) => readFileSync(path.join(root, relative), 'utf8');
const json = (relative) => JSON.parse(read(relative));
const sourceRef = (ref, kind = 'file') => ({ schemaVersion: 'closure-source-ref', kind, ref });
const programId = 'media.build.engineering.v1';
const topologyPath = '.product-experience/surfaces/media-physical-topology.v1.json';
const registerPath = 'docs/development/remaining-work.json';
const consumerPath = 'config/closure/consumer.json';
const topology = json(topologyPath);
const register = json(registerPath);
const consumer = json(consumerPath);
const outputs = new Map();
const emit = (relative, value) => outputs.set(relative, typeof value === 'string' ? value : `${JSON.stringify(value, null, 2)}\n`);
const phases = [
  ['baseline', []],
  ['authority-model', ['baseline']],
  ['development-complete', ['authority-model']],
  ['development-verified', ['development-complete']],
  ['integration-ready', ['development-verified']],
  ['system-verified', ['integration-ready']],
  ['production-qualified', ['system-verified']],
  ['release-ready', ['production-qualified']],
];
const phaseIds = phases.map(([id]) => id);
const emptyPhases = () => Object.fromEntries(phaseIds.map((id) => [id, {}]));

assert.equal(register.tasks.length, 103);
assert.equal(register.surfaces.length, 56);
assert.equal(register.journeys.length, 30);
// Task states change as feature work lands; the identity and vocabulary of the original register do not.
const knownTaskStates = new Set(['VERIFIED', 'OPEN', 'OPTIONAL_DEFERRED_NO_CORE_BLOCKER']);
for (const task of register.tasks) assert.ok(knownTaskStates.has(task.state), `${task.id} has unknown state ${task.state}`);
assert.equal(topology.manifestCandidates.length, 39);
assert.equal(topology.compositions.length, 7);
assert.equal(topology.consumerCrosswalk.length, 21);

const physical = topology.manifestCandidates.filter((entry) => entry.disposition === 'PHYSICAL');
const compositions = topology.compositions;
const logical = topology.consumerCrosswalk.filter((entry) => entry.bindingState !== 'ARCHIVED');
assert.equal(physical.length, 13);
assert.equal(compositions.length, 7);
assert.equal(logical.length, 20);
const registerSurfaces = new Map(register.surfaces.map((surface) => [surface.id, surface]));
const tasksBySurface = new Map(register.surfaces.map((surface) => [surface.id, surface.work ?? []]));
const activeIds = new Set([...physical, ...compositions, ...logical].map((entry) => entry.surfaceId));
for (const id of activeIds) assert.ok(registerSurfaces.has(id), `Missing original register surface ${id}`);
for (const surface of register.surfaces) for (const taskId of surface.work ?? []) {
  assert.ok(register.tasks.some((task) => task.id === taskId), `${surface.id} references unknown task ${taskId}`);
}

const selectedCases = [
  {
    surfaceId: 'media.physical.modules-speech-tts-service',
    slug: 'tts-control-validation',
    stableTestId: 'com.ghatana.tts.service.PersistentTtsServiceControlValidationTest',
    statement: 'TTS rejects malformed, non-finite, out-of-range and unqualified effects before provider or persistent work.',
    assertion: 'Request validation refuses invalid controls and supported NOT_ADMITTED requests perform no library or file effects.',
    caseType: ['negative', 'authorization'],
    framework: 'Gradle JUnit',
    file: 'modules/speech/tts-service/src/test/java/com/ghatana/tts/service/PersistentTtsServiceControlValidationTest.java',
    selector: "./gradlew --offline --no-daemon --no-parallel --max-workers=1 -Pghatana.media.dependencyProfile=DEV_ARTIFACT_ONLY -Pghatana.media.devMavenRepository=\"$MEDIA_DEV_MAVEN_REPOSITORY\" :services:media:modules:speech:tts-service:test --tests 'com.ghatana.tts.service.PersistentTtsServiceControlValidationTest'",
    executionGroupId: 'media-java-tts-isolated',
  },
  {
    surfaceId: 'media.physical.libs-audio-video-client',
    slug: 'sdk-canonical-operations',
    stableTestId: 'libs/audio-video-client/src/operations.test.ts',
    statement: 'The TypeScript SDK preserves canonical operation routes, idempotency and the 2 GiB upload boundary.',
    assertion: 'Canonical synthesis/transcription mappings, conflict handling and exact upload-limit positive/negative cases remain source-compatible.',
    caseType: ['contract', 'positive', 'negative'],
    framework: 'Vitest',
    file: 'libs/audio-video-client/src/operations.test.ts',
    selector: 'pnpm --filter @audio-video/client exec vitest run src/operations.test.ts',
    executionGroupId: 'media-typescript-sdk-isolated',
  },
  {
    surfaceId: 'media.physical.libs-audio-video-types',
    slug: 'types-domain-parity',
    stableTestId: 'libs/audio-video-types/src/domain-parity.test.ts',
    statement: 'Canonical TypeScript domain contracts preserve route, protocol and invalid-value behavior.',
    assertion: 'The existing domain-parity and protocol projections accept valid vectors and reject incompatible values.',
    caseType: ['contract', 'positive', 'negative'],
    framework: 'Vitest',
    file: 'libs/audio-video-types/src/domain-parity.test.ts',
    selector: 'pnpm --filter @audio-video/types exec vitest run src/domain-parity.test.ts && pnpm --filter @audio-video/types test:projection-parity',
    executionGroupId: 'media-typescript-types-isolated',
  },
  {
    surfaceId: 'media.physical.libs-audio-video-ui',
    slug: 'voice-synthesis-panel',
    stableTestId: 'libs/audio-video-ui/src/screens/VoiceSynthesisPanel.test.ts',
    statement: 'The voice-synthesis UI preserves its source-defined authorization and interaction boundary independently of Explorer fixtures.',
    assertion: 'The existing production UI component tests retain their visible state, denial and interaction behavior without claiming licensed voice output.',
    caseType: ['ui', 'positive', 'negative'],
    framework: 'Vitest',
    file: 'libs/audio-video-ui/src/screens/VoiceSynthesisPanel.test.ts',
    selector: 'pnpm --filter @audio-video/ui exec vitest run src/screens/VoiceSynthesisPanel.test.ts',
    executionGroupId: 'media-typescript-ui-isolated',
  },
  {
    surfaceId: 'media.composition.client-and-machine-interfaces',
    slug: 'typed-contract-composition',
    stableTestId: 'tests/media-typed-contract-bindings.test.mjs',
    statement: 'The client/machine-interface composition checks its direct typed-contract joins without duplicating child proof.',
    assertion: 'The source-owned typed contract binding tests reconcile Java, TypeScript, HTTP and gRPC projections while semantic admission remains separate.',
    caseType: ['composition', 'contract'],
    framework: 'node:test',
    file: 'tests/media-typed-contract-bindings.test.mjs',
    selector: 'pnpm test:typed-contract-bindings',
    executionGroupId: 'media-contract-composition-isolated',
  },
];
const selectedBySurface = new Map(selectedCases.map((entry) => [entry.surfaceId, entry]));
for (const selected of selectedCases) {
  assert.ok(activeIds.has(selected.surfaceId), `Unknown selected surface ${selected.surfaceId}`);
  assert.ok(existsSync(path.join(root, selected.file)), `Missing selected test ${selected.file}`);
}

function sourceDetails(entry) {
  if (physical.includes(entry)) {
    return {
      kind: 'PHYSICAL',
      title: entry.surfaceId,
      requirementIds: entry.phaseApplicability?.['PDP-0']?.requirementIds ?? [],
      journeyIds: entry.phaseApplicability?.['PDP-3']?.journeyIds ?? [],
      physicalSurfacePath: entry.sourcePath,
      disposition: entry.disposition,
      childIds: [],
      dependencyIds: [],
    };
  }
  if (compositions.includes(entry)) {
    return {
      kind: entry.kind === 'REPOSITORY_ROOT' ? 'REPOSITORY' : 'COMPOSITION',
      title: entry.name,
      requirementIds: entry.phaseApplicability?.['PDP-0']?.requirementIds ?? [],
      journeyIds: entry.phaseApplicability?.['PDP-3']?.journeyIds ?? [],
      disposition: entry.kind,
      childIds: entry.children.filter((id) => activeIds.has(id)),
      dependencyIds: entry.children.filter((id) => activeIds.has(id)),
    };
  }
  return {
    kind: 'LOGICAL',
    title: entry.surfaceId,
    requirementIds: [],
    journeyIds: [],
    disposition: entry.bindingState,
    childIds: [],
    dependencyIds: entry.physicalRefs.filter((id) => activeIds.has(id)),
  };
}

function dependency(surfaceId, targetId) {
  return {
    schemaVersion: 'closure-phase-dependency',
    closureSurfaceId: targetId,
    phaseId: 'development-complete',
    consumingPhaseIds: ['development-complete'],
    programId,
    condition: 'REQUIRED',
    minimumState: 'CLOSED',
    effect: 'SEMANTIC_MATERIAL',
    reason: `${surfaceId} consumes the independently owned source responsibility of ${targetId}; containment or client use never copies child proof.`,
  };
}

const records = [...physical, ...compositions, ...logical].map((entry) => ({ entry, ...sourceDetails(entry) }));
const sourceObligationId = (surfaceId) => `${surfaceId}.development-complete.source`;
const caseObligationId = (surfaceId) => `${surfaceId}.development-verified.case`;
const caseId = (surfaceId) => `${surfaceId}.${selectedBySurface.get(surfaceId).slug}.case`;
const caseBindingId = (surfaceId) => `${surfaceId}.${selectedBySurface.get(surfaceId).slug}.binding`;
const surfaces = records.map((record) => {
  const id = record.entry.surfaceId;
  const selected = selectedBySurface.has(id);
  const obligationIds = [
    ...(record.requirementIds.length ? [sourceObligationId(id)] : []),
    ...(selected ? [caseObligationId(id)] : []),
  ];
  return {
    schemaVersion: 'closure-surface',
    id,
    kind: record.kind,
    title: record.title,
    owner: {
      accountabilityRefs: [{ kind: 'team', value: record.entry.canonicalOwner ?? record.entry.owner ?? 'ghatana-media' }],
      ...(record.kind === 'PHYSICAL' ? { implementationUnitIds: [id] } : {}),
    },
    type: 'media-engineering',
    traits: ['source-backed', record.kind === 'PHYSICAL' ? 'physical-implementation' : 'semantic-consumer'],
    phaseProgramRef: programId,
    phasePolicyRef: selected ? `${id}.build-policy` : 'media.build.source-policy',
    phaseBindingRef: `${id}.build`,
    intent: { requirementIds: record.requirementIds, journeyIds: record.journeyIds },
    composition: { childSurfaceIds: record.childIds },
    closureDependencies: record.dependencyIds.map((target) => dependency(id, target)),
    externalContractDependencyIds: [],
    obligationIds,
    extensions: record.kind === 'PHYSICAL' && record.requirementIds.length ? {
      'ghatana.lifecycle': {
        physicalSurfacePath: record.physicalSurfacePath,
        physicalSurfaceId: id,
        requirementIds: record.requirementIds,
        sourcePaths: [record.entry.manifestPath],
      },
    } : {},
  };
});

const sourceObligations = records.filter((record) => record.requirementIds.length).map((record) => {
  const id = record.entry.surfaceId;
  return {
    schemaVersion: 'ghatana.assurance.obligation',
    id: sourceObligationId(id),
    closureSurfaceId: id,
    dimension: 'development-complete',
    statement: `${record.entry.directMeaning ?? record.entry.dispositionRationale ?? record.entry.statusReason} Original task IDs: ${(tasksBySurface.get(id) ?? []).join(', ') || 'none directly assigned'}.`,
    disposition: 'REQUIRED',
    programId,
    phaseSemantics: {
      applicableIn: ['development-complete'],
      blockingIn: ['development-complete'],
      affects: ['development-complete'],
    },
    caseIds: [],
    observerIds: [],
    oracleIds: [],
    requirementIds: record.requirementIds,
  };
});
const caseObligations = selectedCases.map((selected) => {
  const record = records.find((entry) => entry.entry.surfaceId === selected.surfaceId);
  return {
    schemaVersion: 'ghatana.assurance.obligation',
    id: caseObligationId(selected.surfaceId),
    closureSurfaceId: selected.surfaceId,
    dimension: 'development-verified',
    statement: selected.statement,
    disposition: 'REQUIRED',
    programId,
    phaseSemantics: {
      applicableIn: ['development-verified'],
      blockingIn: ['development-verified'],
      affects: ['development-verified'],
    },
    caseIds: [caseId(selected.surfaceId)],
    observerIds: [],
    oracleIds: [],
    requirementIds: record.requirementIds,
  };
});
const obligations = [...sourceObligations, ...caseObligations];
const cases = selectedCases.map((selected) => ({
  schemaVersion: 'semantic-case',
  id: caseId(selected.surfaceId),
  closureSurfaceId: selected.surfaceId,
  obligationIds: [caseObligationId(selected.surfaceId)],
  caseType: selected.caseType,
  statement: selected.statement,
  assertions: [{ id: `${caseId(selected.surfaceId)}.assertion`, statement: selected.assertion, required: true }],
  primaryOwner: { type: 'automated-test', ownerId: selected.stableTestId },
  executionBindingIds: [caseBindingId(selected.surfaceId)],
  requiredObserverIds: [],
  runtime: { isolationClass: 'PROCESS_SAFE' },
  seedIds: [],
}));
const executionBindings = selectedCases.map((selected) => ({
  schemaVersion: 'case-execution-binding',
  id: caseBindingId(selected.surfaceId),
  semanticCaseId: caseId(selected.surfaceId),
  testOwner: {
    stableTestId: selected.stableTestId,
    selector: selected.selector,
    framework: selected.framework,
    file: selected.file,
  },
  executionGroupId: selected.executionGroupId,
  assertionBindings: { [`${caseId(selected.surfaceId)}.assertion`]: selected.stableTestId },
}));

const sdkCase = selectedBySurface.get('media.physical.libs-audio-video-client');
const sdkRecord = records.find((record) => record.entry.surfaceId === sdkCase.surfaceId);
const sdkManifestPath = `config/convergence/test-manifests/${sdkCase.surfaceId}/test-manifest.json`;
const sdkTestManifest = {
  schemaVersion: 'surface-test-manifest.v2',
  surfaceId: sdkCase.surfaceId,
  surfacePath: sdkRecord.physicalSurfacePath,
  tests: [{
    id: 'MEDIA-SDK-CANONICAL-OPERATIONS-001',
    kind: 'contract',
    surfaceId: sdkCase.surfaceId,
    testRefs: [sdkCase.file],
    vitestTestFile: {
      sourcePath: sdkCase.file,
      configPath: 'libs/audio-video-client/vitest.config.ts',
    },
    bootstrap: {
      materialRefs: ['libs/audio-video-client/vitest.config.ts'],
    },
    productionPaths: [
      'libs/audio-video-client/src/operations.ts',
      'libs/audio-video-client/src/http-core.ts',
    ],
    requirementRefs: sdkRecord.requirementIds,
    authenticity: 'real-surface',
    status: 'source-selected',
  }],
  testApplicability: {
    contract: { status: 'represented', reason: 'The exact existing SDK operations Vitest file is selected.' },
  },
};
const sdkPackage = json('libs/audio-video-client/package.json');
const sdkProduct = {
  schemaVersion: 'ghatana.tool-product.v1',
  toolId: 'media-audio-video-client',
  name: 'Media Audio/Video Client',
  version: sdkPackage.version,
  coordinate: sdkPackage.name,
  kind: 'library',
  category: 'media-client',
  lifecycleState: 'active',
  owner: 'ghatana:ghatana-media',
  entrypoints: [{ type: 'library' }],
  capabilities: ['media-canonical-operations'],
  permissions: {
    filesystem: 'read-only',
    network: 'denied',
    subprocess: 'denied',
    environment: 'denied',
    credentials: 'denied',
    repositoryMutation: 'denied',
  },
  security: { shellExecution: 'prohibited', pathContainment: true, boundedOutput: true, timeoutRequired: true },
  ai: { authority: 'none' },
  evidence: { canonicalAuthority: false },
  distribution: ['npm'],
  roles: ['library'],
};
// Workspace Runtime's manifest integrity is SHA-256 over its public canonical-JSON
// projection. This JSON-only canonicalizer handles the product's arrays and objects.
const canonicalJson = (value) => {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  if (value && typeof value === 'object') {
    return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${canonicalJson(value[key])}`).join(',')}}`;
  }
  return JSON.stringify(value);
};
const sdkCapability = {
  toolId: sdkProduct.toolId,
  toolVersion: sdkProduct.version,
  manifestVersion: '1.1.0',
  publisher: 'ghatana',
  visibility: 'internal',
  artifactIdentity: { scheme: 'npm', coordinate: sdkProduct.coordinate, version: sdkProduct.version, artifactType: 'npm-package' },
  integrity: { sha256: createHash('sha256').update(canonicalJson(sdkProduct), 'utf8').digest('hex') },
  capabilities: sdkProduct.capabilities,
  operations: [],
  supportedPlatforms: ['cross-platform'],
  qualityDimensions: ['contract-correctness', 'compatibility'],
  executionModes: ['programmatic'],
  permissions: [],
  networkPolicy: { mode: 'NONE', allowlistedDestinations: [] },
  workspacePolicy: { scopedWorkspace: 'none', allowRepositoryMutation: false, allowedMutationPaths: [] },
  resourcePolicy: {
    maxCpuPercent: 100,
    maxMemoryMiB: 512,
    maxProcesses: 1,
    maxFileDescriptors: 256,
    maxDiskMiB: 256,
    maxOutputBytes: 1048576,
  },
  timeoutPolicy: { defaultTimeoutMs: 60000, maxTimeoutMs: 60000 },
  cancellationPolicy: { supported: true, processTreeCleanup: true, cleanupTimeoutMs: 5000 },
  idempotencyClass: 'SAFE_READ',
  retryPolicy: { maxRetries: 0, backoffMs: 0, backoffMultiplier: 1, retryableReasonCodes: [] },
  ambiguityPolicy: { mode: 'FAIL_CLOSED', resolutionStrategy: 'Unknown or incompatible identities are rejected.' },
  healthContract: {},
  compatibility: { mode: 'MINIMUM_ONLY', platforms: [], runtimeRequirements: [], toolProtocolCompatibility: [], incompatibleWith: [], reason: null },
};

const phaseProgram = {
  schemaVersion: 'closure-phase-program',
  programId,
  title: 'Media engineering delivery',
  description: 'Owner-qualified Build/engineering projection over the existing physical topology. Product-definition PDP inputs and original task acceptance remain separate.',
  metadata: {
    topologySource: topologyPath,
    originalRegisterSource: registerPath,
    buildContractBridge: 'docs/implementation/MEDIA-BUILD-CONTRACT-BRIDGE.v1.json',
    buildWorkPackages: 'docs/implementation/MEDIA-BUILD-WORK-PACKAGES.v1.json',
    exclusionBoundary: 'Support-only, subsumed and archived topology nodes remain reconciled but do not become independent ClosureSurfaces.',
  },
  phases: phases.map(([id, dependsOn]) => ({
    schemaVersion: 'ghatana.closure.phase-definition',
    id,
    title: id.replaceAll('-', ' ').toUpperCase(),
    dependsOn,
    applicability: 'APPLICABLE',
    ...(id === 'production-qualified' ? { claimTypes: ['QUALIFICATION'] } : {}),
    ...(id === 'release-ready' ? { claimTypes: ['RELEASE'] } : {}),
  })),
};
const policies = [{
  schemaVersion: 'ghatana.closure.phase-policy',
  id: 'media.build.source-policy',
  programId,
  compatibilityPreset: false,
  phases: emptyPhases(),
}, ...selectedCases.map((selected) => ({
  schemaVersion: 'ghatana.closure.phase-policy',
  id: `${selected.surfaceId}.build-policy`,
  programId,
  compatibilityPreset: false,
  phases: {
    ...emptyPhases(),
    'development-verified': { obligationIds: [caseObligationId(selected.surfaceId)], caseIds: [caseId(selected.surfaceId)] },
  },
}))];
const bindings = records.map((record) => {
  const id = record.entry.surfaceId;
  return {
    schemaVersion: 'ghatana.closure.phase-binding',
    bindingId: `${id}.build`,
    closureSurfaceId: id,
    programId,
    phases: {
      ...emptyPhases(),
      ...(record.requirementIds.length ? { 'development-complete': { obligationIds: [sourceObligationId(id)] } } : {}),
      ...(selectedBySurface.has(id) ? { 'development-verified': { obligationIds: [caseObligationId(id)] } } : {}),
    },
  };
});

const surfaceReconciliation = register.surfaces.map((surface) => ({
  id: surface.id,
  type: surface.type,
  disposition: surface.disposition,
  originalTaskIds: surface.work ?? [],
  buildClosureSurfaceId: activeIds.has(surface.id) ? surface.id : null,
  projectionDisposition: activeIds.has(surface.id) ? 'OWNER_QUALIFIED_BUILD_SURFACE' : 'TOPOLOGY_ONLY_NO_INDEPENDENT_BUILD_SURFACE',
}));
const taskReconciliation = {
  schemaVersion: 'media.original-task-closure-reconciliation.v1',
  authority: 'Generated read-only projection of the original register; not a second task register or acceptance authority.',
  source: registerPath,
  sourceSha256: createHash('sha256').update(read(registerPath)).digest('hex'),
  taskCount: register.tasks.length,
  stateCounts: register.tasks.reduce((counts, task) => ({ ...counts, [task.state]: (counts[task.state] ?? 0) + 1 }), {}),
  journeyCount: register.journeys.length,
  tasks: register.tasks.map((task) => ({
    id: task.id,
    state: task.state,
    requires: task.requires,
    acceptance: task.acceptance,
    where: task.where,
    ...(task.journeyId ? { journeyId: task.journeyId } : {}),
    surfaceIds: register.surfaces.filter((surface) => (surface.work ?? []).includes(task.id)).map((surface) => surface.id),
  })),
  surfaces: surfaceReconciliation,
  journeys: register.journeys.map((journey) => ({ ...journey })),
};

function appendSource(collection, reference) {
  if (!consumer.sources[collection].some((entry) => entry.ref === reference.ref)) consumer.sources[collection].push(reference);
}
appendSource('surfaces', sourceRef('config/closure/media-build/surfaces.json'));
appendSource('phasePrograms', sourceRef('config/closure/media-build/phase-program.json'));
appendSource('phaseBindings', sourceRef('config/closure/media-build/phase-bindings.json'));
consumer.sources.phasePolicies ??= [];
appendSource('phasePolicies', sourceRef('config/closure/media-build/phase-policies.json'));
// Product-definition obligations are sharded (conformance limits each source file to 4 MiB); keep them first, in shard order.
const obligationShards = obligationShardPaths(root);
assert.ok(obligationShards.length > 0, 'Product-definition obligation shards must exist');
consumer.sources.obligations = [
  ...obligationShards.map((shard) => sourceRef(shard)),
  ...consumer.sources.obligations.filter((entry) => !entry.ref.startsWith(`${OBLIGATION_BASE}/`)),
];
appendSource('obligations', sourceRef('config/closure/media-build/obligations.json'));
consumer.sources.cases ??= [];
appendSource('cases', sourceRef('config/closure/media-build/cases.json'));
consumer.sources.caseExecutionBindings ??= [];
appendSource('caseExecutionBindings', sourceRef('config/closure/media-build/case-execution-bindings.json'));
consumer.providerRegistry = sourceRef('config/closure/provider-registry.json');
consumer.extensionRegistry = sourceRef(extensionRegistryPath);
consumer.providerBindings = [{
  schemaVersion: 'closure-provider-binding',
  bindingId: 'physical-discovery',
  capability: 'physical-discovery',
  selection: { mode: 'SINGLE' },
  providerRef: {
    schemaVersion: 'closure-provider-ref',
    id: 'ghatana-tools.physical-discovery',
    version: '1',
    capability: 'physical-discovery',
    determinism: 'deterministic',
  },
}];
consumer.capabilities = {
  ...(consumer.capabilities ?? {}),
  physicalSurfaceProjection: {
    schemaVersion: 'closure-capability-ref',
    contract: 'media.build.engineering-projection.v1',
    version: '1',
    source: sourceRef('config/closure/media-build/surfaces.json'),
  },
};
delete consumer.capabilities.buildSourceProjection;
delete consumer.capabilities.originalTaskReconciliation;
delete consumer.extensions;

emit(consumerPath, consumer);
emit(extensionRegistryPath, readFileSync(path.join(lifecycleRoot, extensionRegistryPath), 'utf8'));
for (const registration of extensionRegistry.extensions) {
  emit(registration.schemaRef, readFileSync(path.join(lifecycleRoot, registration.schemaRef), 'utf8'));
}
const mappingRegistrations = extensionRegistry.extensions.filter((entry) => entry.semanticRole === 'lifecycle-surface-projection');
assert.equal(mappingRegistrations.length, 1, 'Exactly one Lifecycle physical mapping role must be registered');
assert.equal(mappingRegistrations[0].id, 'ghatana.lifecycle');
for (const surface of surfaces) {
  const mapping = surface.extensions['ghatana.lifecycle'];
  if (!mapping) continue;
  assert.equal(mapping.physicalSurfaceId, surface.id);
  assert.ok(mapping.requirementIds.length > 0, `${surface.id} cannot invent an empty Lifecycle requirement mapping`);
  assert.ok(mapping.sourcePaths.every((sourcePath) => existsSync(path.join(root, sourcePath))));
}
emit('config/closure/media-build/surfaces.json', surfaces);
emit('config/closure/media-build/phase-program.json', phaseProgram);
emit('config/closure/media-build/phase-policies.json', policies);
emit('config/closure/media-build/phase-bindings.json', bindings);
emit('config/closure/media-build/obligations.json', obligations);
emit('config/closure/media-build/cases.json', cases);
emit('config/closure/media-build/case-execution-bindings.json', executionBindings);
for (const surface of surfaces.filter((entry) => entry.kind === 'PHYSICAL')) {
  emit(`config/closure/registry/surfaces/${surface.id}.json`, surface);
}
emit(sdkManifestPath, sdkTestManifest);
emit('libs/audio-video-client/tool-product.json', sdkProduct);
emit('libs/audio-video-client/tool-capability-manifest.json', sdkCapability);
emit('config/closure/media-build/original-task-reconciliation.json', taskReconciliation);

const stale = [];
for (const [relative, content] of outputs) {
  const absolute = path.join(root, relative);
  if (check) {
    if (!existsSync(absolute) || read(relative) !== content) stale.push(relative);
  } else {
    mkdirSync(path.dirname(absolute), { recursive: true });
    writeFileSync(absolute, content);
  }
}
if (check && stale.length) {
  console.error(`Media Build consumer projections are stale:\n${stale.map((file) => ` - ${file}`).join('\n')}`);
  process.exitCode = 1;
} else {
  console.log(JSON.stringify({
    status: check ? 'PASS' : 'WRITTEN',
    files: outputs.size,
    physicalSurfaces: physical.length,
    compositions: compositions.length,
    logicalSurfaces: logical.length,
    obligations: obligations.length,
    cases: cases.length,
    originalTasks: register.tasks.length,
    originalJourneys: register.journeys.length,
  }, null, 2));
}
