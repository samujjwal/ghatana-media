import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const read = (relative) => readFileSync(path.join(root, relative), 'utf8');
const json = (relative) => JSON.parse(read(relative));
const consumer = json('config/closure/consumer.json');
const originalConsumer = JSON.parse(execFileSync('git', ['show', 'HEAD:config/closure/consumer.json'], { cwd: root, encoding: 'utf8' }));
const topology = json('.product-experience/surfaces/media-physical-topology.v1.json');
const register = json('docs/development/remaining-work.json');
const reconciliation = json('config/closure/media-build/original-task-reconciliation.json');
const surfaces = json('config/closure/media-build/surfaces.json');
const obligations = json('config/closure/media-build/obligations.json');
const cases = json('config/closure/media-build/cases.json');
const bindings = json('config/closure/media-build/case-execution-bindings.json');
const sdkManifest = json('config/convergence/test-manifests/media.physical.libs-audio-video-client/test-manifest.json');
const sdkProduct = json('libs/audio-video-client/tool-product.json');
const sdkCapability = json('libs/audio-video-client/tool-capability-manifest.json');

test('original product-definition consumer and source files are preserved', () => {
  assert.equal(consumer.consumerId, 'ghatana-media.product-definition');
  assert.equal(consumer.authority, originalConsumer.authority);
  for (const key of ['surfaces', 'phasePrograms', 'phaseBindings']) {
    assert.deepEqual(consumer.sources[key][0], originalConsumer.sources[key][0]);
  }
  // The single obligations.json exceeded the 4 MiB conformance file limit; it is now deterministic phase shards, each listed in order.
  const shardRefs = consumer.sources.obligations.map((entry) => entry.ref).filter((ref) => ref.startsWith('config/closure/media-product-definition/obligations/'));
  assert.ok(shardRefs.length > 1);
  assert.deepEqual(shardRefs, [...shardRefs].sort());
  assert.ok(!consumer.sources.obligations.some((entry) => entry.ref === 'config/closure/media-product-definition/obligations.json'));
  for (const ref of shardRefs) assert.ok(existsSync(path.join(root, ref)) && readFileSync(path.join(root, ref)).length < 4 * 1024 * 1024, ref);
  execFileSync('git', ['diff', '--quiet', 'HEAD', '--', 'config/closure/media-product-definition'], { cwd: root });
});

test('Build projection uses actual topology and unique implementation ownership', () => {
  assert.deepEqual(consumer.extensionRegistry, { schemaVersion: 'closure-source-ref', kind: 'file', ref: 'config/closure/extensions/registry.json' });
  assert.deepEqual(Object.keys(consumer.capabilities), ['physicalSurfaceProjection']);
  assert.equal(consumer.capabilities.physicalSurfaceProjection.contract, 'media.build.engineering-projection.v1');
  assert.equal(consumer.capabilities.physicalSurfaceProjection.source.ref, 'config/closure/media-build/surfaces.json');
  const extensionRegistry = json(consumer.extensionRegistry.ref);
  const physicalMappings = extensionRegistry.extensions.filter((entry) => entry.semanticRole === 'lifecycle-surface-projection');
  assert.equal(physicalMappings.length, 1);
  assert.equal(physicalMappings[0].id, 'ghatana.lifecycle');
  const expectedPhysical = topology.manifestCandidates.filter((entry) => entry.disposition === 'PHYSICAL').map((entry) => entry.surfaceId);
  const physical = surfaces.filter((entry) => entry.kind === 'PHYSICAL');
  const compositions = surfaces.filter((entry) => ['COMPOSITION', 'REPOSITORY'].includes(entry.kind));
  const logical = surfaces.filter((entry) => entry.kind === 'LOGICAL');
  assert.equal(physical.length, 13);
  assert.equal(compositions.length, 7);
  assert.equal(logical.length, 20);
  assert.equal(surfaces.length, 40);
  assert.deepEqual(new Set(physical.map((entry) => entry.id)), new Set(expectedPhysical));
  assert.equal(new Set(surfaces.map((entry) => entry.id)).size, surfaces.length);
  const implementations = physical.flatMap((entry) => entry.owner.implementationUnitIds);
  assert.equal(implementations.length, 13);
  assert.equal(new Set(implementations).size, 13);
  const mappings = physical.filter((entry) => entry.extensions['ghatana.lifecycle']).map((entry) => entry.extensions['ghatana.lifecycle']);
  assert.equal(mappings.length, 12);
  for (const mapping of mappings) {
    assert.ok(mapping.requirementIds.length > 0);
    assert.ok(mapping.sourcePaths.every((sourcePath) => existsSync(path.join(root, sourcePath))));
  }
  assert.ok(!surfaces.find((entry) => entry.id === 'media.physical.apps-media-experience-explorer').extensions['ghatana.lifecycle'],
    'an Explorer support surface with no canonical requirement IDs must not invent a Lifecycle mapping');
  assert.ok(!surfaces.some((entry) => entry.id === 'media.surface.desktop-archive'));
  assert.ok(!JSON.stringify(consumer).includes('expectedPhysicalSurfaceCount'));
  const activeIds = new Set(surfaces.map((entry) => entry.id));
  for (const surface of surfaces) {
    assert.ok(surface.composition.childSurfaceIds.every((id) => activeIds.has(id)));
    assert.ok(surface.closureDependencies.every((dependency) => activeIds.has(dependency.closureSurfaceId)));
    for (const dependency of surface.closureDependencies) {
      assert.ok(!surfaces.find((entry) => entry.id === dependency.closureSurfaceId).closureDependencies.some((reverse) => reverse.closureSurfaceId === surface.id), `dependency reversal at ${surface.id}`);
    }
  }
});

