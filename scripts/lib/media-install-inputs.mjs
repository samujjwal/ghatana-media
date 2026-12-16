// Source-aware checks for the local build cache only. Published consumers remain source-free.
import { lstatSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { fingerprintOf, sha256Hex } from './media-install-set.mjs';

const root = fileURLToPath(new URL('../../', import.meta.url));
const inputs = [
  'gradle', 'gradlew', 'build.gradle.kts', 'settings.gradle.kts', 'gradle.properties',
  'runtime-contracts/build.gradle.kts', 'runtime-contracts/src/main', 'api/grpc-api/build.gradle.kts',
  'modules/speech/stt-service/src/main/proto', 'modules/speech/tts-service/src/main/proto',
  'modules/vision/vision-service/src/main/proto', 'modules/intelligence/multimodal-service/src/main/proto',
  'providers/security-scanner/src', 'providers/security-scanner/package.json',
  'providers/security-scanner/package-lock.json', 'providers/security-scanner/tsconfig.json',
  'providers/security-scanner/tsconfig.build.json', 'scripts/package-media-install-set.mjs',
  'scripts/lib/media-install-inputs.mjs', 'scripts/lib/media-install-set.mjs', 'scripts/lib/media-di-artifact-reuse.mjs',
  '../ghatana-shared/build-logic/settings.gradle.kts', '../ghatana-shared/build-logic/settings-gradle.lockfile',
  '../ghatana-shared/build-logic/conventions/src', '../ghatana-shared/build-logic/conventions/build.gradle.kts',
  '../ghatana-shared/build-logic/conventions/gradle.lockfile', '../ghatana-shared/gradle/libs.versions.toml',
];

function sourceTreeFingerprint(root) {
  const files = [];
  const visit = (directory, prefix = '') => {
    for (const entry of readdirSync(directory, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
      if (!prefix && ['.gradle', 'build'].includes(entry.name)) continue;
      const relative = prefix ? `${prefix}/${entry.name}` : entry.name;
      const absolute = path.join(directory, entry.name);
      if (entry.isDirectory()) visit(absolute, relative);
      else if (entry.isFile()) files.push({ path: relative, sha256: sha256Hex(readFileSync(absolute)) });
      else throw new Error(`install source contains a non-regular entry: ${relative}`);
    }
  };
  visit(root);
  return fingerprintOf({ files });
}

export function installInputs(mediaRoot = root, ghatanaRoot = path.resolve(mediaRoot, process.env.GHATANA_ROOT ?? '../ghatana')) {
  const files = inputs.map((relative) => {
    const absolute = path.resolve(mediaRoot, relative);
    const stat = lstatSync(absolute);
    if (stat.isDirectory()) return { path: relative, tree: sourceTreeFingerprint(absolute) };
    if (!stat.isFile()) throw new Error('Invalid install input: ' + relative);
    return { path: relative, sha256: sha256Hex(readFileSync(absolute)) };
  });
  return {
    media: fingerprintOf({ files }),
    client: sourceTreeFingerprint(path.join(ghatanaRoot, 'services/document-intelligence/clients/java')),
  };
}
