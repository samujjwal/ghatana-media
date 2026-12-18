import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { validateManifest, formatSelection, formatJourneyMetadata, testArgs, JOURNEY_IDS, REPO_ROOT, projectOpenTasks } from '../scripts/check-journey-selectors.mjs';

const manifest = JSON.parse(readFileSync(join(REPO_ROOT, 'integration-tests/journey-selectors.v1.json'), 'utf8'));
const remaining = JSON.parse(readFileSync(join(REPO_ROOT, 'docs/development/remaining-work.json'), 'utf8'));

const clone = (x) => JSON.parse(JSON.stringify(x));
const check = (m, root = REPO_ROOT) => validateManifest(m, { remaining, repoRoot: root });

test('committed manifest validates against remaining-work.json and the test tree', () => {
  const { errors, journeys } = check(manifest);
  assert.deepEqual(errors, []);
  assert.equal(journeys.size, 30);
});

test('batch metadata preserves exact journey selections and rejects invalid batches', () => {
  const script = join(REPO_ROOT, 'scripts/check-journey-selectors.mjs');
  const ids = ['J-01', 'J-02'];
  const batch = spawnSync(process.execPath, [script, '--batch-json', ...ids], { encoding: 'utf8' });
  assert.equal(batch.status, 0, batch.stderr);
  const { selectors, journeys } = check(manifest);
  assert.deepEqual(JSON.parse(batch.stdout), ids.map((id) =>
    JSON.parse(formatJourneyMetadata(journeys.get(id), selectors.get(id)).stdout)));
  for (const invalid of [['J-01'], ['J-01', 'J-01'], ['J-01', 'J-31']]) {
    const result = spawnSync(process.execPath, [script, '--batch-json', ...invalid], { encoding: 'utf8' });
    assert.equal(result.status, 2);
    assert.equal(result.stdout, '');
  }
});

test('J-01 selects only its exact historical OIDC first-use and timeline methods', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const oidc = 'com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT'
    + '.keycloakSignInCreatesProjectAndResumableUploadResumesAfterLauncherRestartWithFaultSuite';
  const timeline = 'com.ghatana.media.integration.MediaDevProjectTimelineRestartIT'
    + '.realExplorerBrowserCreatesReplaysAndReopensExactTimelineAcrossLauncherRestart';
  assert.deepEqual(selectors.get('J-01'), [oidc, timeline]);
  assert.deepEqual(testArgs(selectors.get('J-01')),
    ['--tests', oidc, '--tests', timeline]);
  assert.equal(manifest.journeys.find((journey) => journey.id === 'J-01').selectorCount, 2);
});

test('J-05 selects the hosted DINO fault and browser journey without the legacy Florence suite', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  assert.deepEqual(selectors.get('J-05'), [
    'com.ghatana.media.launcher.MediaDevDinoTrackingLiveIT.licensedDevelopmentSourceTracksThroughAuthorizedHostedRoute',
  ]);
});

test('J-14 and J-15 select simulation methods without unrelated creative suites', () => {
  const { errors, selectors, journeys } = check(manifest);
  assert.deepEqual(errors, []);
  const simulation = 'com.ghatana.media.integration.MediaDevSimulationIT'
    + '.realLauncherSolvesAgainstAnalyticTruthAbstainsWhenUntrustworthyAndSurvivesTheFaultSuite';
  assert.deepEqual(selectors.get('J-14'), [
    'com.ghatana.media.integration.MediaDevExplorerSimulationLiveIT'
      + '.explorerAuthorsSolvesVerifiesPlotAndVideoInChromiumAndShowsTypedRefusalsAndAbstentions',
    simulation,
    'com.ghatana.media.integration.MediaStudioCreativeOutputsLiveIT'
      + '.studioSimulatesAndReadsVerifiedArtifactForAuthorizedWorkspace',
  ]);
  assert.deepEqual(selectors.get('J-15'), [simulation]);
  assert.equal(journeys.get('J-14').needsLocalModel, false);
  assert.equal(journeys.get('J-15').needsChromium, false);
});

test('duplicate exact journey methods cannot be routed to Gradle', () => {
  const changed = clone(manifest);
  const journey = changed.journeys.find(({ id }) => id === 'J-01');
  const first = journey.testMethods[0];
  journey.testMethods.push({ ...first });
  journey.selectorCount += 1;
  const { errors } = check(changed);
  assert.ok(errors.includes(`J-01: duplicate method selector ${first.class}.${first.method}`));
});

