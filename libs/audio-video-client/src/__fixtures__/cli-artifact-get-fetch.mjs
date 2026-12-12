import { createHash } from 'node:crypto';
import { appendFileSync } from 'node:fs';

const timestamp = '2026-11-29T12:00:00.000Z';
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const headers = new Headers(init.headers);
  const authorization = headers.get('authorization') ?? '';
  let claims = {};
  try { claims = JSON.parse(Buffer.from(authorization.slice('Bearer '.length).split('.')[1], 'base64url').toString('utf8')); } catch {}
  // OIDC validation here is claim-shape-only; this fixture does not verify JWT signatures.
  const oidcConfigured = typeof process.env.MEDIA_OIDC_ISSUER === 'string';
  const oidcIdentityValid = oidcConfigured
    && claims.iss === process.env.MEDIA_OIDC_ISSUER
    && (typeof claims.aud === 'string' ? claims.aud === process.env.MEDIA_OIDC_AUDIENCE
      : Array.isArray(claims.aud) && claims.aud.includes(process.env.MEDIA_OIDC_AUDIENCE))
    && claims.tenant_id === headers.get('x-tenant-id')
    && typeof claims.sub === 'string'
    && `oidc:${createHash('sha256').update(process.env.MEDIA_OIDC_ISSUER).digest('hex').slice(0, 24)}:${claims.sub}`
      === headers.get('x-principal-id')
    && Number.isSafeInteger(claims.exp) && claims.exp >= Math.floor(Date.now() / 1_000)
    && Array.isArray(claims.permissions) && claims.permissions.includes('media:artifact:read');
  const request = {
    method: init.method ?? 'GET', path: url.pathname, search: url.search,
    tenant: headers.get('x-tenant-id'), principal: headers.get('x-principal-id'),
    authorizationPresent: authorization.startsWith('Bearer '), body: init.body ?? null,
    devOnlyIdentityValid: claims.dev_only === true && claims.iss === 'urn:ghatana:media:dev-only'
      && claims.aud === 'ghatana-media-dev' && claims.tenant_id === headers.get('x-tenant-id')
      && claims.sub === headers.get('x-principal-id')
      && Array.isArray(claims.permissions) && claims.permissions.includes('media:artifact:read'),
    ...(oidcConfigured ? { oidcIdentityValid } : {}),
  };
  const logPath = process.env.CLI_ARTIFACT_GET_LOG;
  if (logPath) appendFileSync(logPath, `${JSON.stringify(request)}\n`);
  const json = (body, status = 200) => new Response(JSON.stringify(body), {
    status, headers: { 'content-type': 'application/json' },
  });
  if (!request.devOnlyIdentityValid && !oidcIdentityValid) {
    return json({ error: { code: 'ACCESS_DENIED', message: 'artifact read denied', retryable: false },
      meta: { correlationId: 'fixture-correlation' } }, 403);
  }
  if (request.method !== 'GET' || request.path !== '/dev/v1/artifacts/artifact-a/metadata'
    || request.search !== '?versionId=av1_cli_fixture_1') {
    return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected route', retryable: false } }, 500);
  }
  if (process.env.CLI_ARTIFACT_GET_MODE === 'scoped-absence') {
    return json({ error: { code: 'NOT_FOUND_IN_CALLER_SCOPE', message: 'not visible in scope', retryable: false },
      meta: { correlationId: 'fixture-correlation' } }, 404);
  }
  return json({
    operationRef: 'media.operation-slice.inspect-artifact-version',
    outcome: 'SUCCEEDED',
    observedAt: timestamp,
    outputs: [
      { artifactType: 'authorized-artifact-version-summary', payload: {
        artifactId: 'artifact-a', versionId: 'av1_cli_fixture_1', declaredMediaType: 'audio/wav', declaredByteLength: 42,
      } },
      { artifactType: 'integrity-and-lifecycle-disposition', payload: { value: {
        integrityDisposition: 'UNKNOWN', lifecycleDisposition: 'UNKNOWN',
      } } },
    ],
  });
};
