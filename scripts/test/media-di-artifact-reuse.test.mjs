import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { reuseDocumentIntelligence, verifiedDocumentIntelligence } from '../lib/media-di-artifact-reuse.mjs';
import { MANIFEST_NAME, SCHEMA, fileEntry, fingerprintOf, sha256Hex } from '../lib/media-install-set.mjs';

const version = '0.1.0-SNAPSHOT';
const fingerprint = 'sha256:' + 'a'.repeat(64);

function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'media-di-reuse-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const prior = path.join(root, 'prior');
  const destination = path.join(root, 'next');
  const groupId = 'dev.ghatana.documentintelligence';
  const artifactId = 'document-intelligence-java-client';
  const dir = `${groupId.replaceAll('.', '/')}/${artifactId}/${version}`;
  const base = `${artifactId}-${version}`;
  mkdirSync(path.join(prior, dir), { recursive: true });
  const write = (relative, value) => writeFileSync(path.join(prior, relative), value);
  write(`${dir}/${base}.jar`, 'PKbinary');
  write(`${dir}/${base}-sources.jar`, 'PKsources');
  write(`${dir}/${base}.pom`, `<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>${groupId}</groupId><artifactId>${artifactId}</artifactId><version>${version}</version></project>`);
  write(`${dir}/${base}.module`, JSON.stringify({ component: { group: groupId, module: artifactId, version } }));
  const files = ['.jar', '-sources.jar', '.pom', '.module'].map((suffix) => fileEntry(prior, `${dir}/${base}${suffix}`));
  for (const f of files) write(f.path + '.sha256', `${f.sha256}  ${f.name}\n`);
  const manifest = { schemaVersion: SCHEMA, mediaVersion: version,
    source: { externalComponents: { documentIntelligenceJavaClient: { repository: 'samujjwal/ghatana',
      path: 'services/document-intelligence/clients/java', sourceTreeFingerprint: fingerprint,
      commit: 'c'.repeat(40), uncommittedChanges: true } } },
    mavenArtifacts: [{ groupId, artifactId, version, files }], npmPackages: [],
    providerAdmission: { 'security-scanner': 'NOT_ADMITTED: fixture',
      'document-intelligence': 'NOT_ADMITTED: fixture', 'media-stt': 'NOT_ADMITTED: fixture' } };
  manifest.manifestFingerprint = fingerprintOf(manifest);
  const raw = JSON.stringify(manifest);
  write(MANIFEST_NAME, raw);
  write(MANIFEST_NAME + '.sha256', `${sha256Hex(raw)}  ${MANIFEST_NAME}\n`);
  return { prior, destination, files, write, manifest };
}

test('copies only the exact verified DI artifacts for an unchanged source', (t) => {
  const { prior, destination, files, manifest } = fixture(t);
  assert.ok(verifiedDocumentIntelligence(prior, fingerprint));
  assert.deepEqual(reuseDocumentIntelligence(prior, destination, fingerprint),
    manifest.source.externalComponents.documentIntelligenceJavaClient);
  for (const f of files) assert.deepEqual(readFileSync(path.join(destination, f.path)), readFileSync(path.join(prior, f.path)));
  assert.throws(() => readFileSync(path.join(destination, MANIFEST_NAME)));
});

test('changed source or missing prior set refuses reuse without writing', (t) => {
  const { prior, destination } = fixture(t);
  assert.equal(reuseDocumentIntelligence(prior, destination, 'sha256:' + 'b'.repeat(64)), null);
  assert.equal(verifiedDocumentIntelligence(path.join(prior, 'missing'), fingerprint), null);
  assert.throws(() => readFileSync(destination));
});

test('artifact, sidecar and manifest tampering all refuse reuse', (t) => {
  for (const kind of ['artifact', 'sidecar', 'manifest', 'manifest-sidecar']) {
    const { prior, destination, files, write } = fixture(t);
    if (kind === 'artifact') write(files[0].path, 'PKmodified');
    if (kind === 'sidecar') write(files[0].path + '.sha256', 'incorrect');
    if (kind === 'manifest') write(MANIFEST_NAME, '{}');
    if (kind === 'manifest-sidecar') write(MANIFEST_NAME + '.sha256', 'incorrect');
    assert.equal(reuseDocumentIntelligence(prior, destination, fingerprint), null, kind);
  }
});

test('refuses missing or malformed original DI provenance even when the manifest is resealed', (t) => {
  for (const [key, value] of [['commit', undefined], ['commit', 'not-a-commit'], ['uncommittedChanges', undefined],
    ['uncommittedChanges', 'false']]) {
    const { prior, destination, manifest, write } = fixture(t);
    manifest.source.externalComponents.documentIntelligenceJavaClient[key] = value;
    manifest.manifestFingerprint = fingerprintOf(manifest);
    const raw = JSON.stringify(manifest);
    write(MANIFEST_NAME, raw);
    write(MANIFEST_NAME + '.sha256', `${sha256Hex(raw)}  ${MANIFEST_NAME}\n`);
    assert.equal(reuseDocumentIntelligence(prior, destination, fingerprint), null);
    assert.throws(() => readFileSync(destination));
  }
});

test('symlinked artifacts and duplicate coordinates cannot be reused', (t) => {
  const { prior, files, write, manifest } = fixture(t);
  const file = path.join(prior, files[0].path);
  rmSync(file);
  symlinkSync(path.join(prior, files[1].path), file);
  assert.equal(verifiedDocumentIntelligence(prior, fingerprint), null);
  const duplicate = fixture(t);
  duplicate.manifest.mavenArtifacts.push(duplicate.manifest.mavenArtifacts[0]);
  duplicate.manifest.manifestFingerprint = fingerprintOf(duplicate.manifest);
  const raw = JSON.stringify(duplicate.manifest);
  duplicate.write(MANIFEST_NAME, raw);
  duplicate.write(MANIFEST_NAME + '.sha256', `${sha256Hex(raw)}  ${MANIFEST_NAME}\n`);
  assert.equal(verifiedDocumentIntelligence(duplicate.prior, fingerprint), null);
});