test('J-02 selects only exact, active resumable-intake methods named in task evidence', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const timeline = 'com.ghatana.media.integration.MediaDevProjectTimelineRestartIT';
  const intake = 'com.ghatana.media.integration.MediaDevResumableIntakeIT';
  const artifact = 'com.ghatana.media.integration.MediaLauncherArtifactIntakeRestartIT';
  const expected = [
    `${timeline}.realExplorerResumesUploadAfterReloadAndLauncherRestart`,
    `${intake}.chunkedMp4SurvivesKillResumesWithoutResendAndBecomesAProbedVersionedRightsGatedArtifact`,
    `${artifact}.authenticatedUploadResumesAcknowledgedPrefixAfterLauncherProcessRestart`,
    `${artifact}.devOnlyUploadCompletionReplaysSameArtifactVersionAcrossRestart`,
  ];
  assert.deepEqual(selectors.get('J-02'), expected);
  assert.deepEqual(testArgs(selectors.get('J-02')),
    expected.flatMap((selector) => ['--tests', selector]));
  const j02 = manifest.journeys.find((journey) => journey.id === 'J-02');
  assert.equal(j02.selectorCount, 4);
  assert.equal(j02.classes.length, 5);
  assert.equal(j02.needsChromium, true);
  assert.equal(j02.needsNode, true);
  assert.equal(j02.needsFfmpeg, true);
  assert.equal(selectors.get('J-02').some((selector) => selector.endsWith('.projectRevisionRendersRegisteredArtifactThatReopensAfterLauncherRestart')), false);
  assert.equal(selectors.get('J-02').some((selector) => selector.startsWith('com.ghatana.media.integration.MediaDevExplorerResumableUploadLiveIT.')), false);
});

test('J-06 selects installed grounding and source-free admission denials', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const grounded = 'com.ghatana.media.integration.MediaDevGroundedAnswerRestartIT';
  assert.deepEqual(selectors.get('J-06'), [
    `${grounded}.missingDocumentIntelligenceFailsClosedAcrossLauncherRestart`,
    `${grounded}.syntheticDevIdentityCannotAttestSourceAndDenialSurvivesLauncherRestart`,
    'com.ghatana.media.integration.MediaDevInstalledGroundedAnswerIT.licensedGroundedAnswerSurvivesInstalledLauncherRestart',
    'com.ghatana.media.integration.MediaDevMultimodalAdmissionIT.unqualifiedCanonicalCrossModalRequestCreatesNoEffectsAcrossRestart',
  ]);
  const j06 = manifest.journeys.find((journey) => journey.id === 'J-06');
  assert.equal(j06.taskState, 'OPEN');
  assert.equal(j06.selectorCount, 4);
  assert.equal(j06.needsLocalModel, true);
  assert.equal(j06.requiresVerifiedLicenseCatalog, true);
  assert.equal(j06.testMethods[1].needsLocalModel, false);
  assert.equal(j06.testMethods[1].needsChromium, false);
  assert.equal(j06.testMethods[1].needsNode, false);
  assert.equal(j06.testMethods[1].needsFfmpeg, true);
  assert.equal(j06.testMethods[3].needsLocalModel, false);
  assert.equal(j06.testMethods[3].needsFfmpeg, false);
});

test('J-03 and J-25 include the canonical real speech host paths', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const stt = 'com.ghatana.media.integration.MediaDevCanonicalSttUnaryIT.exactLicensedSourcePublishesOnceAndRevocationDeniesReplay';
  const tools = 'com.ghatana.media.launcher.MediaLocalSpeechCanonicalToolIT.agentSpeechToolsRunRealLocalModelsThroughTheCanonicalJobAndTranscriptStores';
  assert.ok(selectors.get('J-03').includes(stt));
  assert.ok(selectors.get('J-25').includes(tools));
  assert.equal(manifest.journeys.find(({ id }) => id === 'J-03').requiresVerifiedLicenseCatalog, true);
  assert.equal(manifest.journeys.find(({ id }) => id === 'J-25').requiresVerifiedLicenseCatalog, true);
  assert.equal(selectors.get('J-25').filter((selector) => selector === tools).length, 1);
  assert.ok(selectors.get('J-25').includes(
    'com.ghatana.media.integration.MediaDevAgentDelegationIT.unavailableDelegationAndUnknownInvocationRetryNeverDispatchAgain'));
});

