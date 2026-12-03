import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';

import {
  currentGradleReportCounts,
  gradleJavaExecutable,
  preflightGradleJvm,
  reportSnapshot,
  validateGradleJavaVersion,
} from './run-selected-backend-suite.mjs';

const REPORTING_TASK = ':services:media:libs:common:test';
const REPORTING_COMMAND = { command: './gradlew', args: [REPORTING_TASK] };
const REPORT_XML = '<testsuite name="fixture" tests="2" failures="0" errors="0" skipped="1"></testsuite>';

function withGradleReport(run) {
  const root = mkdtempSync(path.join(tmpdir(), 'media-selected-suite-'));
  const report = path.join(root, 'libs', 'common', 'build', 'test-results', 'test', 'TEST-fixture.xml');
  mkdirSync(path.dirname(report), { recursive: true });
  try {
    run({ root, report });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test('Gradle JVM selection follows JAVA_HOME before PATH', () => {
  assert.equal(gradleJavaExecutable('/opt/temurin-27', 'linux'), '/opt/temurin-27/bin/java');
  assert.equal(gradleJavaExecutable('', 'linux'), 'java');
});

test('Gradle JVM preflight accepts Java 27 and later', () => {
  assert.equal(validateGradleJavaVersion('openjdk version "27.0.1" 2026-09-15'), 27);
  assert.equal(validateGradleJavaVersion('openjdk version "28-ea" 2027-03-16'), 28);
  assert.equal(validateGradleJavaVersion('openjdk 27.0.1 2026-09-15'), 27);
});

test('Gradle target preflight probes the selected JAVA_HOME executable', () => {
  const observed = [];
  const major = preflightGradleJvm(
    [{ commands: [{ command: './gradlew', args: [] }] }],
    {
      javaHome: '/opt/temurin-27',
      platform: 'linux',
      versionProbe: (java) => {
        observed.push(java);
        return { status: 0, stderr: 'openjdk version "27.0.1" 2026-09-15' };
      },
    },
  );
  assert.equal(major, 27);
  assert.deepEqual(observed, ['/opt/temurin-27/bin/java']);
});

test('Gradle target preflight skips non-Gradle selectors', () => {
  assert.equal(preflightGradleJvm(
    [{ commands: [{ command: 'pnpm', args: ['test'] }] }],
    { versionProbe: () => assert.fail('Java must not be probed for a Node-only selector') },
  ), null);
});

test('Gradle JVM preflight rejects older or unidentifiable Java versions', () => {
  assert.throws(
    () => validateGradleJavaVersion('openjdk version "21.0.13.1" 2025-10-21'),
    /JDK 27 or higher; detected Java 21/,
  );
  assert.throws(
    () => validateGradleJavaVersion('not a Java version'),
    /JDK 27 or higher; could not determine/,
  );
});

test('Gradle report reuse requires UP-TO-DATE for the exact task and an unchanged report', () => {
  withGradleReport(({ root, report }) => {
    writeFileSync(report, REPORT_XML);
    const before = reportSnapshot([report]);
    const evidence = currentGradleReportCounts(
      REPORTING_COMMAND,
      root,
      before,
      `> Task ${REPORTING_TASK} UP-TO-DATE`,
    );
    assert.deepEqual(evidence, {
      counts: { tests: 2, passed: 1, failed: 0, skipped: 1 },
      kind: 'GRADLE_REUSED_REPORTS',
    });
  });
});

test('Gradle FROM-CACHE reports may be reused but unrelated task output may not', () => {
  withGradleReport(({ root, report }) => {
    writeFileSync(report, REPORT_XML);
    const before = reportSnapshot([report]);
    const cached = currentGradleReportCounts(
      REPORTING_COMMAND,
      root,
      before,
      `> Task ${REPORTING_TASK} FROM-CACHE`,
    );
    const unrelated = currentGradleReportCounts(
      REPORTING_COMMAND,
      root,
      before,
      '> Task :services:media:libs:other:test UP-TO-DATE',
    );
    assert.equal(cached.kind, 'GRADLE_REUSED_REPORTS');
    assert.deepEqual(cached.counts, { tests: 2, passed: 1, failed: 0, skipped: 1 });
    assert.deepEqual(unrelated, { counts: null, kind: null });
  });
});

test('Changed JUnit reports are counted without reusing an unchanged report', () => {
  withGradleReport(({ root, report }) => {
    const before = reportSnapshot([report]);
    writeFileSync(report, REPORT_XML);
    const evidence = currentGradleReportCounts(REPORTING_COMMAND, root, before, `> Task ${REPORTING_TASK}`);
    assert.deepEqual(evidence, {
      counts: { tests: 2, passed: 1, failed: 0, skipped: 1 },
      kind: 'FRESH_REPORTS',
    });
  });
});
