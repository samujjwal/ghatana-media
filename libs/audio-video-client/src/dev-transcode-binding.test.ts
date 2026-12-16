import { createHash } from 'node:crypto';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { loadDevTranscodeBinding } from './dev-transcode-binding.js';

const selection = {
  schemaVersion: 'media.dev.transcode-binding.v1', tenantId: 'tenant', principalId: 'principal',
  artifactId: 'artifact', artifactVersionId: 'av1_exact', profileId: 'media.dev.transcode.flac-8khz-mono',
  profileVersion: '1', destinationRef: 'delivery-destination:media.dev.private-artifact-registration:1',
  configurationDigest: `sha256:${'a'.repeat(64)}`, maximumDurationMs: 20000,
  resourceBudget: { maximumInputBytes: 1024, maximumOutputBytes: 1024, maximumAttempts: 1, maximumCostUnits: 1 },
};
let root: string | undefined;
afterEach(async () => { vi.unstubAllEnvs(); if (root) await rm(root, { recursive: true, force: true }); root = undefined; });

async function pin(value: unknown) {
  root = await mkdtemp(join(tmpdir(), 'media-transcode-binding-'));
  const bytes = JSON.stringify(value);
  const path = join(root, 'selection.json');
  await writeFile(path, bytes);
  const hash = createHash('sha256').update(bytes).digest('hex');
  vi.stubEnv('GHATANA_MEDIA_DEV_TRANSCODE_BINDING', path);
  vi.stubEnv('GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256', `sha256:${hash}`);
  return hash;
}

describe('explicit DEV transcode binding', () => {
  it('binds source, destination, profile and request key to the pinned selection', async () => {
    const hash = await pin(selection);
    const binding = (await loadDevTranscodeBinding('tenant', 'principal'))!;
    const requestId = `transcode-j24-${hash}-1`;
    const request = binding.request('artifact', requestId);
    expect(request.typedInputs[0].payload.versionId).toBe('av1_exact');
    expect(request.parameters.destinationRef).toBe(selection.destinationRef);
    expect(() => binding.request('other', requestId)).toThrow();
    expect(() => binding.request('artifact', 'unbound-key')).toThrow();
    await expect(loadDevTranscodeBinding('tenant', 'other')).rejects.toThrow();
  });
  it('rejects changed bytes and unsupported profiles', async () => {
    await pin({ ...selection, profileVersion: 'latest' });
    await expect(loadDevTranscodeBinding('tenant', 'principal')).rejects.toThrow();
    vi.stubEnv('GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256', `sha256:${'0'.repeat(64)}`);
    await expect(loadDevTranscodeBinding('tenant', 'principal')).rejects.toThrow();
  });
});