test('J-08 selects the licensed positive, browser, and fault methods', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const quality = 'com.ghatana.media.integration.MediaDevQualityOptimizationIT';
  const browser = `${quality}`
    + '.licensedBbbExplorerComparisonReadsBackAfterRestartAndDeniesAfterRegistrarRevocation';
  const positive = `${quality}`
    + '.licensedBbbRestorationUsesNoiseBlurColorSourceAndMeasuresAgainstIndependentReference';
  const faults = `${quality}`
    + '.licensedBbbRestorationFaultsFailClosedAndRecoverAcrossRestartAndKilledFfmpeg';
  assert.deepEqual(selectors.get('J-08'), [browser, positive, faults]);
  assert.deepEqual(testArgs(selectors.get('J-08')),
    ['--tests', browser, '--tests', positive, '--tests', faults]);
  assert.equal(manifest.classes[quality].needsChromium, true);
  const j08 = manifest.journeys.find((x) => x.id === 'J-08');
  assert.equal(j08.needsChromium, true);
  assert.equal(j08.needsNode, true);
  assert.equal(j08.needsFfmpeg, true);
  assert.equal(j08.requiresVerifiedLicenseCatalog, true);
  assert.deepEqual(j08.testMethods.map(({ needsChromium, needsNode, needsFfmpeg }) =>
    [needsChromium ?? false, needsNode ?? false, needsFfmpeg ?? true]),
  [[true, true, true], [false, false, true], [false, false, true]]);
});

test('reference, rig and spatial journeys select their own exact cross-surface methods', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const prefix = 'com.ghatana.media.integration.';
  assert.deepEqual(selectors.get('J-10'), [
    `${prefix}MediaDevExplorerReferenceSceneLiveIT.explorerRegistersReferencesGeneratesVerifiedScenesAndShowsTypedRefusalsInChromium`,
    `${prefix}MediaDevReferenceSceneIT.realLauncherComposesRightsCheckedReferenceScenesMeasuresContinuityAndSurvivesTheFaultSuite`,
  ]);
  assert.deepEqual(selectors.get('J-13'), [
    `${prefix}MediaDevExplorerRigLiveIT.explorerAuthorsRigRendersPlaysTheVerifiedMp4InChromiumAndShowsJointAnglesAndTypedRefusals`,
    `${prefix}MediaDevRigRenderIT.realLauncherRendersRigWithIndependentlyVerifiedKinematicsGlbAndPixelsAndSurvivesTheFaultSuite`,
    `${prefix}MediaDevRigRenderIT.hostedStudioVerifiesLicensedJ13RigInWebGl`,
  ]);
  assert.deepEqual(selectors.get('J-28'), [
    `${prefix}MediaDevSpatialInteractiveIT.exportsGenuineEquirectangularVideoWithExactSpatialMetadataAndRefusesEverythingElse`,
    `${prefix}MediaDevSpatialInteractiveIT.exportsASandboxedBranchingDemoAndAChromiumVerifiesItsBehaviourAndRefusals`,
  ]);
});

test('J-11 selects region edit journeys across Explorer, launcher and Studio', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  assert.deepEqual(selectors.get('J-11'), [
    'com.ghatana.media.integration.MediaDevExplorerRegionEditLiveIT.explorerEditsATrackedRegionUndoesItAndShowsStaleRestartAndRevocationInRealChromium',
    'com.ghatana.media.integration.MediaDevRegionEditIT.realLauncherEditsATrackedRegionAsNewVersionsWithMeasuredPixelsCasUndoAndFaults',
    'com.ghatana.media.integration.MediaStudioJ11TrackedRegionLiveIT.studioEditsAppliesRejectsWrongSourceAndRestoresAfterRestart',
  ]);
});

test('J-23 combines disposable replay faults with installed scene and source-clip edits', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  assert.deepEqual(selectors.get('J-23'), [
    'com.ghatana.media.integration.MediaDevExplorerOfflineReconnectLiveIT.explorerKeepsEncryptedOfflineDraftsAcrossReloadAndReconnectsWithFreshRightsAndTypedConflicts',
    'com.ghatana.media.integration.MediaDevInstalledOfflineEditIT.ownerReauthorizesOfflineSceneAndResolvesCompetingEdit',
    'com.ghatana.media.integration.MediaDevInstalledOfflineClipIT.ownerReauthorizesExactSourceClipAcrossOfflineConflictAndLostReceipt',
  ]);
});