test('all original tasks, states, acceptance and journeys reconcile without a second authority', () => {
  assert.equal(reconciliation.taskCount, 103);
  assert.equal(reconciliation.journeyCount, 30);
  assert.equal(reconciliation.surfaces.length, 56);
  const registerCounts = register.tasks.reduce((counts, task) => ({ ...counts, [task.state]: (counts[task.state] ?? 0) + 1 }), {});
  assert.deepEqual(reconciliation.stateCounts, registerCounts);
  assert.ok(Object.keys(registerCounts).every((state) => ['VERIFIED', 'OPEN', 'OPTIONAL_DEFERRED_NO_CORE_BLOCKER'].includes(state)));
  assert.equal(new Set(reconciliation.tasks.map((task) => task.id)).size, 103);
  for (const original of register.tasks) {
    const projected = reconciliation.tasks.find((task) => task.id === original.id);
    assert.ok(projected, original.id);
    assert.equal(projected.state, original.state);
    assert.equal(projected.acceptance, original.acceptance);
    assert.deepEqual(projected.requires, original.requires);
    assert.deepEqual(projected.where, original.where);
  }
  assert.deepEqual(reconciliation.journeys, register.journeys);
});

test('five exact semantic cases resolve with no invented fingerprints or proof classes', () => {
  assert.equal(cases.length, 5);
  assert.equal(bindings.length, 5);
  assert.equal(new Set(cases.map((entry) => entry.id)).size, 5);
  assert.equal(obligations.length, 23);
  for (const semanticCase of cases) {
    assert.ok(surfaces.some((surface) => surface.id === semanticCase.closureSurfaceId));
    const binding = bindings.find((entry) => entry.semanticCaseId === semanticCase.id);
    assert.ok(binding, semanticCase.id);
    assert.deepEqual(semanticCase.executionBindingIds, [binding.id]);
    assert.ok(existsSync(path.join(root, binding.testOwner.file)), binding.testOwner.file);
    assert.ok(binding.testOwner.selector.length > 0);
    assert.deepEqual(Object.keys(binding.assertionBindings), semanticCase.assertions.map((assertion) => assertion.id));
    assert.ok(!('fingerprint' in binding) && !('phaseProjectionFingerprint' in binding));
    assert.ok(!('proofRequirementsByPhase' in semanticCase));
  }
});

