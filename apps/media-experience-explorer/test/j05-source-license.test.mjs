import assert from 'node:assert/strict';
import test from 'node:test';
import { assertJ05SourceLicense } from './j05-source-license.mjs';

const binding = { artifactId: 'artifact', artifactVersionId: 'version', sha256: 'digest',
  catalogId: 'catalog', principalId: 'owner', workspaceId: 'workspace' };

function rights() {
  return {
    processingAdmissionByPurpose: { 'vision.track': { verdict: 'ADMITTED', attestationIds: ['license'] } },
    attestations: [{ attestationId: 'license', origin: 'VERIFIED_LICENSE', artifactId: 'artifact',
      artifactVersionId: 'version', contentSha256: 'digest', scopes: ['PROCESSING'], revocation: null,
      licenseProvenance: { catalogEntryId: 'catalog', artifactOwnerPrincipalId: 'owner', workspaceId: 'workspace' } }],
  };
}

test('accepts the exact current dedicated tracking license', () => {
  const value = rights();
  assert.equal(assertJ05SourceLicense(value, binding), value.attestations[0]);
});

test('rejects mismatched source and provenance bindings', () => {
  for (const field of Object.keys(binding)) {
    assert.throws(() => assertJ05SourceLicense(rights(), { ...binding, [field]: 'different' }), field);
    assert.throws(() => assertJ05SourceLicense(rights(), { ...binding, [field]: undefined }), field);
  }
});

test('rejects revoked, insufficient, duplicate and unrelated admissions', () => {
  const mutations = [
    r => { r.attestations[0].revocation = { reason: 'revoked' }; },
    r => { r.attestations[0].scopes = ['VIEW']; },
    r => { r.attestations[0].attestationId = ''; },
    r => { r.attestations.push(structuredClone(r.attestations[0])); },
    r => { r.processingAdmissionByPurpose['vision.track'].verdict = 'REVOKED'; },
    r => { r.processingAdmissionByPurpose['vision.track'].attestationIds = ['other']; },
    r => { r.processingAdmissionByPurpose['vision.track'].attestationIds.push('other'); },
  ];
  for (const mutate of mutations) {
    const value = rights();
    mutate(value);
    assert.throws(() => assertJ05SourceLicense(value, binding));
  }
});