test('J-19 selects its exact licensed runtime methods without selecting J-08 methods', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  const quality = 'com.ghatana.media.integration.MediaDevQualityOptimizationIT';
  const selectedQualityMethods = selectors.get('J-19').filter((value) => value.startsWith(`${quality}.`));
  assert.deepEqual(selectedQualityMethods, [
    `${quality}.licensedBbbSearchAbstainsAndRecoversAfterCancellationAndKilledEncode`,
    `${quality}.licensedBigBuckBunnySearchUsesFrozenBoundsAndReplaysFromPostgresAndS3`,
  ]);
  assert.equal(selectors.get('J-19').some((value) => value.includes('licensedBbbRestoration')), false);
  const j19 = manifest.journeys.find((journey) => journey.id === 'J-19');
  assert.equal(j19.selectorCount, 7);
  assert.equal(j19.requiresVerifiedLicenseCatalog, true);
});

test('runner metadata reports exact selectors and scoped licensed-source environment need', () => {
  const { journeys, selectors } = check(manifest);
  const j08 = JSON.parse(formatJourneyMetadata(journeys.get('J-08'), selectors.get('J-08')).stdout);
  assert.equal(j08.journeyId, 'J-08');
  assert.equal(j08.testSelectors.length, 3);
  assert.equal(j08.requirements.requiresVerifiedLicenseCatalog, true);
  const j20 = JSON.parse(formatJourneyMetadata(journeys.get('J-20'), selectors.get('J-20')).stdout);
  assert.equal(j20.requirements.requiresVerifiedLicenseCatalog, false);
});

test('J-20 selects durable recovery and the provider-absent unknown fence', () => {
  const { errors, selectors } = check(manifest);
  assert.deepEqual(errors, []);
  assert.deepEqual(selectors.get('J-20'), [
    'com.ghatana.media.integration.MediaDevJobRestartRecoveryIT.killedLauncherJobsAreReconciledAcrossRestartWithoutRerunAndTheExplorerWatchesThem',
    'com.ghatana.media.integration.MediaDevJobRestartRecoveryIT.providerAbsentAfterRestartLeavesAnHonestUnknownAndNeverReRunsOrGuessesTheOutput',
  ]);
  const unknown = manifest.journeys.find((journey) => journey.id === 'J-20').testMethods[1];
  assert.equal(unknown.needsChromium, false);
  assert.equal(unknown.needsNode, true);
  assert.equal(unknown.needsFfmpeg, true);
});

test('verified-license environment requirement must be boolean', () => {
  const m = clone(manifest);
  m.journeys.find((journey) => journey.id === 'J-08').requiresVerifiedLicenseCatalog = 'true';
  assert.ok(check(m).errors.some((e) => e.includes('requiresVerifiedLicenseCatalog must be boolean')));
});

test('a method selector must identify an active JUnit method in its selected class', () => {
  const m = clone(manifest);
  m.journeys.find((x) => x.id === 'J-08').testMethods[0].method = 'notAnActiveTest';
  assert.ok(check(m).errors.some((e) => e.includes('not an active JUnit test')));
});

test('malformed method selector entries fail validation without throwing', () => {
  const m = clone(manifest);
  m.journeys.find((x) => x.id === 'J-08').testMethods[0] = null;
  assert.ok(check(m).errors.some((e) => e.includes('testMethods entries require class and method strings')));
});

test('missing and noncanonical method-selector sources are reported without reading them', () => {
  const changed = clone(manifest);
  const journey = changed.journeys.find(({ id }) => id === 'J-01');
  const missing = 'com.ghatana.media.integration.MediaDevMissingSelectorIT';
  changed.classes[missing] = {
    ...changed.classes[journey.classes[0]],
    file: 'integration-tests/src/test/java/com/ghatana/media/integration/MediaDevMissingSelectorIT.java',
  };
  journey.classes.push(missing);
  journey.testMethods.push({ class: missing, method: 'missing' });
  journey.selectorCount += 1;
  let errors = check(changed).errors;
  assert.ok(errors.some((error) => error.includes('class file missing') && error.includes('MediaDevMissingSelectorIT')));

  changed.classes[missing].file = '../../outside.java';
  errors = check(changed).errors;
  assert.ok(errors.some((error) => error.includes('does not match package path') && error.includes(missing)));
});

