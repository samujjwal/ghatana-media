#!/usr/bin/env node
// Validates integration-tests/journey-selectors.v1.json against the journey
// evidence in docs/development/remaining-work.json and the integration test
// sources, then prints Gradle --tests arguments for a journey selection.
//
// Usage:
//   node scripts/check-journey-selectors.mjs --open-tasks    compact read-only OPEN work (JSON)
//   node scripts/check-journey-selectors.mjs                 validate only
//   node scripts/check-journey-selectors.mjs --print J-24    Gradle --tests args for one journey
//   node scripts/check-journey-selectors.mjs --print cpu-only
//   node scripts/check-journey-selectors.mjs --print all
//   node scripts/check-journey-selectors.mjs --print J-24 --command
//       also prints the full Gradle command with the required -P flags

import { existsSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const SCHEMA_VERSION = 'media.journey-selectors.v1';
export const JOURNEY_IDS = Array.from({ length: 30 }, (_, i) => `J-${String(i + 1).padStart(2, '0')}`);
const TEST_ROOT = 'integration-tests/src/test/java';
const GRADLE_PROJECT = ':services:media:integration-tests';
const GRADLE_P_FLAGS = [
  '-Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE',
  '-Pghatana.media.compositeScope=FULL',
  '-Pghatana.kernel.path=/home/samujjwal/Developments/ghatana-kernel',
  '-Pghatana.tools.path=/home/samujjwal/Developments/ghatana-tools',
  '-Pghatana.lifecycle.path=/home/samujjwal/Developments/ghatana-lifecycle',
];

const scriptDir = dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = resolve(scriptDir, '..');
const DEFAULT_MANIFEST = join(REPO_ROOT, 'integration-tests/journey-selectors.v1.json');
const DEFAULT_REMAINING = join(REPO_ROOT, 'docs/development/remaining-work.json');
const JAVA_IDENTIFIER = /^[A-Za-z_$][\w$]*$/u;
const JAVA_CLASS_NAME = /^[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)+$/u;
const escapeRegExp = (value) => value.replace(/[.*+?^${}()|[\]\\]/gu, '\\$&');

/** Returns { errors: string[], journeys: Map<id, journey>, selectors: Map<id, string[]> }. */
export function validateManifest(manifest, { remaining, repoRoot = REPO_ROOT }) {
  const errors = [];
  const err = (msg) => errors.push(msg);

  if (manifest.schemaVersion !== SCHEMA_VERSION) err(`schemaVersion must be ${SCHEMA_VERSION}`);
  if (manifest.testRoot !== TEST_ROOT) err(`testRoot must be ${TEST_ROOT}`);
  if (manifest.gradleProject !== GRADLE_PROJECT) err(`gradleProject must be ${GRADLE_PROJECT}`);

  const classes = manifest.classes ?? {};
  const journeys = Array.isArray(manifest.journeys) ? manifest.journeys : [];

  // Source journeys and outcome tasks.
  const sourceJourneys = new Map((remaining.journeys ?? []).map((j) => [j.id, j]));
  const outcomeTasks = new Map(
    (remaining.tasks ?? [])
      .filter((t) => typeof t.id === 'string' && t.id.startsWith('media.dev.outcome-'))
      .map((t) => [t.journeyId, t]),
  );

  const seen = new Set();
  const byId = new Map();
  for (const j of journeys) {
    if (seen.has(j.id)) err(`duplicate journey ${j.id}`);
    seen.add(j.id);
    byId.set(j.id, j);
  }
  for (const id of JOURNEY_IDS) {
    if (!byId.has(id)) err(`missing journey ${id}`);
  }
  for (const id of byId.keys()) {
    if (!JOURNEY_IDS.includes(id)) err(`unexpected journey id ${id}`);
  }

  const referenced = new Set();
  const selectors = new Map();
  const classSources = new Map();

  for (const id of JOURNEY_IDS) {
    const j = byId.get(id);
    if (!j) continue;
    const src = sourceJourneys.get(id);
    const task = outcomeTasks.get(id);
    if (!src) err(`${id}: not in remaining-work.json journeys[]`);
    if (!task) {
      err(`${id}: no media.dev.outcome-* task with journeyId ${id}`);
    } else if (j.taskId !== task.id) {
      err(`${id}: taskId ${j.taskId} does not match ${task.id}`);
    }
    if (task && j.taskState !== task.state) err(`${id}: taskState ${j.taskState} does not match source ${task.state}`);

    const evidence = [task?.verificationEvidence, task?.progress]
      .filter((value) => typeof value === 'string' && value.trim().length > 0)
      .join('\n');
    const list = Array.isArray(j.classes) ? j.classes : [];
    const methodSelectors = Array.isArray(j.testMethods) ? j.testMethods : [];
    if (j.requiresVerifiedLicenseCatalog !== undefined
      && typeof j.requiresVerifiedLicenseCatalog !== 'boolean') {
      err(`${id}: requiresVerifiedLicenseCatalog must be boolean when present`);
    }
    if (new Set(list).size !== list.length) err(`${id}: duplicate class entries`);

    for (const fqcn of list) {
      if (typeof fqcn !== 'string' || !JAVA_CLASS_NAME.test(fqcn)) {
        err(`${id}: invalid Java class selector ${String(fqcn)}`);
        continue;
      }
      referenced.add(fqcn);
      const info = classes[fqcn];
      if (!info) {
        err(`${id}: class ${fqcn} has no entry in classes{}`);
        continue;
      }
      const simple = fqcn.slice(fqcn.lastIndexOf('.') + 1);
      const expectedFile = join(TEST_ROOT, ...fqcn.split('.').slice(0, -1), `${simple}.java`);
      if (info.file !== expectedFile) {
        err(`${fqcn}: file ${info.file} does not match package path ${expectedFile}`);
        continue;
      }
      const abs = join(repoRoot, info.file);
      if (!existsSync(abs)) {
        err(`${id}: class file missing: ${info.file}`);
        continue;
      }
      let src;
      try {
        src = readFileSync(abs, 'utf8');
      } catch {
        err(`${id}: class file unreadable: ${info.file}`);
        continue;
      }
      classSources.set(fqcn, src);
      if (!new RegExp(`\\bclass\\s+${escapeRegExp(simple)}(?![\\w$])`).test(src)) err(`${fqcn}: no class declaration in ${info.file}`);
      if (!/@Tag\("integration"\)/.test(src)) err(`${fqcn}: not @Tag("integration"), Gradle would skip it`);
      if (isClassDisabled(src, simple)) err(`${fqcn}: is @Disabled, Gradle would skip it`);
      if (!hasRunnableTestMethod(src, simple)) {
        err(`${fqcn}: has no active JUnit test method, Gradle would select no runnable tests`);
      }
      if (!new RegExp(`(?<![\\w$])${escapeRegExp(simple)}(?![\\w$])`).test(evidence)) {
        err(`${id}: ${simple} is listed but ${id} evidence in ${task?.id ?? '(none)'} does not mention it`);
      }
    }

    if (j.testMethods !== undefined && !Array.isArray(j.testMethods)) {
      err(`${id}: testMethods must be an array when present`);
    }
    const seenMethods = new Set();
    for (const selector of methodSelectors) {
      if (!selector || typeof selector.class !== 'string' || typeof selector.method !== 'string') {
        err(`${id}: testMethods entries require class and method strings`);
        continue;
      }
      if (!JAVA_CLASS_NAME.test(selector.class) || !JAVA_IDENTIFIER.test(selector.method)) {
        err(`${id}: invalid Java method selector ${selector.class}.${selector.method}`);
        continue;
      }
      if (!list.includes(selector.class)) {
        err(`${id}: method selector class ${selector.class} is not in classes[]`);
        continue;
      }
      const methodKey = `${selector.class}.${selector.method}`;
      if (seenMethods.has(methodKey)) err(`${id}: duplicate method selector ${methodKey}`);
      seenMethods.add(methodKey);
      const src = classSources.get(selector.class);
      if (src === undefined) continue;
      const simple = selector.class.slice(selector.class.lastIndexOf('.') + 1);
      if (!hasRunnableTestMethod(src, simple, selector.method)) {
        err(`${id}: method selector ${selector.class}.${selector.method} is not an active JUnit test`);
      }
    }

    const validMethodSelectors = methodSelectors.filter((selector) =>
      selector && typeof selector.class === 'string' && typeof selector.method === 'string');
    // Validate every override before computing the union. Array.some stops at
    // the first true value, which otherwise hides malformed later selectors.
    for (const selector of validMethodSelectors) {
      for (const key of ['needsLocalModel', 'needsChromium', 'needsNode', 'needsFfmpeg']) {
        if (selector[key] !== undefined && typeof selector[key] !== 'boolean') {
          err(`${id}: ${key} method requirement must be boolean (${selector.class}.${selector.method})`);
        }
      }
    }
    const exactSelectors = validMethodSelectors.length > 0
      ? validMethodSelectors.map(({ class: fqcn, method }) => `${fqcn}.${method}`)
      : list;

    // A class can contain methods with different runtime requirements. When a
    // journey selects exact methods, method-level flags override class defaults;
    // class selectors continue to use the class-level requirements.
    const selectedRequirement = (selector, key) => {
      const methodValue = selector?.[key];
      return methodValue ?? classes[selector.class]?.[key] ?? false;
    };
    const expectOr = (key) => validMethodSelectors.length > 0
      ? validMethodSelectors.some((selector) => selectedRequirement(selector, key))
      : list.some((c) => classes[c]?.[key]);
    if (list.length > 0) {
      for (const [jKey, cKey] of [
        ['needsLocalModel', 'needsLocalModel'],
        ['needsChromium', 'needsChromium'],
        ['needsNode', 'needsNode'],
        ['needsFfmpeg', 'needsFfmpeg'],
      ]) {
        if (j[jKey] !== expectOr(cKey)) err(`${id}: ${jKey} is ${j[jKey]}, selected methods say ${expectOr(cKey)}`);
      }
      if (j.cpuOnly !== !j.needsLocalModel) err(`${id}: cpuOnly must equal !needsLocalModel`);
    }
    if (j.runnable !== list.length > 0) err(`${id}: runnable must be ${list.length > 0}`);
    if (j.selectorCount !== exactSelectors.length) {
      err(`${id}: selectorCount ${j.selectorCount} != ${exactSelectors.length}`);
    }
    if (list.length === 0 && j.evidenceEmpty !== true && !evidence.trim()) {
      err(`${id}: empty classes but evidenceEmpty is not true`);
    }
    for (const n of j.evidenceNamesNotInIntegrationTree ?? []) {
      if (list.some((c) => c.endsWith(`.${n}`))) err(`${id}: ${n} is both listed and outside the tree`);
    }
    selectors.set(id, exactSelectors);
  }

  for (const fqcn of Object.keys(classes)) {
    if (!referenced.has(fqcn)) err(`classes{} entry ${fqcn} is not used by any journey`);
  }

  // Derived selector sets.
  const cpu = new Set();
  const all = new Set();
  for (const id of JOURNEY_IDS) {
    const j = byId.get(id);
    if (!j || !j.runnable) continue;
    for (const c of selectors.get(id)) all.add(c);
    if (j.cpuOnly) for (const c of selectors.get(id)) cpu.add(c);
  }
  selectors.set('cpu-only', [...cpu].sort());
  selectors.set('all', [...all].sort());

  return { errors, journeys: byId, selectors };
}

function isClassDisabled(source, simpleName) {
  const declaration = new RegExp(`\\bclass\\s+${escapeRegExp(simpleName)}(?![\\w$])`).exec(source);
  if (!declaration) return false;
  const declarationLineStart = source.lastIndexOf('\n', declaration.index - 1) + 1;
  const declarationLinePrefix = source.slice(declarationLineStart, declaration.index);
  if (hasDisabledAnnotation(declarationLinePrefix)) return true;
  const precedingLines = source.slice(0, declarationLineStart).split(/\r?\n/u);
  for (let index = precedingLines.length - 1; index >= 0; index--) {
    const line = precedingLines[index].trim();
    if (!line || line.startsWith('//') || line.startsWith('/*') || line.startsWith('*') || line.endsWith('*/')) continue;
    if (line.startsWith('@')) {
      if (hasDisabledAnnotation(line)) return true;
      continue;
    }
    break;
  }
  return false;
}

function hasDisabledAnnotation(annotationChain) {
  const withoutStrings = annotationChain.replace(/"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/gu, '');
  return /@Disabled\b/u.test(withoutStrings);
}

function hasRunnableTestMethod(source, simpleName, expectedMethod = null) {
  const withoutCommentsOrStrings = source.replace(
    /\/\*[\s\S]*?\*\/|\/\/[^\r\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/gu,
    (match) => match.replace(/[^\r\n]/gu, ' '),
  );
  const classDeclaration = new RegExp(`\\bclass\\s+${escapeRegExp(simpleName)}(?![\\w$])`).exec(withoutCommentsOrStrings);
  if (!classDeclaration) return false;

  const bodyStart = withoutCommentsOrStrings.indexOf('{', classDeclaration.index + classDeclaration[0].length);
  if (bodyStart < 0) return false;
  let depth = 0;
  let bodyEnd = -1;
  for (let index = bodyStart; index < withoutCommentsOrStrings.length; index++) {
    if (withoutCommentsOrStrings[index] === '{') depth++;
    if (withoutCommentsOrStrings[index] === '}' && --depth === 0) {
      bodyEnd = index;
      break;
    }
  }
  if (bodyEnd < 0) return false;

  const body = withoutCommentsOrStrings.slice(bodyStart + 1, bodyEnd);
  const annotation = /@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/gu;
  let match;
  while ((match = annotation.exec(body)) !== null) {
    const nextAnnotation = annotation.lastIndex;
    const nextTest = annotation.exec(body);
    annotation.lastIndex = nextAnnotation;
    const declarationEnd = nextTest?.index ?? body.length;
    const candidate = body.slice(match.index, declarationEnd);
    // JUnit methods in this tree use void or a concrete/generic return type.
    // Limit the check to the annotation block so helper calls in the method
    // body cannot make a selector appear runnable.
    const declaration = /\b(?:void|[A-Za-z_$][\w$.[\]<>?,]*)\s+([A-Za-z_$][\w$]*)\s*\(/u.exec(candidate);
    if (!declaration) continue;
    if (expectedMethod !== null && declaration[1] !== expectedMethod) continue;

    const previousMethodEnd = body.lastIndexOf('}', match.index);
    const annotationsAndDeclaration = body.slice(previousMethodEnd + 1, match.index + declaration.index + declaration[0].length);
    if (!hasDisabledAnnotation(annotationsAndDeclaration)) return true;
  }
  return false;
}

/** Gradle --tests arguments for each class or exact method selector. */
export function testArgs(fqcns) {
  return fqcns.flatMap((c) => ['--tests', c]);
}

export function gradleCommand(fqcns) {
  return [
    './gradlew',
    ...GRADLE_P_FLAGS,
    `${GRADLE_PROJECT}:test`,
    ...testArgs(fqcns),
  ].join(' ');
}

/** Formats a validated selector choice without starting a child process. */
export function formatSelection(selectors, selection, { command = false } = {}) {
  const key = selection.toUpperCase() === 'CPU-ONLY' ? 'cpu-only'
    : selection.toUpperCase() === 'ALL' ? 'all' : selection.toUpperCase();
  if (!selectors.has(key)) {
    return {
      exitCode: 2,
      stdout: '',
      stderr: `unknown selection ${selection}; use J-01..J-30, cpu-only or all`,
    };
  }
  const list = selectors.get(key);
  if (list.length === 0) {
    return {
      exitCode: 3,
      stdout: '',
      stderr: `${key} has no integration test selectors named in its evidence; nothing to run`,
    };
  }
  return {
    exitCode: 0,
    stdout: command ? gradleCommand(list) : testArgs(list).join(' '),
    stderr: '',
  };
}

/** Formats the validated execution metadata consumed by the managed local runner. */
export function formatJourneyMetadata(journey, testSelectors) {
  if (!journey || !Array.isArray(testSelectors) || testSelectors.length === 0) {
    return { exitCode: 3, stdout: '', stderr: 'journey has no validated test selectors' };
  }
  return {
    exitCode: 0,
    stdout: JSON.stringify({
      journeyId: journey.id,
      testSelectors,
      requirements: {
        needsLocalModel: journey.needsLocalModel,
        needsChromium: journey.needsChromium,
        needsNode: journey.needsNode,
        needsFfmpeg: journey.needsFfmpeg,
        requiresVerifiedLicenseCatalog: journey.requiresVerifiedLicenseCatalog === true,
      },
    }),
    stderr: '',
  };
}

/** Read-only task projection; no historical evidence, selector execution or readiness promotion. */
export function projectOpenTasks(remaining) {
  const byId = new Map(remaining.tasks.map((task) => [task.id, task]));
  const dependencies = (task) => new Set([...(task.requires ?? []), ...(task.integrationPrerequisites ?? [])]);
  return remaining.tasks.filter((task) => task.state === 'OPEN').map((task) => {
    const first = (task.progress ?? '').split(/\r?\n/u, 1)[0];
    const direct = dependencies(task);
    // A scoped engineering pass can still have open prerequisites for installed acceptance.
    const seen = new Set([task.id]);
    const indirect = [];
    function visit(id) {
      if (seen.has(id)) return;
      seen.add(id);
      const predecessor = byId.get(id);
      if (!predecessor) throw new Error(`${task.id} has an unknown prerequisite: ${id}`);
      if (predecessor.state === 'OPEN' && !direct.has(id)) indirect.push(id);
      for (const child of dependencies(predecessor)) visit(child);
    }
    for (const id of direct) visit(id);
    return {
      id: task.id,
      group: task.group,
      where: task.where ?? [],
      readiness: task.workStartReadiness ?? null,
      startApproval: task.startApproval ?? null,
      externalRightsAndQualifiedEffectsNotImplied: task.externalRightsAndQualifiedEffectsNotImplied === true,
      openPredecessors: [...direct].filter((id) => byId.get(id).state === 'OPEN'),
      indirectOpenPredecessors: indirect,
      nextAction: first.startsWith('NEXT: ') ? first.slice(6) : null,
    };
  });
}

function main(argv) {
  if (argv.includes('--batch-json')) {
    const selections = argv.slice(1);
    if (argv[0] !== '--batch-json' || selections.length < 2
      || new Set(selections).size !== selections.length
      || selections.some((id) => !JOURNEY_IDS.includes(id))) {
      console.error('--batch-json requires distinct J-01..J-30 journey IDs');
      process.exit(2);
    }
    const manifest = JSON.parse(readFileSync(DEFAULT_MANIFEST, 'utf8'));
    const remaining = JSON.parse(readFileSync(DEFAULT_REMAINING, 'utf8'));
    const { errors, selectors, journeys } = validateManifest(manifest, { remaining });
    if (errors.length) {
      for (const error of errors) console.error(`FAIL ${error}`);
      process.exit(1);
    }
    const plans = [];
    for (const id of selections) {
      const result = formatJourneyMetadata(journeys.get(id), selectors.get(id));
      if (result.exitCode !== 0) {
        console.error(result.stderr);
        process.exit(result.exitCode);
      }
      plans.push(JSON.parse(result.stdout));
    }
    console.log(JSON.stringify(plans));
    return;
  }
  if (argv.includes('--open-tasks')) {
    if (argv.length !== 1) {
      console.error('--open-tasks cannot be combined with selector arguments');
      process.exit(2);
    }
    const remaining = JSON.parse(readFileSync(DEFAULT_REMAINING, 'utf8'));
    console.log(JSON.stringify(projectOpenTasks(remaining), null, 2));
    return;
  }
  const printIdx = argv.indexOf('--print');
  const print = printIdx >= 0 ? argv[printIdx + 1] : undefined;
  const command = argv.includes('--command');
  const jsonOutput = argv.includes('--json');
  const manifestPath = DEFAULT_MANIFEST;
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
  const remaining = JSON.parse(readFileSync(DEFAULT_REMAINING, 'utf8'));
  const { errors, selectors, journeys } = validateManifest(manifest, { remaining });

  if (errors.length > 0) {
    for (const e of errors) console.error(`FAIL ${e}`);
    console.error(`${errors.length} problem(s)`);
    process.exit(1);
  }

  if (print) {
    if (jsonOutput) {
      const id = print.toUpperCase();
      if (!JOURNEY_IDS.includes(id)) {
        console.error(`unknown journey ${print}; JSON output requires J-01..J-30`);
        process.exit(2);
      }
      const result = formatJourneyMetadata(journeys.get(id), selectors.get(id));
      if (result.exitCode !== 0) {
        console.error(result.stderr);
        process.exit(result.exitCode);
      }
      console.log(result.stdout);
      return;
    }
    const result = formatSelection(selectors, print, { command });
    if (result.exitCode !== 0) {
      console.error(result.stderr);
      process.exit(result.exitCode);
    }
    console.log(result.stdout);
    return;
  }

  const runnable = JOURNEY_IDS.filter((id) => journeys.get(id).runnable).length;
  console.log(`OK ${JOURNEY_IDS.length} journeys, ${runnable} runnable, ${selectors.get('all').length} distinct test selectors, ${selectors.get('cpu-only').length} cpu-only selectors`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2));
}
