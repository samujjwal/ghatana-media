import assert from 'node:assert/strict';

/** Verify that the exact catalog grant is the sole authority for this J-05 source. */
export function assertJ05SourceLicense(rights, { artifactId, artifactVersionId, sha256, catalogId, principalId, workspaceId }) {
  for (const value of [artifactId, artifactVersionId, sha256, catalogId, principalId, workspaceId])
    assert.ok(typeof value === 'string' && value.length > 0, 'J-05 source binding is required');
  const admission = rights?.processingAdmissionByPurpose?.['vision.track'];
  assert.equal(admission?.verdict, 'ADMITTED', 'J-05 tracking must be admitted');
  assert.ok(Array.isArray(rights.attestations), 'J-05 attestations are required');
  const matches = rights.attestations.filter(a => a.origin === 'VERIFIED_LICENSE'
    && a.artifactId === artifactId && a.artifactVersionId === artifactVersionId && a.contentSha256 === sha256
    && a.licenseProvenance?.catalogEntryId === catalogId);
  assert.equal(matches.length, 1, 'one exact J-05 license is required');
  const license = matches[0];
  assert.ok(typeof license.attestationId === 'string' && license.attestationId.length > 0, 'J-05 license ID is required');
  assert.equal(license.revocation, null, 'the J-05 license must be current');
  assert.ok(license.scopes?.includes('PROCESSING'), 'the J-05 license must cover processing');
  assert.equal(license.licenseProvenance.artifactOwnerPrincipalId, principalId, 'J-05 source owner');
  assert.equal(license.licenseProvenance.workspaceId, workspaceId, 'J-05 source workspace');
  assert.deepEqual(admission.attestationIds, [license.attestationId], 'only the dedicated J-05 license may admit this source');
  return license;
}