test('invalid Java selector identifiers are rejected before source lookup', () => {
  const changed = clone(manifest);
  const journey = changed.journeys.find(({ id }) => id === 'J-01');
  journey.classes.push('invalid[selector');
  journey.testMethods.push({ class: journey.classes[0], method: 'invalid[method' });
  journey.selectorCount += 1;
  const { errors } = check(changed);
  assert.ok(errors.some((error) => error.includes('invalid Java class selector')));
  assert.ok(errors.some((error) => error.includes('invalid Java method selector')));
});

test('all 30 journey ids J-01..J-30 are present', () => {
  assert.equal(JOURNEY_IDS.length, 30);
  assert.equal(JOURNEY_IDS[0], 'J-01');
  assert.equal(JOURNEY_IDS[29], 'J-30');
  for (const id of JOURNEY_IDS) assert.ok(manifest.journeys.some((j) => j.id === id), id);
});

test('a missing journey is reported', () => {
  const m = clone(manifest);
  m.journeys = m.journeys.filter((j) => j.id !== 'J-05');
  assert.ok(check(m).errors.some((e) => e.includes('missing journey J-05')));
});

test('a class listed for a journey whose evidence does not mention it is rejected', () => {
  const m = clone(manifest);
  const j = m.journeys.find((x) => x.id === 'J-03');
  j.classes = ['com.ghatana.media.integration.MediaDevSimulationIT'];
  j.selectorCount = 1;
  j.runnable = true;
  j.cpuOnly = true;
  j.needsLocalModel = false;
  j.needsChromium = false;
  j.needsNode = false;
  j.needsFfmpeg = true;
  const { errors } = check(m);
  assert.ok(errors.some((e) => e.startsWith('J-03: MediaDevSimulationIT is listed but')), errors.join('\n'));
});

test('J-06 selector evidence may come from progress, but removing it from both fields is rejected', () => {
  const m = clone(manifest);
  const source = clone(remaining);
  const j = m.journeys.find((x) => x.id === 'J-06');
  const task = source.tasks.find((x) => x.id === j.taskId);
  const simple = j.classes[0].slice(j.classes[0].lastIndexOf('.') + 1);

  // This test exercises the progress fallback independently from whichever
  // source field currently carries the citation. Keep the fixture stable when
  // a coordinator compacts progress and preserves history in verificationEvidence.
  task.progress = `${task.progress ?? ''}\n${j.classes.join(' ')}`;
  task.verificationEvidence = '';
  let { errors } = validateManifest(m, { remaining: source, repoRoot: REPO_ROOT });
  assert.deepEqual(errors.filter((error) => error.startsWith('J-06:')), []);

  task.progress = task.progress.replaceAll(simple, '');
  task.verificationEvidence = task.verificationEvidence.replaceAll(simple, '');
  ({ errors } = validateManifest(m, { remaining: source, repoRoot: REPO_ROOT }));
  assert.ok(errors.some((error) => error.startsWith(`J-06: ${simple} is listed but`)), errors.join('\n'));
});

test('empty selector validation accepts progress evidence and rejects it when absent', () => {
  const m = clone(manifest);
  const source = clone(remaining);
  const j = m.journeys.find((x) => x.id === 'J-06');
  const task = source.tasks.find((x) => x.id === j.taskId);
  j.classes = [];
  j.runnable = false;
  j.selectorCount = 0;
  j.evidenceEmpty = false;
  task.verificationEvidence = '';

  let { errors } = validateManifest(m, { remaining: source, repoRoot: REPO_ROOT });
  assert.ok(!errors.includes('J-06: empty classes but evidenceEmpty is not true'), errors.join('\n'));

  task.progress = '';
  ({ errors } = validateManifest(m, { remaining: source, repoRoot: REPO_ROOT }));
  assert.ok(errors.includes('J-06: empty classes but evidenceEmpty is not true'), errors.join('\n'));
});

test('a class whose file does not exist is rejected', () => {
  const m = clone(manifest);
  const fqcn = 'com.ghatana.media.integration.MediaDevDoesNotExistIT';
  m.classes[fqcn] = { ...m.classes['com.ghatana.media.integration.MediaDevMasterIT'], file: 'integration-tests/src/test/java/com/ghatana/media/integration/MediaDevDoesNotExistIT.java' };
  const j = m.journeys.find((x) => x.id === 'J-17');
  j.classes = [...j.classes, fqcn];
  j.selectorCount = j.classes.length;
  const { errors } = check(m);
  assert.ok(errors.some((e) => e.includes('class file missing') && e.includes('MediaDevDoesNotExistIT')), errors.join('\n'));
});

