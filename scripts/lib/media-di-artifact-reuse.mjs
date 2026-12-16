// Reuse only the previously verified DI client artifacts for an unchanged source tree.
import { copyFileSync, lstatSync, mkdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { MANIFEST_NAME, SCHEMA, fileEntry, fingerprintOf, sha256Hex, verifyInstallSet } from './media-install-set.mjs';

const DI = { groupId: 'dev.ghatana.documentintelligence', artifactId: 'document-intelligence-java-client' };
const VERSION = '0.1.0-SNAPSHOT';
const COMPONENT_PATH = 'services/document-intelligence/clients/java';

/** Return the verified artifact and its original source provenance, or null. */
export function verifiedDocumentIntelligence(root, sourceFingerprint) {
  if (!root || !/^sha256:[0-9a-f]{64}$/u.test(sourceFingerprint ?? '')) return null;
  try {
    if (!lstatSync(root).isDirectory() || lstatSync(root).isSymbolicLink()) return null;
    const manifestPath = path.join(root, MANIFEST_NAME);
    const sidecar = manifestPath + '.sha256';
    if (!lstatSync(manifestPath).isFile() || lstatSync(manifestPath).isSymbolicLink()) return null;
    if (!lstatSync(sidecar).isFile() || lstatSync(sidecar).isSymbolicLink()) return null;
    const raw = readFileSync(manifestPath);
    if (readFileSync(sidecar, 'utf8') !== `${sha256Hex(raw)}  ${MANIFEST_NAME}\n`) return null;
    const manifest = JSON.parse(raw);
    if (manifest.schemaVersion !== SCHEMA || manifest.manifestFingerprint !== fingerprintOf(manifest)) return null;
    const verified = verifyInstallSet(root, { requiredMaven: [DI], requiredNpm: [] });
    if (!verified.ok) return null;
    const client = manifest.source?.externalComponents?.documentIntelligenceJavaClient;
    if (manifest.mediaVersion !== VERSION || client?.repository !== 'samujjwal/ghatana'
      || client.path !== COMPONENT_PATH || client.sourceTreeFingerprint !== sourceFingerprint
      || typeof client.commit !== 'string' || !/^[0-9a-f]{40}$/u.test(client.commit)
      || typeof client.uncommittedChanges !== 'boolean') return null;
    const matches = manifest.mavenArtifacts.filter((a) => a.groupId === DI.groupId && a.artifactId === DI.artifactId);
    if (matches.length !== 1 || matches[0].version !== VERSION) return null;
    const artifact = matches[0];
    const dir = `${DI.groupId.replaceAll('.', '/')}/${DI.artifactId}/${VERSION}`;
    const base = `${DI.artifactId}-${VERSION}`;
    const expected = [`${base}.jar`, `${base}-sources.jar`, `${base}.pom`, `${base}.module`]
      .map((name) => `${dir}/${name}`).sort();
    if (!Array.isArray(artifact.files) || artifact.files.length !== expected.length
      || artifact.files.map((f) => f.path).sort().some((p, i) => p !== expected[i])) return null;
    for (const f of artifact.files) {
      const side = path.join(root, f.path + '.sha256');
      if (!lstatSync(side).isFile() || lstatSync(side).isSymbolicLink()
        || readFileSync(side, 'utf8') !== `${f.sha256}  ${f.name}\n`) return null;
    }
    return { artifact, source: client };
  } catch {
    return null;
  }
}

/** Copy verified DI files and return their original provenance, or null if reuse is refused. */
export function reuseDocumentIntelligence(root, destination, sourceFingerprint) {
  const verified = verifiedDocumentIntelligence(root, sourceFingerprint);
  if (!verified) return null;
  const { artifact, source } = verified;
  for (const file of artifact.files) {
    const output = path.join(destination, file.path);
    mkdirSync(path.dirname(output), { recursive: true });
    copyFileSync(path.join(root, file.path), output);
    const copied = fileEntry(destination, file.path);
    if (copied.sha256 !== file.sha256 || copied.size !== file.size) {
      throw new Error(`Document Intelligence artifact changed during reuse: ${file.path}`);
    }
  }
  return source;
}
