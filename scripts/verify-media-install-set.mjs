#!/usr/bin/env node
// Source-free consumer check: node scripts/verify-media-install-set.mjs <install-set-dir>
// Reads only the manifest and the artifacts it names (no Media source). Exit 1 on any refusal.
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { verifyInstallSet, MANIFEST_NAME } from './lib/media-install-set.mjs';
const dir = process.argv[2];
if (!dir) { console.error('usage: verify-media-install-set.mjs <install-set-dir>'); process.exit(2); }
const { ok, errors } = verifyInstallSet(dir);
if (ok && process.argv.includes('--current-source')) {
  const { installInputs } = await import('./lib/media-install-inputs.mjs');
  const current = installInputs();
  const { source, mediaVersion } = JSON.parse(readFileSync(path.join(dir, MANIFEST_NAME), 'utf8'));
  const client = source?.externalComponents?.documentIntelligenceJavaClient;
  if (mediaVersion !== '0.1.0-SNAPSHOT' || source?.repository !== 'samujjwal/ghatana-media' || source.sourceTreeFingerprint !== current.media
      || client?.repository !== 'samujjwal/ghatana' || client.path !== 'services/document-intelligence/clients/java'
      || client.sourceTreeFingerprint !== current.client) {
    errors.push('install set does not match current Media and DI build inputs');
  }
}
if (ok && !errors.length) console.log(`PASS media install set ${dir}`);
else { for (const e of errors) console.error(`REFUSED ${e}`); process.exit(1); }
