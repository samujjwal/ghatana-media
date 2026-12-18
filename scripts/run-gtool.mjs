#!/usr/bin/env node
/**
 * `pnpm gtool <args>` launcher for Media.
 *
 * Resolves @ghatana/gtool deterministically and offline:
 *   1. INSTALLED_ARTIFACT - node_modules/@ghatana/gtool;
 *   2. DEVELOPMENT_ROOT   - GHATANA_LIFECYCLE_DEV_ROOT;
 *   3. SIBLING_CHECKOUT   - ../ghatana-lifecycle.
 * Each candidate must have the expected package identity. Media is a protected
 * external consumer: Lifecycle admits it only through the signed route and
 * forbids the development admission pins, so none are ever sent and any
 * inherited ones are removed. Release, qualification and certification
 * operations are refused when the resolved gtool is a development checkout.
 * `--print-resolution` reports the resolution without running gtool.
 */
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const GTOOL_PACKAGE = '@ghatana/gtool';
const LIFECYCLE_PACKAGE = '@ghatana/lifecycle';
const DEV_ROOT_VARIABLE = 'GHATANA_LIFECYCLE_DEV_ROOT';
const FORBIDDEN_ENVIRONMENT = /^(?:GHATANA_TOOLS_RESOLUTION_MODE|GHATANA_CONSUMER_(?:ADMISSION_ROOT|SOURCE_SNAPSHOT_.+))$/u;

const readManifest = (directory) => {
  try { return JSON.parse(fs.readFileSync(path.join(directory, 'package.json'), 'utf8')); } catch { return null; }
};

export function isReleaseOperation(argv) {
  const values = argv.map(String);
  return values.some((value) => /^(?:release|qualify|qualification|verify-release|certify|certification)(?:$|[-:])/iu.test(value)
    || /^--(?:release|qualif(?:ication)?|certif(?:y|ication)?)(?:$|=)/iu.test(value))
    || values.some((value, index) => /^--profile$/iu.test(value) && /^(?:release|qualif(?:ication)?|certif(?:y|ication)?)$/iu.test(values[index + 1] ?? ''));
}

function verifyGtoolPackage(packageRoot) {
  const manifest = readManifest(packageRoot);
  if (!manifest) throw new Error(`no package.json at ${packageRoot}`);
  if (manifest.name !== GTOOL_PACKAGE) throw new Error(`identity ${manifest.name ?? '<unnamed>'} is not ${GTOOL_PACKAGE} at ${packageRoot}`);
  const relative = typeof manifest.bin === 'string' ? manifest.bin : manifest.bin?.gtool;
  if (!relative) throw new Error(`${packageRoot} declares no gtool bin`);
  const bin = path.resolve(packageRoot, relative);
  const escape = path.relative(packageRoot, bin);
  if (escape.startsWith('..') || path.isAbsolute(escape)) throw new Error(`bin ${relative} escapes ${packageRoot}`);
  if (!fs.statSync(bin, { throwIfNoEntry: false })?.isFile()) throw new Error(`bin ${relative} is missing in ${packageRoot}`);
  return { bin, version: manifest.version };
}

function verifyLifecycleCheckout(lifecycleRoot) {
  const manifest = readManifest(lifecycleRoot);
  if (manifest?.name !== LIFECYCLE_PACKAGE) throw new Error(`${lifecycleRoot} is not a ${LIFECYCLE_PACKAGE} checkout`);
  return { ...verifyGtoolPackage(path.join(lifecycleRoot, 'tools', 'gtool')), packageRoot: path.join(lifecycleRoot, 'tools', 'gtool') };
}

export function resolveGtool({ rootDir = ROOT, env = process.env } = {}) {
  const attempts = [];
  try {
    const packageRoot = path.join(rootDir, 'node_modules', ...GTOOL_PACKAGE.split('/'));
    const { bin, version } = verifyGtoolPackage(packageRoot);
    return { status: 'RESOLVED', resolutionMode: 'INSTALLED_ARTIFACT', development: false, packageRoot, bin, version };
  } catch (error) {
    attempts.push({ resolutionMode: 'INSTALLED_ARTIFACT', reason: error.message });
  }
  const candidates = [];
  if (env[DEV_ROOT_VARIABLE]) candidates.push(['DEVELOPMENT_ROOT', path.resolve(env[DEV_ROOT_VARIABLE])]);
  candidates.push(['SIBLING_CHECKOUT', path.resolve(rootDir, '..', 'ghatana-lifecycle')]);
  for (const [resolutionMode, lifecycleRoot] of candidates) {
    try {
      const { bin, version, packageRoot } = verifyLifecycleCheckout(lifecycleRoot);
      return { status: 'RESOLVED', resolutionMode, development: true, lifecycleRoot, packageRoot, bin, version };
    } catch (error) {
      attempts.push({ resolutionMode, reason: error.message });
    }
  }
  return {
    status: 'UNRESOLVED',
    reasonCode: 'GTOOL_UNRESOLVED',
    attempts,
    remediation: `Install @ghatana/gtool, set ${DEV_ROOT_VARIABLE} to a ghatana-lifecycle checkout, or place one at ../ghatana-lifecycle.`,
  };
}

export function childEnvironment(env = process.env) {
  return Object.fromEntries(Object.entries(env).filter(([name]) => !FORBIDDEN_ENVIRONMENT.test(name)));
}

export function main(argv = process.argv.slice(2), { rootDir = ROOT, env = process.env } = {}) {
  const resolution = resolveGtool({ rootDir, env });
  if (argv[0] === '--print-resolution') {
    process.stdout.write(`${JSON.stringify(resolution, null, 2)}\n`);
    return resolution.status === 'RESOLVED' ? 0 : 1;
  }
  if (resolution.status !== 'RESOLVED') {
    process.stderr.write(`${JSON.stringify(resolution, null, 2)}\n`);
    return 1;
  }
  if (resolution.development && isReleaseOperation(argv)) {
    process.stderr.write(`${JSON.stringify({
      status: 'RELEASE_TOOLING_REQUIRED',
      reasonCode: 'DEVELOPMENT_SOURCE_CANNOT_SATISFY_RELEASE_POLICY',
      resolutionMode: resolution.resolutionMode,
      message: 'Release, qualification and certification operations require the installed release gtool, not a Lifecycle development checkout.',
    }, null, 2)}\n`);
    return 2;
  }
  const result = spawnSync(process.execPath, [resolution.bin, ...argv], { stdio: 'inherit', env: childEnvironment(env), cwd: rootDir });
  if (result.error) {
    process.stderr.write(`GTOOL_EXEC_FAILED: ${result.error.message}\n`);
    return 2;
  }
  if (result.signal) return 2;
  return result.status ?? 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) process.exitCode = main();
