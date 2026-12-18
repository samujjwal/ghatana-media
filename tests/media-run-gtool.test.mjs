import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { childEnvironment, isReleaseOperation, resolveGtool } from '../scripts/run-gtool.mjs';

const launcherSource = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../scripts/run-gtool.mjs');
const write = (file, content) => { fs.mkdirSync(path.dirname(file), { recursive: true }); fs.writeFileSync(file, content); };

function workspace() {
  const parent = fs.mkdtempSync(path.join(process.env.TMPDIR ?? os.tmpdir(), 'media-gtool-'));
  const media = path.join(parent, 'ghatana-media');
  write(path.join(media, 'package.json'), '{"name":"media-fixture"}');
  write(path.join(media, 'scripts/run-gtool.mjs'), fs.readFileSync(launcherSource, 'utf8'));
  return { parent, media };
}
function lifecycle(directory, { lifecycleName = '@ghatana/lifecycle', gtoolName = '@ghatana/gtool' } = {}) {
  write(path.join(directory, 'package.json'), JSON.stringify({ name: lifecycleName }));
  write(path.join(directory, 'tools/gtool/package.json'), JSON.stringify({ name: gtoolName, version: '1.2.3', bin: { gtool: './bin/gtool.mjs' } }));
  write(path.join(directory, 'tools/gtool/bin/gtool.mjs'), `
    const pins = Object.keys(process.env).filter((name) => /^GHATANA_(TOOLS_RESOLUTION_MODE|CONSUMER_)/u.test(name));
    console.log(JSON.stringify({ argv: process.argv.slice(2), cwd: process.cwd(), pins }));
    process.exit(Number(process.env.FIXTURE_EXIT ?? 0));
  `);
}
const run = (media, args, env = {}) => spawnSync(process.execPath, [path.join(media, 'scripts/run-gtool.mjs'), ...args], { cwd: media, env: { PATH: process.env.PATH, ...env }, encoding: 'utf8' });

test('release-class operations are recognised', () => {
  for (const argv of [['release'], ['qualify', '--x'], ['--release'], ['closure', '--profile', 'release'], ['certify']]) assert.equal(isReleaseOperation(argv), true, argv.join(' '));
  for (const argv of [['--help'], ['requirements'], ['test', '--explain'], ['closure', 'validate']]) assert.equal(isReleaseOperation(argv), false, argv.join(' '));
});

test('inherited development admission pins are removed from the child environment', () => {
  const env = childEnvironment({ KEEP: '1', GHATANA_TOOLS_RESOLUTION_MODE: 'COMPOSITE_SOURCE', GHATANA_CONSUMER_ADMISSION_ROOT: '/x', GHATANA_CONSUMER_SOURCE_SNAPSHOT_MANIFEST_SHA: 'a' });
  assert.deepEqual(env, { KEEP: '1' });
});

test('sibling checkout is resolved, arguments and exit code pass through, and no pins are sent', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'));
  const result = run(media, ['test', '--explain'], { FIXTURE_EXIT: '7', GHATANA_TOOLS_RESOLUTION_MODE: 'COMPOSITE_SOURCE' });
  assert.equal(result.status, 7);
  const seen = JSON.parse(result.stdout);
  assert.deepEqual(seen.argv, ['test', '--explain']);
  assert.equal(fs.realpathSync(seen.cwd), fs.realpathSync(media));
  assert.deepEqual(seen.pins, []);
});

test('GHATANA_LIFECYCLE_DEV_ROOT outranks the sibling checkout', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'));
  lifecycle(path.join(parent, 'other'));
  const resolved = resolveGtool({ rootDir: media, env: { GHATANA_LIFECYCLE_DEV_ROOT: path.join(parent, 'other') } });
  assert.equal(resolved.resolutionMode, 'DEVELOPMENT_ROOT');
  assert.equal(resolved.lifecycleRoot, path.join(parent, 'other'));
});

test('installed artifact outranks development roots and is not treated as development', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'));
  write(path.join(media, 'node_modules/@ghatana/gtool/package.json'), JSON.stringify({ name: '@ghatana/gtool', version: '9.9.9', bin: 'bin/gtool.mjs' }));
  write(path.join(media, 'node_modules/@ghatana/gtool/bin/gtool.mjs'), 'console.log("installed")');
  const resolved = resolveGtool({ rootDir: media, env: {} });
  assert.equal(resolved.resolutionMode, 'INSTALLED_ARTIFACT');
  assert.equal(resolved.development, false);
  const result = run(media, ['release']);
  assert.equal(result.status, 0);
  assert.match(result.stdout, /installed/u);
});

test('release operations are refused in development mode before gtool runs', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'));
  const result = run(media, ['qualify']);
  assert.equal(result.status, 2);
  assert.equal(result.stdout, '');
  assert.equal(JSON.parse(result.stderr).reasonCode, 'DEVELOPMENT_SOURCE_CANNOT_SATISFY_RELEASE_POLICY');
});

test('wrong package identity is rejected and reported as unresolved', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'), { gtoolName: '@evil/gtool' });
  const result = run(media, ['--help']);
  assert.equal(result.status, 1);
  const report = JSON.parse(result.stderr);
  assert.equal(report.reasonCode, 'GTOOL_UNRESOLVED');
  assert.match(JSON.stringify(report.attempts), /identity @evil\/gtool/u);
  const other = workspace();
  lifecycle(path.join(other.parent, 'ghatana-lifecycle'), { lifecycleName: 'not-lifecycle' });
  assert.equal(run(other.media, ['--help']).status, 1);
});

test('--print-resolution reports the origin without running gtool', () => {
  const { parent, media } = workspace();
  lifecycle(path.join(parent, 'ghatana-lifecycle'));
  const result = run(media, ['--print-resolution']);
  assert.equal(result.status, 0);
  assert.equal(JSON.parse(result.stdout).resolutionMode, 'SIBLING_CHECKOUT');
});