test('physical owner registries and SDK manifest preserve exact source identities', () => {
  const physical = surfaces.filter((entry) => entry.kind === 'PHYSICAL');
  assert.equal(physical.length, 13);
  for (const surface of physical) {
    assert.deepEqual(json(`config/closure/registry/surfaces/${surface.id}.json`), surface);
    assert.ok(!consumer.sources.surfaces.some((reference) => reference.ref === `config/closure/registry/surfaces/${surface.id}.json`),
      'owner registry records must not duplicate aggregate consumer registration');
  }
  assert.equal(sdkManifest.schemaVersion, 'surface-test-manifest.v2');
  assert.equal(sdkManifest.surfaceId, 'media.physical.libs-audio-video-client');
  assert.equal(sdkManifest.surfacePath, 'libs/audio-video-client');
  assert.equal(sdkManifest.tests.length, 1);
  assert.equal(sdkManifest.tests[0].id, 'MEDIA-SDK-CANONICAL-OPERATIONS-001');
  assert.deepEqual(sdkManifest.tests[0].vitestTestFile, {
    sourcePath: 'libs/audio-video-client/src/operations.test.ts',
    configPath: 'libs/audio-video-client/vitest.config.ts',
  });
  assert.deepEqual(sdkManifest.tests[0].bootstrap.materialRefs, ['libs/audio-video-client/vitest.config.ts']);
  assert.equal(sdkProduct.coordinate, '@audio-video/client');
  assert.equal(sdkProduct.owner, 'ghatana:ghatana-media');
  assert.equal(sdkCapability.artifactIdentity.coordinate, sdkProduct.coordinate);
  assert.equal(sdkCapability.artifactIdentity.version, sdkProduct.version);
  assert.equal(sdkCapability.networkPolicy.mode, 'NONE');
  assert.equal(sdkCapability.workspacePolicy.allowRepositoryMutation, false);
  assert.match(sdkCapability.integrity.sha256, /^[a-f0-9]{64}$/);
  assert.deepEqual(sdkManifest.tests[0].productionPaths, [
    'libs/audio-video-client/src/operations.ts',
    'libs/audio-video-client/src/http-core.ts',
  ]);
  assert.ok(!sdkManifest.tests[0].ownerCaseId, 'file-group selection must remain available independently of owner authority');
  for (const sourcePath of [sdkManifest.tests[0].vitestTestFile.sourcePath, sdkManifest.tests[0].vitestTestFile.configPath, ...sdkManifest.tests[0].productionPaths]) {
    assert.ok(existsSync(path.join(root, sourcePath)), sourcePath);
  }
});

test('all generated consumer references and maintained provider files resolve', () => {
  const visit = (value) => {
    if (!value || typeof value !== 'object') return;
    if (value.kind === 'file' && typeof value.ref === 'string') assert.ok(existsSync(path.join(root, value.ref)), value.ref);
    for (const nested of Object.values(value)) {
      if (Array.isArray(nested)) nested.forEach(visit);
      else if (nested && typeof nested === 'object') visit(nested);
    }
  };
  visit(consumer.sources);
  visit(consumer.capabilities);
  visit(consumer.providerRegistry);
  visit(consumer.extensionRegistry);
  if (process.env.GHATANA_TOOLS_ROOT) {
    const lifecycleRoot = path.resolve(root, '../ghatana-lifecycle');
    for (const relative of [
      'config/closure/extensions/registry.json',
      ...json('config/closure/extensions/registry.json').extensions.map((entry) => entry.schemaRef),
    ]) {
      assert.equal(read(relative), readFileSync(path.join(lifecycleRoot, relative), 'utf8'), `${relative} differs from pinned Lifecycle`);
    }
    for (const relative of [
      'config/closure/provider-registry.json',
      'scripts/verification/physical-discovery/physical-discovery-provider.mjs',
      'scripts/verification/physical-discovery/schemas/physical-discovery-input.v1.schema.json',
      'scripts/verification/physical-discovery/schemas/physical-discovery-output.v1.schema.json',
    ]) {
      assert.equal(read(relative), readFileSync(path.join(path.resolve(process.env.GHATANA_TOOLS_ROOT), relative), 'utf8'), relative);
    }
  }
  execFileSync(process.execPath, ['scripts/generate-media-closure-build.mjs', '--check'], { cwd: root, stdio: 'pipe' });
});