test('an untagged class is rejected', () => {
  const root = mkdtempSync(join(tmpdir(), 'journey-sel-'));
  try {
    const pkgDir = join(root, 'integration-tests/src/test/java/com/ghatana/media/integration');
    mkdirSync(pkgDir, { recursive: true });
    writeFileSync(join(pkgDir, 'MediaDevFixtureIT.java'), 'package com.ghatana.media.integration;\nclass MediaDevFixtureIT {}\n');
    const m = clone(manifest);
    const fqcn = 'com.ghatana.media.integration.MediaDevFixtureIT';
    m.classes = { [fqcn]: { file: 'integration-tests/src/test/java/com/ghatana/media/integration/MediaDevFixtureIT.java', tagIntegration: false, disabled: false, hasTestMethod: false, needsLocalModel: false, needsChromium: false, needsNode: false, needsFfmpeg: false } };
    const j = m.journeys.find((x) => x.id === 'J-01');
    m.journeys.forEach((x) => { if (x.id !== 'J-01') { x.classes = []; x.runnable = false; x.cpuOnly = false; x.selectorCount = 0; } });
    j.classes = [fqcn];
    j.selectorCount = 1;
    j.runnable = true;
    j.cpuOnly = true;
    const { errors } = check(m, root);
    assert.ok(errors.some((e) => e.includes('not @Tag("integration")')), errors.join('\n'));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('only class-level @Disabled blocks a class selector', () => {
  const root = mkdtempSync(join(tmpdir(), 'journey-sel-disabled-'));
  const pkgDir = join(root, 'integration-tests/src/test/java/com/ghatana/media/integration');
  mkdirSync(pkgDir, { recursive: true });
  const fqcn = 'com.ghatana.media.integration.MediaDevFixtureIT';

  const validateFixture = (source) => {
    writeFileSync(join(pkgDir, 'MediaDevFixtureIT.java'), source);
    const m = clone(manifest);
    m.classes = { [fqcn]: { file: 'integration-tests/src/test/java/com/ghatana/media/integration/MediaDevFixtureIT.java' } };
    const j = m.journeys.find((x) => x.id === 'J-01');
    m.journeys.forEach((x) => {
      if (x.id !== 'J-01') {
        x.classes = [];
        x.runnable = false;
        x.cpuOnly = false;
        x.selectorCount = 0;
      }
    });
    j.classes = [fqcn];
    j.selectorCount = 1;
    j.runnable = true;
    j.cpuOnly = true;
    j.needsLocalModel = false;
    j.needsChromium = false;
    j.needsNode = false;
    j.needsFfmpeg = false;
    return check(m, root).errors;
  };

  try {
    const classDisabled = validateFixture(
      'package com.ghatana.media.integration;\n@Tag("integration")\n\n@Disabled("owner input required")\nclass MediaDevFixtureIT { @Test void active() {} }\n',
    );
    assert.ok(classDisabled.includes(`${fqcn}: is @Disabled, Gradle would skip it`), classDisabled.join('\n'));

    const sameLineClassDisabled = validateFixture(
      'package com.ghatana.media.integration;\n@Tag("integration") @Disabled("owner input required") class MediaDevFixtureIT { @Test void active() {} }\n',
    );
    assert.ok(sameLineClassDisabled.includes(`${fqcn}: is @Disabled, Gradle would skip it`), sameLineClassDisabled.join('\n'));

    const methodDisabled = validateFixture(
      'package com.ghatana.media.integration;\n@Tag("integration")\nclass MediaDevFixtureIT { @Test void active() {} @Test @Disabled("owner input required") void deferred() {} }\n',
    );
    assert.ok(!methodDisabled.includes(`${fqcn}: is @Disabled, Gradle would skip it`), methodDisabled.join('\n'));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('a listed selector must contain an active JUnit test method', () => {
  const root = mkdtempSync(join(tmpdir(), 'journey-sel-no-test-'));
  const pkgDir = join(root, 'integration-tests/src/test/java/com/ghatana/media/integration');
  mkdirSync(pkgDir, { recursive: true });
  const simpleName = 'MediaDevOidcFirstUseJourneyIT';
  const fqcn = `com.ghatana.media.integration.${simpleName}`;
  const fixturePath = join(pkgDir, `${simpleName}.java`);

  const validateFixture = (source) => {
    writeFileSync(fixturePath, source);
    const m = clone(manifest);
    m.classes = { [fqcn]: { file: `integration-tests/src/test/java/com/ghatana/media/integration/${simpleName}.java` } };
    m.journeys.forEach((journey) => {
      if (journey.id !== 'J-01') {
        journey.classes = [];
        journey.runnable = false;
        journey.cpuOnly = false;
        journey.selectorCount = 0;
      }
    });
    const journey = m.journeys.find((item) => item.id === 'J-01');
    journey.classes = [fqcn];
    journey.runnable = true;
    journey.selectorCount = 1;
    journey.cpuOnly = true;
    journey.needsLocalModel = false;
    journey.needsChromium = false;
    journey.needsNode = false;
    journey.needsFfmpeg = false;
    return check(m, root).errors;
  };

  try {
    const noTestMethod = validateFixture(
      `package com.ghatana.media.integration;\n@Tag("integration")\nclass ${simpleName} { void helper() {} }\n`,
    );
    assert.ok(noTestMethod.includes(`${fqcn}: has no active JUnit test method, Gradle would select no runnable tests`), noTestMethod.join('\n'));

    const allDisabled = validateFixture(
      `package com.ghatana.media.integration;\n@Tag("integration")\nclass ${simpleName} { @Test @Disabled("needs authority") void deferred() {} }\n`,
    );
    assert.ok(allDisabled.includes(`${fqcn}: has no active JUnit test method, Gradle would select no runnable tests`), allDisabled.join('\n'));

    const activeMethod = validateFixture(
      `package com.ghatana.media.integration;\n@Tag("integration")\nclass ${simpleName} { @Test @Disabled("deferred") void deferred() {} @Test void active() {} }\n`,
    );
    assert.ok(!activeMethod.includes(`${fqcn}: has no active JUnit test method, Gradle would select no runnable tests`), activeMethod.join('\n'));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('journey flags must match the selected method requirements', () => {
  const m = clone(manifest);
  const j = m.journeys.find((x) => x.id === 'J-08');
  j.needsChromium = false;
  assert.ok(check(m).errors.some((e) => e.startsWith('J-08: needsChromium')));
  const j24 = m.journeys.find((x) => x.id === 'J-24');
  j24.needsChromium = true;
  assert.ok(check(m).errors.some((e) => e.startsWith('J-24: needsChromium')));
});

test('validates later method requirements even when an earlier method already needs the resource', () => {
  for (const key of ['needsLocalModel', 'needsChromium', 'needsNode', 'needsFfmpeg']) {
    const m = clone(manifest);
    const j = m.journeys.find((x) => x.id === 'J-08');
    j.testMethods[0][key] = true;
    j.testMethods[1][key] = 'false';
    assert.ok(check(m).errors.some((e) => e.startsWith(`J-08: ${key} method requirement must be boolean`)), key);
  }
});

test('cpu-only selection contains no class that needs a local model', () => {
  const { selectors, journeys } = check(manifest);
  const cpu = selectors.get('cpu-only');
  assert.ok(cpu.length > 0);
  for (const selector of cpu) {
    const className = manifest.classes[selector] ? selector : selector.slice(0, selector.lastIndexOf('.'));
    assert.equal(manifest.classes[className].needsLocalModel, false, selector);
  }
  for (const j of journeys.values()) if (j.cpuOnly) assert.equal(j.needsLocalModel, false, j.id);
});

test('selection formatter prints Gradle --tests arguments for J-24', () => {
  const { selectors } = check(manifest);
  const result = formatSelection(selectors, 'J-24');
  assert.equal(result.exitCode, 0);
  assert.equal(result.stdout, '--tests com.ghatana.media.integration.MediaDevStructuredCliBatchIT');
  assert.equal(result.stderr, '');
  assert.deepEqual(testArgs(['a.B', 'c.D']), ['--tests', 'a.B', '--tests', 'c.D']);
});

test('selection formatter prints the full Gradle command with the required -P flags', () => {
  const { selectors } = check(manifest);
  const result = formatSelection(selectors, 'J-24', { command: true });
  assert.equal(result.exitCode, 0);
  const out = result.stdout;
  for (const flag of [
    '-Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE',
    '-Pghatana.media.compositeScope=FULL',
    '-Pghatana.kernel.path=',
    '-Pghatana.tools.path=',
    '-Pghatana.lifecycle.path=',
  ]) assert.ok(out.includes(flag), flag);
  assert.ok(out.includes(':services:media:integration-tests:test --tests com.ghatana.media.integration.MediaDevStructuredCliBatchIT'));
});

test('selection formatter prints every selector for a journey', () => {
  const { selectors } = check(manifest);
  const result = formatSelection(selectors, 'J-03');
  assert.equal(result.exitCode, 0);
  assert.equal(result.stdout, testArgs(selectors.get('J-03')).join(' '));
  assert.equal(selectors.get('J-03').length, 8);
  assert.ok(result.stdout.includes(
    '--tests com.ghatana.media.integration.MediaDevCanonicalSttUnaryIT.exactLicensedSourcePublishesOnceAndRevocationDeniesReplay'));
});

test('selection formatter supports all and cpu-only aliases case-insensitively', () => {
  const { selectors } = check(manifest);
  for (const [selection, key] of [['all', 'all'], ['CPU-ONLY', 'cpu-only']]) {
    const result = formatSelection(selectors, selection);
    assert.equal(result.exitCode, 0);
    assert.equal(result.stdout, testArgs(selectors.get(key)).join(' '));
  }
});

test('selection formatter reports unknown and empty selections without starting a child process', () => {
  const unknown = formatSelection(new Map(), 'J-31');
  assert.equal(unknown.exitCode, 2);
  assert.equal(unknown.stderr, 'unknown selection J-31; use J-01..J-30, cpu-only or all');
  const empty = formatSelection(new Map([['J-18', []]]), 'J-18');
  assert.equal(empty.exitCode, 3);
  assert.equal(empty.stderr, 'J-18 has no integration test selectors named in its evidence; nothing to run');
});

test('open work projection excludes closed rows, optional rows and historical evidence', () => {
  const rows = projectOpenTasks({ tasks: [
    { id: 'verified', state: 'VERIFIED' },
    { id: 'open', group: 'foundations', state: 'OPEN', progress: 'NEXT: repair\n\nold history',
      requires: ['verified', 'dependent'], integrationPrerequisites: ['dependent'], verificationEvidence: 'DO_NOT_COPY' },
    { id: 'dependent', state: 'OPEN', progress: 'old history only' },
    { id: 'optional', state: 'OPTIONAL_DEFERRED_NO_CORE_BLOCKER' },
  ] });
  assert.deepEqual(rows.map(row => row.id), ['open', 'dependent']);
  assert.deepEqual(rows[0].openPredecessors, ['dependent']);
  assert.equal(rows[0].nextAction, 'repair');
  assert.equal(rows[1].nextAction, null);
  assert.equal(JSON.stringify(rows).includes('DO_NOT_COPY'), false);
});

test('installed acceptance exposes open prerequisites behind scoped results exactly once', () => {
  const [row] = projectOpenTasks({ tasks: [
    { id: 'journey', state: 'OPEN', requires: ['scoped', 'direct'] },
    { id: 'scoped', state: 'VERIFIED', requires: ['direct', 'rights'] },
    { id: 'direct', state: 'OPEN', integrationPrerequisites: ['rights'] },
    { id: 'rights', state: 'OPEN' },
  ] });
  assert.deepEqual(row.openPredecessors, ['direct']);
  assert.deepEqual(row.indirectOpenPredecessors, ['rights']);
  assert.equal(row.startApproval, null);
  assert.throws(() => projectOpenTasks({ tasks: [
    { id: 'journey', state: 'OPEN', requires: ['missing'] },
  ] }), /unknown prerequisite/u);
});

test('live open projection matches the authoritative register without carrying evidence', () => {
  const rows = projectOpenTasks(remaining);
  const open = remaining.tasks.filter(task => task.state === 'OPEN');
  assert.deepEqual(rows.map(row => row.id), open.map(task => task.id));
  assert.equal(new Set(rows.map(row => row.id)).size, rows.length);
  assert.ok(rows.every(row => !Object.hasOwn(row, 'verificationEvidence')));
  assert.ok(rows.every(row => row.startApproval === 'AUTHORIZED_ORDINARY_MEDIA_ENGINEERING'
    && row.externalRightsAndQualifiedEffectsNotImplied && row.nextAction));
});
