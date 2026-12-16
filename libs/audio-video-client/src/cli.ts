#!/usr/bin/env node
/**
 * Purpose: dispatch the authenticated production and local-development Media CLIs.
 * Consumers: the installed `ghatanamedia-api` and `ghatanamedia-api-dev` binaries.
 * Non-goals: this client-side parser does not grant production admission or act as host authority.
 * Change policy: preserve channel separation and add commands only with source-bound operation contracts.
 */
import { basename, resolve } from 'node:path';
import { realpathSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';
import { open } from 'node:fs/promises';
import { MediaClientError, MediaOperationAmbiguousError } from './http-core.js';
import { createMediaOperationClient, MediaUploadCheckpointError } from './operations.js';
import type { CanonicalMediaArtifactObservation, CanonicalMediaUploadSessionObservation } from './operations.js';
import { createMediaCanonicalClient } from './canonical-operations.js';
import type { CanonicalJobCancellationResponse } from './canonical-operations.js';
import { MediaDevProjectTimelineClient } from './dev-project-timeline.js';
import { MediaDevOnlyJobCancellationClient } from './dev-job-cancellation.js';
import { MediaDevOnlyRecoveredOutcomeClient } from './dev-job-outcome-reconciliation.js';
import { MediaDevOnlyRenderExportClient } from './dev-render-export.js';
import type { DevExportResult, DevRenderFormat } from './dev-render-export.js';
import { MediaDevArtifactMetadataClient } from './dev-artifact-metadata.js';
import { loadDevTranscodeBinding, type DevTranscodeBinding } from './dev-transcode-binding.js';
import { sameMediaRetention } from './retention-duration.js';
import { isCanonicalMediaContentType } from './upload-validation.js';
import {
  BATCH_COMMAND_ID,
  BatchValidationError,
  batchProcessExitCode,
  decodeBatchFile,
  parseBatch,
  readBatchFileBytes,
  runBatch,
  inspectBatch,
} from './dev-batch.js';
import type { BatchItem, BatchItemOutcome } from './dev-batch.js';

const PRODUCTION_COMMAND_IDS: Readonly<Record<string, string>> = {
  'artifact inspect': 'media.cli.artifact.inspect',
  'job get': 'media.cli.job.get',
  'job submit': 'media.cli.job.submit',
  'job list': 'media.cli.job.list',
  'job cancel': 'media.cli.job.cancel',
  'job reconcile-recovered-outcome': 'media.cli.job.reconcile-recovered-outcome',
};
const LOCAL_DEVELOPMENT_COMMAND_IDS: Readonly<Record<string, string>> = {
  'artifact upload': 'media.cli.local-development.artifact.upload',
  'artifact inspect': 'media.cli.local-development.artifact.inspect',
  'artifact get': 'media.cli.local-development.artifact.get',
  'job get': 'media.cli.local-development.job.get',
  'job submit': 'media.cli.local-development.job.submit',
  'job cancel': 'media.cli.local-development.job.cancel',
  'job reconcile-recovered-outcome': 'media.cli.local-development.job.reconcile-recovered-outcome',
  'batch run': BATCH_COMMAND_ID,
  'batch inspect': 'media.cli.local-development.batch.inspect',
};
const DEV_RENDER_EXPORT_COMMANDS: ReadonlySet<string> = new Set(['project render', 'project render-get', 'export create', 'export get']);
const DEV_MUTATING_COMMANDS: ReadonlySet<string> = new Set([
  'project render', 'export create', 'job submit', 'job reconcile-recovered-outcome',
]);
const EXPORT_NOT_CONFIRMED_EXIT_CODE = 4;
const MAX_AWAIT_FINALITY_MS = 300_000;
const JOB_NOT_FINAL_EXIT_CODE = 6;
const FINALITY_POLL_MS = 250;
const JOB_TYPES_FOR_SUBMIT: ReadonlySet<string> = new Set(['TRANSCODE', 'SPEECH_TO_TEXT', 'TEXT_TO_SPEECH', 'VISION', 'MULTIMODAL']);
const TERMINAL_JOB_STATES: ReadonlySet<string> = new Set(['COMPLETED', 'FAILED', 'CANCELLED']);
const SERVER_CODE_PATTERN = /^[A-Z][A-Z0-9_]{0,63}$/u;
const DEV_TYPED_ERROR_CODES: Readonly<Record<number, ReadonlySet<string>>> = {
  404: new Set(['PROJECT_NOT_FOUND', 'SOURCE_VERSION_NOT_FOUND', 'RENDER_NOT_FOUND', 'EXPORT_NOT_FOUND', 'DESTINATION_NOT_FOUND', 'ARTIFACT_VERSION_NOT_FOUND']),
  409: new Set(['IDEMPOTENCY_CONFLICT', 'REVISION_CONFLICT', 'MEDIA_STATE_CONFLICT', 'EXPORT_REQUEST_CONFLICT']),
  503: new Set(['RENDER_CODEC_UNAVAILABLE', 'DELIVERY_DESTINATION_UNAVAILABLE', 'EXPORT_AUTHORIZATION_UNAVAILABLE', 'DELIVERY_STATE_UNAVAILABLE']),
};
const DEV_TYPED_422_PATTERN = /^(?:RENDER|EXPORT|TIMELINE|TRACK|SOURCE)_[A-Z0-9_]{1,56}$/u;
const PRODUCTION_USAGE = 'Usage: ghatanamedia-api artifact inspect --endpoint URL --tenant ID --principal ID --artifact ID | job get --endpoint URL --tenant ID --principal ID --job ID [--request-id ID] | job list --endpoint URL --tenant ID --principal ID --request-json JSON_OBJECT (NOT_ADMITTED) | job reconcile-recovered-outcome --request-json JSON_OBJECT (NOT_ADMITTED) | job submit --endpoint URL --tenant ID --principal ID --artifact ID --request-id ID [--job-type TYPE] [--provider-hint ID] | job cancel --endpoint URL --tenant ID --principal ID --job ID --request-id ID --expected-version N [--reason USER_REQUEST|POLICY_CHANGE|ADMINISTRATIVE_STOP]';
const LOCAL_DEVELOPMENT_USAGE = 'Usage: ghatanamedia-api-dev artifact upload --endpoint LOOPBACK_URL --tenant ID --principal ID --file PATH --content-type TYPE --classification CLASS --retention PERIOD --idempotency-key KEY | artifact inspect --endpoint LOOPBACK_URL --tenant ID --principal ID --artifact ID | artifact get --endpoint LOOPBACK_URL --tenant ID --principal ID --request-json {"artifactId":"ID","artifactVersionId":"OPAQUE_VERSION_ID"} | job get --endpoint LOOPBACK_URL --tenant ID --principal ID --job ID [--request-id ID] [--await-finality-ms N] | job submit --endpoint LOOPBACK_URL --tenant ID --principal ID --artifact ID --request-id ID [--job-type TYPE] [--provider-hint ID] [--await-finality-ms N] | job cancel --endpoint LOOPBACK_URL --tenant ID --principal ID --job ID --request-id ID [--expected-version N] | job reconcile-recovered-outcome --endpoint LOOPBACK_URL --tenant ID --principal ID --request-json {"jobId":"ID","requestId":"ID","expectedJobVersion":N} | batch run --endpoint LOOPBACK_URL --tenant ID --principal ID --file PATH --confirm-sha256 sha256:HEX | batch inspect --endpoint LOOPBACK_URL --tenant ID --principal ID --file PATH --confirm-sha256 sha256:HEX --report PATH';
const DEFAULT_REQUEST_TIMEOUT_MS = 30_000;
const MAX_REQUEST_TIMEOUT_MS = 300_000;
const MAX_ENDPOINT_URL_CHARS = 8_192;
const MAX_UPLOAD_BYTES = 2_147_483_648;
const OPAQUE_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const RECOVERY_REQUEST_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;
const OPAQUE_ARTIFACT_VERSION_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const SHA256_VERSION_ID_PATTERN = /^(?:sha256:)?[0-9a-f]{64}$/u;
const REQUEST_ID_PATTERN = /^[\x21-\x7e]{1,255}$/u;
const DEV_ONLY_ISSUER = 'urn:ghatana:media:dev-only';
const DEV_ONLY_AUDIENCE = 'ghatana-media-dev';
const MEDIA_OIDC_AUDIENCES: ReadonlySet<string> = new Set(['ghatana-media']);
// OIDC preflight only checks bounded local claim shape; the Media host verifies
// signatures and current route authority. Batch items still reach that host gate.
const MEDIA_OIDC_PREFLIGHT_COMMANDS: ReadonlySet<string> = new Set([
  'artifact upload', 'artifact inspect', 'artifact get', 'job get', 'job cancel', 'batch run', 'batch inspect',
]);
const MAX_OIDC_TOKEN_CHARS = 16_384;
const MAX_OIDC_AUDIENCE_COUNT = 8;
const MAX_OIDC_CLOCK_SKEW_SECONDS = 120;
const DEFAULT_OIDC_CLOCK_SKEW_SECONDS = 30;

type CliCommandIds = Readonly<Record<string, string>>;
type CliChannel = 'production' | 'local-development';

interface Arguments {
  command: string;
  endpoint: string;
  tenant: string;
  principal: string;
  values: Readonly<Record<string, string>>;
}

const COMMAND_OPTIONS: Readonly<Record<string, readonly string[]>> = {
  'artifact upload': ['--endpoint', '--tenant', '--principal', '--file', '--content-type', '--classification', '--retention', '--idempotency-key'],
  'artifact inspect': ['--endpoint', '--tenant', '--principal', '--artifact'],
  'job get': ['--endpoint', '--tenant', '--principal', '--job', '--request-id'],
  'job cancel': ['--endpoint', '--tenant', '--principal', '--job'],
};
const PRODUCTION_COMMAND_OPTIONS: Readonly<Record<string, readonly string[]>> = {
  'artifact inspect': COMMAND_OPTIONS['artifact inspect']!,
  'job get': COMMAND_OPTIONS['job get']!,
  'job submit': ['--endpoint', '--tenant', '--principal', '--artifact', '--request-id', '--job-type', '--provider-hint'],
  'job cancel': ['--endpoint', '--tenant', '--principal', '--job', '--request-id', '--expected-version', '--reason'],
};

const LOCAL_DEVELOPMENT_COMMAND_OPTIONS: Readonly<Record<string, readonly string[]>> = {
  ...COMMAND_OPTIONS,
  'artifact get': ['--endpoint', '--tenant', '--principal', '--request-json'],
  'job get': ['--endpoint', '--tenant', '--principal', '--job', '--request-id', '--await-finality-ms'],
  'job submit': ['--endpoint', '--tenant', '--principal', '--artifact', '--request-id', '--job-type', '--provider-hint', '--await-finality-ms'],
  'job cancel': ['--endpoint', '--tenant', '--principal', '--job', '--request-id', '--expected-version'],
  'job reconcile-recovered-outcome': ['--endpoint', '--tenant', '--principal', '--request-json'],
  'project render': ['--endpoint', '--tenant', '--principal', '--project-id', '--revision-id', '--timeline-id', '--request-id', '--width', '--height', '--fps', '--format'],
  'project render-get': ['--endpoint', '--tenant', '--principal', '--project-id', '--render-id'],
  'export create': ['--endpoint', '--tenant', '--principal', '--request-id', '--artifact-id', '--artifact-version-id', '--destination-id'],
  'export get': ['--endpoint', '--tenant', '--principal', '--request-id'],
};

const OPTIONAL_COMMAND_OPTIONS: Readonly<Record<string, readonly string[]>> = {
  'job get': ['--request-id', '--await-finality-ms'],
  'job submit': ['--job-type', '--provider-hint', '--await-finality-ms'],
  'job cancel': ['--expected-version', '--reason'],
  'project render': ['--format'],
};

function parseExactArtifactVersionRequest(raw: string): { artifactId: string; artifactVersionId: string } {
  let input: unknown;
  try { input = JSON.parse(raw) as unknown; }
  catch { throw new Error('--request-json must be valid JSON.'); }
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new Error('--request-json must be one closed object.');
  }
  const request = input as Record<string, unknown>;
  if (Object.keys(request).length !== 2 || !Object.hasOwn(request, 'artifactId')
    || !Object.hasOwn(request, 'artifactVersionId')) {
    throw new Error('--request-json must contain exactly artifactId and artifactVersionId.');
  }
  const artifactId = request.artifactId;
  const artifactVersionId = request.artifactVersionId;
  if (typeof artifactId !== 'string' || !OPAQUE_ID_PATTERN.test(artifactId)
    || typeof artifactVersionId !== 'string' || !OPAQUE_ARTIFACT_VERSION_ID_PATTERN.test(artifactVersionId)
    || SHA256_VERSION_ID_PATTERN.test(artifactVersionId)
    || artifactVersionId === 'current' || artifactVersionId === 'latest') {
    throw new Error('--request-json must contain a valid artifactId and an exact opaque non-digest artifactVersionId.');
  }
  return { artifactId, artifactVersionId };
}

function parseExactRecoveredOutcomeRequest(raw: string): {
  jobId: string; requestId: string; expectedJobVersion: number;
} {
  let input: unknown;
  try { input = JSON.parse(raw) as unknown; }
  catch { throw new Error('--request-json must be valid JSON.'); }
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new Error('--request-json must be one closed object.');
  }
  const request = input as Record<string, unknown>;
  if (Object.keys(request).length !== 3 || !Object.hasOwn(request, 'jobId')
    || !Object.hasOwn(request, 'requestId') || !Object.hasOwn(request, 'expectedJobVersion')) {
    throw new Error('--request-json must contain exactly jobId, requestId, and expectedJobVersion.');
  }
  if (typeof request.jobId !== 'string' || !OPAQUE_ID_PATTERN.test(request.jobId)
    || typeof request.requestId !== 'string' || !RECOVERY_REQUEST_ID_PATTERN.test(request.requestId)
    || typeof request.expectedJobVersion !== 'number' || !Number.isSafeInteger(request.expectedJobVersion)
    || request.expectedJobVersion < 1) {
    throw new Error('--request-json must contain opaque jobId/requestId and a positive safe expectedJobVersion.');
  }
  return { jobId: request.jobId, requestId: request.requestId,
    expectedJobVersion: request.expectedJobVersion as number };
}

function parseArguments(argv: readonly string[], channel: CliChannel): Arguments {
  const command = `${argv[0] ?? ''} ${argv[1] ?? ''}`;
  const commandIds = channel === 'production' ? PRODUCTION_COMMAND_IDS : LOCAL_DEVELOPMENT_COMMAND_IDS;
  const commandOptions = channel === 'production'
    ? PRODUCTION_COMMAND_OPTIONS
    : LOCAL_DEVELOPMENT_COMMAND_OPTIONS;
  if (!Object.hasOwn(commandIds, command)) throw new Error('Unknown command.');
  const values = new Map<string, string>();
  const allowed = new Set(commandOptions[command]);
  for (let index = 2; index < argv.length; index += 2) {
    const option = argv[index];
    const value = argv[index + 1];
    if (!allowed.has(option) || value === undefined || value.startsWith('--') || values.has(option)) {
      throw new Error('Invalid or unknown command option.');
    }
    values.set(option, value);
  }
  for (const required of ['--endpoint', '--tenant', '--principal']) {
    if (!values.has(required)) throw new Error(`Missing required option ${required}.`);
  }
  const parsed = {
    command,
    endpoint: values.get('--endpoint')!,
    tenant: values.get('--tenant')!,
    principal: values.get('--principal')!,
    values: Object.fromEntries(values),
  };
  for (const [name, value] of [['tenant', parsed.tenant], ['principal', parsed.principal]] as const) {
    if (!OPAQUE_ID_PATTERN.test(value)) {
      throw new Error(`${name} must be a PDP-1 opaque ID of 1 to 128 characters.`);
    }
  }
  const optional = new Set(OPTIONAL_COMMAND_OPTIONS[command] ?? []);
  if (channel === 'production' && command === 'job cancel') optional.delete('--expected-version');
  for (const required of commandOptions[command]!.slice(3)) {
    if (!optional.has(required) && !values.has(required)) throw new Error(`Missing required option ${required}.`);
  }
  if (channel === 'local-development' && command === 'artifact get') {
    parseExactArtifactVersionRequest(values.get('--request-json')!);
  }
  if (channel === 'local-development' && command === 'job reconcile-recovered-outcome') {
    parseExactRecoveredOutcomeRequest(values.get('--request-json')!);
  }
  for (const [option, label] of [['--artifact', 'artifact ID'], ['--job', 'job ID'], ['--idempotency-key', 'idempotency key']] as const) {
    const value = values.get(option);
    if (value !== undefined && !OPAQUE_ID_PATTERN.test(value)) {
      throw new Error(`${label} must start with a letter or number and use only letters, numbers, dots, underscores, colons, or hyphens (maximum 128 characters).`);
    }
  }
  const requestId = values.get('--request-id');
  if (requestId !== undefined && !REQUEST_ID_PATTERN.test(requestId)) {
    throw new Error('request ID must contain 1 to 255 visible ASCII characters.');
  }
  if (channel === 'local-development' && command === 'job cancel'
    && requestId !== undefined && !OPAQUE_ID_PATTERN.test(requestId)) {
    throw new Error('Cancellation request ID must be a PDP-1 opaque ID of 1 to 128 characters.');
  }
  if (channel === 'production' && command === 'job cancel') {
    if (!OPAQUE_ID_PATTERN.test(requestId!)) {
      throw new Error('Cancellation request ID must be a PDP-1 opaque ID of 1 to 128 characters.');
    }
    const reason = values.get('--reason');
    if (reason !== undefined && !['USER_REQUEST', 'POLICY_CHANGE', 'ADMINISTRATIVE_STOP'].includes(reason)) {
      throw new Error('Cancellation reason must be USER_REQUEST, POLICY_CHANGE, or ADMINISTRATIVE_STOP.');
    }
  }
  if (command === 'job cancel'
    && values.has('--expected-version')) {
    const rawVersion = values.get('--expected-version')!;
    const expectedVersion = Number(rawVersion);
    if (!/^[1-9]\d*$/u.test(rawVersion) || !Number.isSafeInteger(expectedVersion)) {
      throw new Error('Expected job version must be a positive safe integer.');
    }
  }
  if (DEV_RENDER_EXPORT_COMMANDS.has(command)) {
    for (const [option, label] of [['--project-id', 'project ID'], ['--revision-id', 'revision ID'], ['--timeline-id', 'timeline ID'],
      ['--render-id', 'render ID'], ['--artifact-id', 'artifact ID'], ['--artifact-version-id', 'artifact version ID'],
      ['--destination-id', 'destination ID'], ['--request-id', 'request ID']] as const) {
      const value = values.get(option);
      if (value !== undefined && !OPAQUE_ID_PATTERN.test(value)) {
        throw new Error(`${label} must be a PDP-1 opaque ID of 1 to 128 characters.`);
      }
    }
    for (const [option, label] of [['--width', 'width'], ['--height', 'height'], ['--fps', 'fps']] as const) {
      const value = values.get(option);
      if (value !== undefined && (!/^[1-9]\d{0,6}$/u.test(value) || Number(value) > 1_000_000)) {
        throw new Error(`${label} must be an integer in 1..1000000.`);
      }
    }
    const format = values.get('--format');
    if (format !== undefined && format !== 'gif' && format !== 'mp4') throw new Error('format must be gif or mp4.');
  }
  if (command === 'job submit') {
    const requestIdValue = values.get('--request-id')!;
    if (!OPAQUE_ID_PATTERN.test(requestIdValue)) throw new Error('Job submit request ID must be a PDP-1 opaque ID of 1 to 128 characters.');
    const jobType = values.get('--job-type');
    if (jobType !== undefined && !JOB_TYPES_FOR_SUBMIT.has(jobType)) throw new Error('job type is not a canonical Media job type.');
    const hint = values.get('--provider-hint');
    if (hint !== undefined && !OPAQUE_ID_PATTERN.test(hint)) throw new Error('provider hint must be a PDP-1 opaque ID of 1 to 128 characters.');
    const artifactValue = values.get('--artifact')!;
    if (!OPAQUE_ID_PATTERN.test(artifactValue)) throw new Error('artifact ID must be a PDP-1 opaque ID of 1 to 128 characters.');
  }
  const awaitRaw = values.get('--await-finality-ms');
  if (awaitRaw !== undefined && (!/^(?:0|[1-9]\d{0,6})$/u.test(awaitRaw) || Number(awaitRaw) > MAX_AWAIT_FINALITY_MS)) {
    throw new Error(`await-finality-ms must be an integer in 0..${MAX_AWAIT_FINALITY_MS}.`);
  }
  const limitRaw = values.get('--limit');
  if (limitRaw !== undefined && (!/^[1-9]\d{0,3}$/u.test(limitRaw) || Number(limitRaw) > 1_000)) {
    throw new Error('limit must be an integer in 1..1000.');
  }
  if (command === 'artifact upload') {
    const contentType = values.get('--content-type')!;
    if (!isCanonicalMediaContentType(contentType)) {
      throw new Error('content type must match the PDP-1 media type grammar and contain 3 to 127 characters.');
    }
    if (!['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED'].includes(values.get('--classification')!)) {
      throw new Error('classification must be PUBLIC, INTERNAL, CONFIDENTIAL, or RESTRICTED.');
    }
    if (!values.get('--retention')!.trim()) throw new Error('retention period is required.');
  }
  return parsed;
}

function validateEndpoint(input: string): string {
  let endpoint: URL;
  try { endpoint = new URL(input); }
  catch { throw new Error('Endpoint must be an absolute HTTPS URL (HTTP is allowed only for loopback testing).'); }
  if (endpoint.href.length > MAX_ENDPOINT_URL_CHARS) {
    throw new Error(`Endpoint URL must not exceed ${MAX_ENDPOINT_URL_CHARS} characters.`);
  }
  const localHosts = new Set(['localhost', '127.0.0.1', '[::1]']);
  const loopbackHttp = endpoint.protocol === 'http:' && localHosts.has(endpoint.hostname.toLowerCase());
  if ((endpoint.protocol !== 'https:' && !loopbackHttp)
    || endpoint.username || endpoint.password || endpoint.search || endpoint.hash) {
    throw new Error('Endpoint must use HTTPS, contain no credentials or query, and use HTTP only on loopback.');
  }
  // URL parsing resolves literal and percent-encoded dot segments. Inspect the
  // caller's original path as well, so a traversal is rejected instead of
  // silently changing which base path receives the authenticated request.
  const rawPath = input.match(/^[A-Za-z][A-Za-z0-9+.-]*:\/\/[^/?#]*(\/[^?#]*)?/u)?.[1] ?? '';
  let decodedRawPath: string;
  try { decodedRawPath = decodeURIComponent(rawPath); }
  catch { throw new Error('Endpoint path is invalid.'); }
  if (/[\\\u0000-\u001f\u007f]/u.test(decodedRawPath)
    || decodedRawPath.split('/').some(segment => segment === '.' || segment === '..')) {
    throw new Error('Endpoint path is invalid.');
  }
  let decodedPath: string;
  try { decodedPath = decodeURIComponent(endpoint.pathname); }
  catch { throw new Error('Endpoint path is invalid.'); }
  if (/[\\\u0000-\u001f\u007f]/u.test(decodedPath)
    || decodedPath.split('/').some(segment => segment === '.' || segment === '..')) {
    throw new Error('Endpoint path is invalid.');
  }
  return `${endpoint.origin}${endpoint.pathname.replace(/\/+$/u, '')}`;
}

function validateLocalDevelopmentEndpoint(input: string): string {
  const endpoint = validateEndpoint(input);
  const parsed = new URL(endpoint);
  if (!new Set(['localhost', '127.0.0.1', '[::1]']).has(parsed.hostname.toLowerCase())
    || parsed.pathname !== '/') {
    throw new Error('The local-development CLI only accepts an explicitly loopback origin without a path prefix.');
  }
  return endpoint;
}

function hasLocalDevelopmentIdentityClaims(
  token: string,
  tenantId: string,
  principalId: string,
  command: string,
): boolean {
  // This is only a local preflight shape/profile check. The Media host must
  // verify the HMAC signature and current authority before accepting a request.
  try {
    const segments = token.split('.');
    if (segments.length !== 3 || segments.some((segment) => segment.length === 0)) return false;
    const claims = JSON.parse(Buffer.from(segments[1]!, 'base64url').toString('utf8')) as Record<string, unknown>;
    const now = Math.floor(Date.now() / 1_000);
    const permissions = Array.isArray(claims.permissions)
      ? claims.permissions.filter((permission): permission is string => typeof permission === 'string')
      : [];
    const requiredPermissions: Readonly<Record<string, readonly string[]>> = {
      'artifact upload': ['media:artifact:create', 'media:artifact:read', 'media:artifact:write'],
      'artifact inspect': ['media:artifact:read'],
      'artifact get': ['media:artifact:read'],
      'job get': ['media:job:read'],
      'job submit': ['media:job:create'],
      'job cancel': ['media:job:cancel'],
      'job reconcile-recovered-outcome': ['media:job:reconcile'],
      // DEV batch items retain the job-submit permission check. OIDC batch items
      // are forwarded under the batch identity check; the host decides authority.
      'batch run': [],
      'batch inspect': [],
      'project render': ['media:project:dev:write', 'media:artifact:read', 'media:artifact:create'],
      'project render-get': ['media:project:dev:read'],
      'export create': ['media:delivery:dev:export', 'media:artifact:read'],
      'export get': ['media:delivery:dev:read'],
    };
    const lifetime = typeof claims.exp === 'number' && typeof claims.iat === 'number'
      ? claims.exp - claims.iat
      : Number.NaN;
    return claims.dev_only === true
      && claims.iss === DEV_ONLY_ISSUER
      && claims.aud === DEV_ONLY_AUDIENCE
      && claims.tenant_id === tenantId
      && claims.sub === principalId
      && Number.isSafeInteger(claims.iat)
      && (claims.iat as number) <= now
      && Number.isSafeInteger(claims.exp)
      && (claims.exp as number) > now
      && Number.isSafeInteger(lifetime)
      && lifetime > 0
      && lifetime <= 300
      && (requiredPermissions[command] ?? []).every((permission) => permissions.includes(permission));
  } catch {
    return false;
  }
}

function configuredOidcClockSkewSeconds(): number | null {
  const configured = process.env.MEDIA_OIDC_CLOCK_SKEW_SECONDS;
  if (configured === undefined || configured.trim() === '') return DEFAULT_OIDC_CLOCK_SKEW_SECONDS;
  if (!/^(?:0|[1-9]\d{0,2})$/u.test(configured.trim())) return null;
  const skew = Number(configured.trim());
  return Number.isSafeInteger(skew) && skew <= MAX_OIDC_CLOCK_SKEW_SECONDS ? skew : null;
}

function resolveOidcTenantClaim(claims: Record<string, unknown>, path: string): unknown {
  if (Object.hasOwn(claims, path)) return claims[path];
  let value: unknown = claims;
  for (const segment of path.split('.')) {
    if (value === null || typeof value !== 'object' || Array.isArray(value)
      || !Object.hasOwn(value, segment)) return undefined;
    value = (value as Record<string, unknown>)[segment];
  }
  return value;
}

/**
 * Local preflight only: this decodes untrusted claims to avoid sending obviously mismatched
 * credentials. It does not verify the JWT signature, grant route permissions, or establish
 * current workspace authority. The Media host remains the cryptographic and authorization
 * authority for every request.
 */
function hasConfiguredOidcIdentityClaims(token: string, tenantId: string, principalId: string): boolean {
  const issuer = process.env.MEDIA_OIDC_ISSUER?.trim();
  const audience = process.env.MEDIA_OIDC_AUDIENCE?.trim();
  const tenantClaim = process.env.MEDIA_OIDC_TENANT_CLAIM?.trim() || 'tenant_id';
  const skewSeconds = configuredOidcClockSkewSeconds();
  if (!issuer || issuer.length > 512 || /[\u0000-\u001f\u007f]/u.test(issuer)
    || !audience || !MEDIA_OIDC_AUDIENCES.has(audience)
    || tenantClaim.length > 512 || /[\u0000-\u001f\u007f]/u.test(tenantClaim)
    || skewSeconds === null || token.length > MAX_OIDC_TOKEN_CHARS) return false;
  try {
    const segments = token.split('.');
    if (segments.length !== 3 || segments.some((segment) => segment.length === 0)
      || !/^[A-Za-z0-9_-]+$/u.test(segments[1]!)) return false;
    const parsed: unknown = JSON.parse(Buffer.from(segments[1]!, 'base64url').toString('utf8'));
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return false;
    const claims = parsed as Record<string, unknown>;
    const now = Math.floor(Date.now() / 1_000);
    const subject = claims.sub;
    const expiration = claims.exp;
    const notBefore = claims.nbf;
    const issuedAt = claims.iat;
    let tenant = resolveOidcTenantClaim(claims, tenantClaim);
    if (Array.isArray(tenant) && tenant.length === 1) tenant = tenant[0];
    const rawAudience = claims.aud;
    const audiences = typeof rawAudience === 'string' ? [rawAudience]
      : Array.isArray(rawAudience) ? rawAudience : [];
    if (audiences.length === 0 || audiences.length > MAX_OIDC_AUDIENCE_COUNT
      || audiences.some((value) => typeof value !== 'string' || value.length === 0 || value.length > 512
        || /[\u0000-\u001f\u007f]/u.test(value))) return false;
    const issuerDigest = createHash('sha256').update(issuer, 'utf8').digest('hex').slice(0, 24);
    const expectedPrincipal = `oidc:${issuerDigest}:${String(subject ?? '')}`;
    return claims.iss === issuer
      && audiences.includes(audience)
      && claims.dev_only !== true
      && !(typeof claims.typ === 'string' && ['ID', 'REFRESH', 'OFFLINE'].includes(claims.typ.toUpperCase()))
      && typeof tenant === 'string' && tenant === tenantId
      && typeof subject === 'string' && subject.length > 0 && subject.length <= 255
      && subject === subject.trim() && !/[\u0000-\u001f\u007f]/u.test(subject)
      && expectedPrincipal === principalId
      && Number.isSafeInteger(expiration) && (expiration as number) + skewSeconds >= now
      && (notBefore === undefined || (Number.isSafeInteger(notBefore)
        && (notBefore as number) <= now + skewSeconds))
      && (issuedAt === undefined || (Number.isSafeInteger(issuedAt)
        && (issuedAt as number) <= now + skewSeconds));
  } catch {
    return false;
  }
}

function hasLocalIdentityClaims(token: string, tenantId: string, principalId: string, command: string): boolean {
  return hasLocalDevelopmentIdentityClaims(token, tenantId, principalId, command)
    || (MEDIA_OIDC_PREFLIGHT_COMMANDS.has(command)
      && hasConfiguredOidcIdentityClaims(token, tenantId, principalId)
      && (command !== 'job cancel' || hasOidcRealmRole(token, 'media:job:cancel')));
}

// Preflight only: the host verifies the token and checks the cancellation permission and job owner.
function hasOidcRealmRole(token: string, role: string): boolean {
  try {
    const claims = JSON.parse(Buffer.from(token.split('.')[1]!, 'base64url').toString('utf8')) as {
      realm_access?: { roles?: unknown };
    };
    return Array.isArray(claims.realm_access?.roles) && claims.realm_access.roles.includes(role);
  } catch { return false; }
}

function parseRequestTimeout(value: string | undefined): number {
  if (value === undefined) return DEFAULT_REQUEST_TIMEOUT_MS;
  if (!/^[1-9]\d{0,5}$/u.test(value)) {
    throw new Error(`GHATANA_MEDIA_REQUEST_TIMEOUT_MS must be an integer in 1..${MAX_REQUEST_TIMEOUT_MS}.`);
  }
  const timeout = Number(value);
  if (!Number.isSafeInteger(timeout) || timeout > MAX_REQUEST_TIMEOUT_MS) {
    throw new Error(`GHATANA_MEDIA_REQUEST_TIMEOUT_MS must be an integer in 1..${MAX_REQUEST_TIMEOUT_MS}.`);
  }
  return timeout;
}

function writeError(
  code: string,
  message: string,
  extra: Record<string, unknown> = {},
  exitCode = 1,
  command = 'artifact inspect',
  commandIds: CliCommandIds = PRODUCTION_COMMAND_IDS,
): void {
  process.stderr.write(`${JSON.stringify({
    schemaVersion: 'media.cli-error.v1', commandId: commandIds[command] ?? 'media.cli.invocation', code, message, ...extra,
  })}\n`);
  process.exitCode = exitCode;
}

function safeCorrelationExtra(correlationId: unknown, token: string): Record<string, string> {
  if (typeof correlationId !== 'string' || correlationId.length < 1 || correlationId.length > 255
    || !/^[^\u0000-\u001f\u007f]+$/u.test(correlationId) || !correlationId.trim()
    || correlationId !== correlationId.trim()
    || correlationId === 'not-reported') return {};
  const secrets = [token, token.trim()].filter(Boolean);
  if (secrets.some(secret => correlationId.includes(secret))) return {};
  return { correlationId };
}

function containsCredential(value: unknown, token: string): boolean {
  const secrets = [token, token.trim()].filter(Boolean);
  const credentialKeys = new Set(['authorization', 'bearertoken', 'accesstoken', 'refreshtoken', 'clientsecret', 'apikey', 'password', 'credential', 'credentials', 'privatekey']);
  if (typeof value === 'string') return secrets.some(secret => value.includes(secret));
  if (Array.isArray(value)) return value.some(item => containsCredential(item, token));
  if (value && typeof value === 'object') {
    return Object.entries(value).some(([key, item]) => secrets.some(secret => key.toLowerCase().includes(secret.toLowerCase()))
      || credentialKeys.has(key.toLowerCase().replace(/[^a-z0-9]/gu, ''))
      || containsCredential(item, token));
  }
  return false;
}

function canonicalizeJsonValue(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonicalizeJsonValue);
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value as Record<string, unknown>)
      .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
      .map(([key, nested]) => [key, canonicalizeJsonValue(nested)]));
  }
  return value;
}

class LocalUploadSourceError extends Error {
  public constructor(public readonly code: 'LOCAL_FILE_INVALID' | 'LOCAL_FILE_ERROR' | 'LOCAL_SOURCE_CHANGED') {
    super('local upload source is unavailable or invalid');
    this.name = 'LocalUploadSourceError';
  }
}

class UploadSessionReadbackMismatchError extends Error {
  public constructor() {
    super('upload session readback did not match the last confirmed chunk');
    this.name = 'UploadSessionReadbackMismatchError';
  }
}

class ArtifactReadbackMismatchError extends Error {
  public constructor() {
    super('artifact readback differed from the completed upload receipt');
    this.name = 'ArtifactReadbackMismatchError';
  }
}

class UnsafeUploadSessionIdentityError extends Error {
  public constructor() {
    super('upload session returned an unsafe or changed identity');
    this.name = 'UnsafeUploadSessionIdentityError';
  }
}

function assertSafeUploadSessionIdentity(
  session: CanonicalMediaUploadSessionObservation,
  token: string,
  expectedUploadId?: string,
): void {
  if (!OPAQUE_ID_PATTERN.test(session.uploadId)
    || containsCredential(session, token)
    || (expectedUploadId !== undefined && session.uploadId !== expectedUploadId)) {
    throw new UnsafeUploadSessionIdentityError();
  }
}

function sameUploadSession(
  actual: CanonicalMediaUploadSessionObservation,
  expected: CanonicalMediaUploadSessionObservation,
  expectedBytes: number,
  expectedChunks: number,
): boolean {
  return actual.uploadId === expected.uploadId
    && actual.tenantId === expected.tenantId
    && actual.principalId === expected.principalId
    && actual.fileName === expected.fileName
    && actual.contentType === expected.contentType
    && actual.expectedSizeBytes === expected.expectedSizeBytes
    && actual.expectedSha256 === expected.expectedSha256
    && actual.classification === expected.classification
    && sameMediaRetention(actual.retention, expected.retention)
    && actual.createdAt === expected.createdAt
    && actual.expiresAt === expected.expiresAt
    && JSON.stringify(canonicalizeJsonValue(actual.metadata)) === JSON.stringify(canonicalizeJsonValue(expected.metadata))
    && actual.status === 'OPEN'
    && actual.status === expected.status
    && actual.bytesReceived === expectedBytes
    && actual.nextChunkIndex === expectedChunks;
}

function sameCompletedArtifact(
  actual: CanonicalMediaArtifactObservation,
  completed: CanonicalMediaArtifactObservation,
): boolean {
  return actual.tenantId === completed.tenantId
    && actual.principalId === completed.principalId
    && actual.artifactId === completed.artifactId
    && actual.fileName === completed.fileName
    && actual.contentType === completed.contentType
    && actual.sizeBytes === completed.sizeBytes
    && actual.sha256 === completed.sha256
    && actual.objectReference === completed.objectReference
    && actual.classification === completed.classification
    && actual.createdAt === completed.createdAt
    && actual.expiresAt === completed.expiresAt
    && JSON.stringify(canonicalizeJsonValue(actual.metadata)) === JSON.stringify(canonicalizeJsonValue(completed.metadata));
}

function writeArtifact(
  artifact: CanonicalMediaArtifactObservation,
  token: string,
  command: string,
  commandIds: CliCommandIds,
  extra: Record<string, unknown> = {},
): boolean {
  if (containsCredential(artifact, token)) {
    writeError('INVALID_MEDIA_RESPONSE', 'Media returned an artifact response containing credential material.', extra, 1, command, commandIds);
    return false;
  }
  const canonicalArtifact = { ...artifact, metadata: canonicalizeJsonValue(artifact.metadata) };
  process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1', commandId: commandIds[command], artifact: canonicalArtifact })}\n`);
  return true;
}

function mutationExtra(args: Arguments): Record<string, unknown> {
  return DEV_MUTATING_COMMANDS.has(args.command) ? { requestId: args.values['--request-id'] } : {};
}

function writeJob(
  job: Awaited<ReturnType<ReturnType<typeof createMediaCanonicalClient>['getJob']>>,
  token: string,
  command: string,
  commandIds: CliCommandIds,
): boolean {
  if (containsCredential(job, token)) {
    writeError('INVALID_MEDIA_RESPONSE', 'Media returned a job response containing credential material.', {}, 1, command, commandIds);
    return false;
  }
  process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1', commandId: commandIds[command], job: canonicalizeJsonValue(job) })}\n`);
  return true;
}

function cancellationRequestMatchesJob(
  job: Awaited<ReturnType<ReturnType<typeof createMediaCanonicalClient>['getJob']>>,
  args: Arguments,
): boolean {
  const raw = job.result.cancellationRequest;
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return false;
  const record = raw as Record<string, unknown>;
  const requestId = args.values['--request-id']!;
  const expectedJobVersion = Number(args.values['--expected-version']);
  const reason = args.values['--reason'] ?? 'USER_REQUEST';
  const values = ['media.operation-slice.cancel-job', args.tenant, args.principal,
    args.values['--job']!, requestId, String(expectedJobVersion), reason];
  const digest = createHash('sha256');
  for (const value of values) {
    const encoded = Buffer.from(value, 'utf8');
    const length = Buffer.allocUnsafe(4);
    length.writeInt32BE(encoded.length);
    digest.update(length).update(encoded);
  }
  if (record.operationRef !== 'media.operation-slice.cancel-job'
    || record.requestId !== requestId || record.requestFingerprint !== digest.digest('hex')
    || record.expectedJobVersion !== expectedJobVersion || record.reason !== reason
    || typeof record.requestedAt !== 'string' || !Number.isFinite(Date.parse(record.requestedAt))) {
    return false;
  }
  return true;
}

async function uploadArtifact(
  args: Arguments,
  endpoint: string,
  token: string,
  requestTimeoutMs: number,
  onUploadId: (uploadId: string) => void,
  onArtifactId: (artifactId: string) => void,
): Promise<CanonicalMediaArtifactObservation> {
  const filePath = args.values['--file']!;
  let file: Awaited<ReturnType<typeof open>>;
  try { file = await open(filePath, 'r'); }
  catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
  try {
    let initialStat: Awaited<ReturnType<typeof file.stat>>;
    try { initialStat = await file.stat(); }
    catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
    if (!initialStat.isFile() || !Number.isSafeInteger(initialStat.size)
      || initialStat.size < 1 || initialStat.size > MAX_UPLOAD_BYTES) {
      throw new LocalUploadSourceError('LOCAL_FILE_INVALID');
    }

    // The DEV_ONLY host owns the durable upload limit. Read it before hashing
    // or creating an upload session so failures cannot leave a partial upload.
    const policyAbort = new AbortController();
    const policyTimeout = setTimeout(() => policyAbort.abort(), requestTimeoutMs);
    let uploadPolicy: Awaited<ReturnType<MediaDevProjectTimelineClient['getArtifactUploadPolicy']>>;
    try {
      uploadPolicy = await new MediaDevProjectTimelineClient({
        baseUrl: new URL(endpoint).origin,
        bearerToken: token,
        fetch: (input, init) => fetch(input, { ...init, redirect: 'error' }),
      }).getArtifactUploadPolicy(policyAbort.signal);
    } finally {
      clearTimeout(policyTimeout);
    }
    const maxChunkBytes = uploadPolicy.maxChunkBytes;

    const preflightDigest = createHash('sha256');
    let offset = 0;
    while (offset < initialStat.size) {
      const buffer = Buffer.allocUnsafe(Math.min(maxChunkBytes, initialStat.size - offset));
      let bytesRead: number;
      try { ({ bytesRead } = await file.read(buffer, 0, buffer.length, offset)); }
      catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
      if (bytesRead !== buffer.length) throw new LocalUploadSourceError('LOCAL_FILE_ERROR');
      preflightDigest.update(buffer);
      offset += bytesRead;
    }
    const expectedSha256 = preflightDigest.digest('hex');
    let preflightStat: Awaited<ReturnType<typeof file.stat>>;
    try { preflightStat = await file.stat(); }
    catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
    if (preflightStat.size !== initialStat.size || preflightStat.mtimeMs !== initialStat.mtimeMs
      || preflightStat.ctimeMs !== initialStat.ctimeMs) {
      throw new LocalUploadSourceError('LOCAL_SOURCE_CHANGED');
    }

    const client = createMediaOperationClient({
      baseUrl: endpoint,
      tenantId: args.tenant,
      requestTimeoutMs,
      defaultHeaders: { 'X-Principal-Id': args.principal },
      getAccessToken: () => token,
      fetchImpl: (input: RequestInfo | URL, init?: RequestInit) => fetch(input, { ...init, redirect: 'error' }),
    });
    let session = await client.createUploadSession({
      fileName: basename(filePath),
      contentType: args.values['--content-type']!,
      expectedSizeBytes: initialStat.size,
      expectedSha256,
      classification: args.values['--classification']! as 'PUBLIC' | 'INTERNAL' | 'CONFIDENTIAL' | 'RESTRICTED',
      retention: args.values['--retention']!,
      metadata: {},
      idempotencyKey: args.values['--idempotency-key']!,
    });
    assertSafeUploadSessionIdentity(session, token);
    onUploadId(session.uploadId);

    // Retrying this upload with the same idempotency key reconciles its existing session. If the session
    // already completed or was finalizing when a prior process or host died, the host's idempotent
    // completion and exact content digest ensure no byte is re-sent and no second artifact can exist.
    if ((session.status === 'COMPLETED' || session.status === 'FINALIZING')
      && session.expectedSha256 === expectedSha256 && session.expectedSizeBytes === initialStat.size
      && session.bytesReceived === initialStat.size) {
      const replayed = await client.completeUploadSession(session);
      onArtifactId(replayed.artifactId);
      const durableReplay = await client.getArtifact(replayed.artifactId);
      if (!sameCompletedArtifact(durableReplay, replayed)) throw new ArtifactReadbackMismatchError();
      return durableReplay;
    }

    // The same idempotency key can recover a durable OPEN session from a prior
    // CLI process. Resume only from its acknowledged byte/chunk boundary.
    if (session.status !== 'OPEN' || !Number.isSafeInteger(session.bytesReceived)
      || session.bytesReceived < 0 || session.bytesReceived > initialStat.size
      || !Number.isSafeInteger(session.nextChunkIndex) || session.nextChunkIndex < 0
      || session.nextChunkIndex > session.bytesReceived
      || ((session.nextChunkIndex === 0) !== (session.bytesReceived === 0))) {
      throw new UploadSessionReadbackMismatchError();
    }

    const streamedDigest = createHash('sha256');
    // Include the acknowledged source prefix in the second digest pass so a
    // source replacement between preflight and resume cannot be completed.
    offset = 0;
    while (offset < session.bytesReceived) {
      const buffer = Buffer.allocUnsafe(Math.min(maxChunkBytes, session.bytesReceived - offset));
      let bytesRead: number;
      try { ({ bytesRead } = await file.read(buffer, 0, buffer.length, offset)); }
      catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
      if (bytesRead !== buffer.length) throw new LocalUploadSourceError('LOCAL_FILE_ERROR');
      streamedDigest.update(buffer);
      offset += bytesRead;
    }
    let chunkIndex = session.nextChunkIndex;
    while (offset < initialStat.size) {
      const buffer = Buffer.allocUnsafe(Math.min(maxChunkBytes, initialStat.size - offset));
      let bytesRead: number;
      try { ({ bytesRead } = await file.read(buffer, 0, buffer.length, offset)); }
      catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
      if (bytesRead !== buffer.length) throw new LocalUploadSourceError('LOCAL_FILE_ERROR');
      streamedDigest.update(buffer);
      const updatedSession = await client.uploadPart(session, chunkIndex, new Blob([Uint8Array.from(buffer)]));
      assertSafeUploadSessionIdentity(updatedSession, token, session.uploadId);
      session = updatedSession;
      offset += bytesRead;
      chunkIndex += 1;
    }
    let finalStat: Awaited<ReturnType<typeof file.stat>>;
    try { finalStat = await file.stat(); }
    catch { throw new LocalUploadSourceError('LOCAL_FILE_ERROR'); }
    if (streamedDigest.digest('hex') !== expectedSha256 || finalStat.size !== preflightStat.size
      || finalStat.mtimeMs !== preflightStat.mtimeMs || finalStat.ctimeMs !== preflightStat.ctimeMs) {
      throw new LocalUploadSourceError('LOCAL_SOURCE_CHANGED');
    }

    let persistedSession: CanonicalMediaUploadSessionObservation;
    try {
      persistedSession = await client.getUploadSession(session.uploadId);
    } catch (error) {
      if (error instanceof TypeError
        && error.message === 'Canonical Media upload response identity does not match the requested upload.') {
        throw new UploadSessionReadbackMismatchError();
      }
      throw error;
    }
    assertSafeUploadSessionIdentity(persistedSession, token, session.uploadId);
    if (!sameUploadSession(persistedSession, session, offset, chunkIndex)) {
      throw new UploadSessionReadbackMismatchError();
    }
    const completed = await client.completeUploadSession(persistedSession);
    onArtifactId(completed.artifactId);
    const durable = await client.getArtifact(completed.artifactId);
    if (!sameCompletedArtifact(durable, completed)) throw new ArtifactReadbackMismatchError();
    return durable;
  } finally {
    try { await file.close(); } catch { /* descriptor cleanup does not alter the operation result */ }
  }
}

async function runBatchCliCommand(
  args: readonly string[],
  common: readonly string[],
  token: string,
  signal: AbortSignal,
  binding?: DevTranscodeBinding,
): Promise<BatchItemOutcome> {
  const realOut = process.stdout.write;
  const realErr = process.stderr.write;
  const priorExit = process.exitCode;
  let stdout = '';
  let stderr = '';
  process.exitCode = undefined;
  process.stdout.write = ((chunk: unknown) => { stdout += String(chunk); return true; }) as typeof process.stdout.write;
  process.stderr.write = ((chunk: unknown) => { stderr += String(chunk); return true; }) as typeof process.stderr.write;
  try {
    await run([...args, ...common], token, 'local-development', signal, true, binding);
    return { exitCode: Number(process.exitCode ?? 0), stdout, stderr };
  } finally {
    process.stdout.write = realOut;
    process.stderr.write = realErr;
    process.exitCode = priorExit;
  }
}

async function dispatchBatchItem(item: BatchItem, common: readonly string[], token: string, signal: AbortSignal,
  binding?: DevTranscodeBinding): Promise<BatchItemOutcome> {
  return runBatchCliCommand([...item.command.split(' '), ...item.flags], common, token, signal, binding);
}

interface BatchInvocation {
  readonly endpoint: string;
  readonly tenant: string;
  readonly principal: string;
  readonly file: string;
  readonly confirmation: string;
  readonly report?: string;
}

function parseBatchInvocation(argv: readonly string[], inspect: boolean): BatchInvocation {
  const allowed = new Set(['--endpoint', '--tenant', '--principal', '--file', '--confirm-sha256']);
  if (inspect) allowed.add('--report');
  const values = new Map<string, string>();
  for (let index = 2; index < argv.length; index += 2) {
    const option = argv[index];
    const value = argv[index + 1];
    if (!allowed.has(option) || value === undefined || value.startsWith('--') || values.has(option)) {
      throw new Error('Invalid or unknown command option.');
    }
    values.set(option, value);
  }
  for (const required of ['--endpoint', '--tenant', '--principal', '--file', '--confirm-sha256', ...(inspect ? ['--report'] : [])]) {
    if (!values.has(required)) throw new Error(`Missing required option ${required}.`);
  }
  for (const option of ['--tenant', '--principal']) {
    if (!OPAQUE_ID_PATTERN.test(values.get(option)!)) {
      throw new Error(`${option.slice(2)} must be a PDP-1 opaque ID of 1 to 128 characters.`);
    }
  }
  return {
    endpoint: values.get('--endpoint')!,
    tenant: values.get('--tenant')!,
    principal: values.get('--principal')!,
    file: values.get('--file')!,
    confirmation: values.get('--confirm-sha256')!,
    ...(inspect ? { report: values.get('--report')! } : {}),
  };
}

async function runBatchCommand(argv: readonly string[], token: string | undefined): Promise<void> {
  const inspect = argv[1] === 'inspect';
  const command = inspect ? 'batch inspect' : 'batch run';
  const commandIds = { [command]: inspect ? 'media.cli.local-development.batch.inspect' : BATCH_COMMAND_ID };
  let invocation: BatchInvocation;
  try {
    invocation = parseBatchInvocation(argv, inspect);
  } catch (error) {
    writeError('INVALID_INVOCATION', `${error instanceof Error ? error.message : 'Invalid invocation'} ${LOCAL_DEVELOPMENT_USAGE}`,
      {}, 2, command, commandIds);
    return;
  }

  const bearerToken = token?.trim();
  if (!bearerToken) {
    writeError('MISSING_AUTH_TOKEN', 'Set GHATANA_MEDIA_BEARER_TOKEN in the environment; credentials are never accepted as command arguments.', {}, 2, command, commandIds);
    return;
  }
  if (/[\u0000-\u001f\u007f]/u.test(bearerToken) || !/^[A-Za-z0-9._~+/_-]+=*$/u.test(bearerToken)) {
    writeError('INVALID_CONFIGURATION', 'GHATANA_MEDIA_BEARER_TOKEN is not a valid bearer credential.', {}, 2, command, commandIds);
    return;
  }
  if (!hasLocalIdentityClaims(bearerToken, invocation.tenant, invocation.principal, command)) {
    writeError('LOCAL_DEV_IDENTITY_REJECTED',
      'The local-development CLI requires a current DEV_ONLY identity or configured OIDC identity matching tenant and principal.',
      {}, 3, command, commandIds);
    return;
  }
  try {
    parseRequestTimeout(process.env.GHATANA_MEDIA_REQUEST_TIMEOUT_MS);
  } catch (error) {
    writeError('INVALID_CONFIGURATION', error instanceof Error ? error.message : 'Request timeout configuration is invalid.', {}, 2, command, commandIds);
    return;
  }

  let endpoint: string;
  try {
    endpoint = validateLocalDevelopmentEndpoint(invocation.endpoint);
  } catch {
    writeError('LOCAL_DEV_ENDPOINT_REQUIRED', 'The local-development CLI only accepts a valid loopback Media endpoint.', {}, 3, command, commandIds);
    return;
  }
  if (!/^sha256:[0-9a-f]{64}$/u.test(invocation.confirmation)) {
    writeError('BATCH_PLAN_CONFIRMATION_INVALID', 'Confirmation must be sha256 followed by 64 lowercase hexadecimal characters.', {}, 2, command, commandIds);
    return;
  }

  let fileBytes: Buffer;
  try {
    fileBytes = await readBatchFileBytes(invocation.file);
  } catch (error) {
    if (error instanceof BatchValidationError) {
      writeError(error.code, error.message, { jsonPath: error.path }, 2, command, commandIds);
    } else {
      writeError('BATCH_FILE_INVALID', 'Batch file could not be safely read.', {}, 2, command, commandIds);
    }
    return;
  }
  const planFingerprint = `sha256:${createHash('sha256').update(fileBytes).digest('hex')}`;
  if (planFingerprint !== invocation.confirmation) {
    writeError('BATCH_PLAN_CONFIRMATION_INVALID', 'Confirmation does not match the exact batch file bytes.', {}, 2, command, commandIds);
    return;
  }
  let items: readonly BatchItem[];
  let binding: DevTranscodeBinding | undefined;
  try {
    items = parseBatch(decodeBatchFile(fileBytes));
    binding = await loadDevTranscodeBinding(invocation.tenant, invocation.principal);
    const common = ['--endpoint', endpoint, '--tenant', invocation.tenant, '--principal', invocation.principal];
    // Validate every command through the existing single-command parser before any item is dispatched.
    for (const [index, item] of items.entries()) {
      try {
        parseArguments([...item.command.split(' '), ...common, ...item.flags], 'local-development');
        if (binding && item.options['job-type'] === 'TRANSCODE') {
          binding.request(item.options.artifact, item.options['request-id']);
        }
      } catch (error) {
        throw new BatchValidationError('BATCH_SCHEMA_INVALID',
          `items[${index}].options failed job-submit validation: ${error instanceof Error ? error.message : 'invalid item'}`,
          `items[${index}].options`);
      }
    }
  } catch (error) {
    if (error instanceof BatchValidationError) {
      writeError(error.code, error.message, { jsonPath: error.path }, 2, command, commandIds);
    } else {
      writeError('BATCH_SCHEMA_INVALID', 'Batch file could not be safely read and validated.', {}, 2, command, commandIds);
    }
    return;
  }

  const common = ['--endpoint', endpoint, '--tenant', invocation.tenant, '--principal', invocation.principal];
  const controller = new AbortController();
  const onInterrupt = () => controller.abort();
  process.on('SIGINT', onInterrupt);
  try {
    let saved: unknown;
    if (inspect) {
      try { saved = JSON.parse(decodeBatchFile(await readBatchFileBytes(invocation.report!))) as unknown; }
      catch { writeError('BATCH_REPORT_INVALID', 'Saved batch report could not be safely read.', {}, 2, command, commandIds); return; }
    }
    const context = { planFingerprint, tenantId: invocation.tenant, principalId: invocation.principal, signal: controller.signal };
    let jobList: ReturnType<ReturnType<typeof createMediaCanonicalClient>['listJobs']> | undefined;
    const findJobId = async (requestId: string): Promise<string | undefined> => {
      if (!hasLocalIdentityClaims(bearerToken, invocation.tenant, invocation.principal, 'job get')) return undefined;
      const client = createMediaCanonicalClient({
        baseUrl: endpoint, tenantId: invocation.tenant,
        requestTimeoutMs: parseRequestTimeout(process.env.GHATANA_MEDIA_REQUEST_TIMEOUT_MS),
        defaultHeaders: { 'X-Principal-Id': invocation.principal },
        getAccessToken: () => bearerToken,
        fetchImpl: (input, init) => fetch(input, { ...init, redirect: 'error' }),
      });
      // The list is a bounded owner-scoped snapshot. Absence is not proof of no submission.
      jobList ??= client.listJobs({ limit: 1000, signal: controller.signal });
      const matches = (await jobList).jobs.filter(job => job.requestId === requestId);
      return matches.length === 1 ? matches[0]!.jobId : undefined;
    };
    let report;
    try {
      report = inspect
        ? await inspectBatch(items, saved, { ...context, findJobId, readJob: (jobId, requestId) =>
          runBatchCliCommand(['job', 'get', '--job', jobId, '--request-id', requestId], common, bearerToken, controller.signal) })
        : await runBatch(items, { ...context, dispatch: item => dispatchBatchItem(item, common, bearerToken, controller.signal, binding) });
    } catch (error) {
      if (error instanceof BatchValidationError) { writeError(error.code, error.message, {}, 2, command, commandIds); return; }
      throw error;
    }
    if (containsCredential(report.document, bearerToken)) {
      writeError('INVALID_MEDIA_RESPONSE', 'Batch output contained credential material and was withheld.', {}, 1, command, commandIds);
      return;
    }
    process.stdout.write(`${JSON.stringify(report.document)}\n`);
    process.exitCode = batchProcessExitCode(report.document.summary, report.exitCode, controller.signal.aborted);
  } finally {
    process.removeListener('SIGINT', onInterrupt);
  }
}

async function run(
  argv: readonly string[],
  token: string | undefined,
  channel: CliChannel,
  signal?: AbortSignal,
  fromBatchRun = false,
  batchBinding?: DevTranscodeBinding,
): Promise<void> {
  const command = `${argv[0] ?? ''} ${argv[1] ?? ''}`;
  if (channel === 'local-development' && (command === 'batch run' || command === 'batch inspect')) {
    await runBatchCommand(argv, token);
    return;
  }
  const commandIds = channel === 'production' ? PRODUCTION_COMMAND_IDS : LOCAL_DEVELOPMENT_COMMAND_IDS;
  const usage = channel === 'production' ? PRODUCTION_USAGE : LOCAL_DEVELOPMENT_USAGE;
  // The finite command-ID map is the admission boundary for every dispatch path.
  if (!Object.hasOwn(commandIds, command)) {
    writeError('INVALID_INVOCATION', `Unknown command. ${usage}`, {}, 2, command, commandIds);
    return;
  }
  if (channel === 'production'
    && (command === 'job list' || command === 'job reconcile-recovered-outcome')) {
    // Source-bound production readback/reconciliation remains closed until the exact host contract is admitted.
    writeError(
      'NOT_ADMITTED',
      'This production CLI operation is not admitted for the current runtime.',
      {},
      3,
      command,
      commandIds,
    );
    return;
  }
  // Parse and reject unsupported command identities before reading credentials
  // or constructing an authenticated transport.
  let args: Arguments;
  try { args = parseArguments(argv, channel); }
  catch (error) {
    writeError(
      'INVALID_INVOCATION',
      `${error instanceof Error ? error.message : 'Invalid invocation'} ${usage}`,
      {},
      2,
      `${argv[0] ?? ''} ${argv[1] ?? ''}`,
      commandIds,
    );
    return;
  }
  if (channel === 'production' && (args.command === 'job submit' || args.command === 'job cancel')) {
    writeError(
      'NOT_ADMITTED',
      'This production CLI operation is not admitted for the current runtime.',
      {},
      3,
      args.command,
      commandIds,
    );
    return;
  }
  const bearerToken = token?.trim();
  if (!bearerToken) {
    writeError('MISSING_AUTH_TOKEN', 'Set GHATANA_MEDIA_BEARER_TOKEN in the environment; credentials are never accepted as command arguments.', {}, 2, args.command, commandIds);
    return;
  }
  if (/[\u0000-\u001f\u007f]/u.test(bearerToken)) {
    writeError('INVALID_CONFIGURATION', 'GHATANA_MEDIA_BEARER_TOKEN contains characters that cannot be sent in an HTTP header.', {}, 2, args.command, commandIds);
    return;
  }
  // JWT/JWS base64url segments may contain `_`; accept the full bearer-token
  // alphabet so valid DEV_ONLY credentials are not rejected client-side.
  if (!/^[A-Za-z0-9._~+/_-]+=*$/u.test(bearerToken)) {
    writeError('INVALID_CONFIGURATION', 'GHATANA_MEDIA_BEARER_TOKEN is not a valid bearer credential.', {}, 2, args.command, commandIds);
    return;
  }
  const batchScopedOidcSubmit = (fromBatchRun || (channel === 'local-development'
    && args.values['--job-type'] === 'TRANSCODE'
    && process.env.GHATANA_MEDIA_DEV_TRANSCODE_BINDING !== undefined)) && args.command === 'job submit'
    && hasConfiguredOidcIdentityClaims(bearerToken, args.tenant, args.principal);
  if (channel === 'local-development'
    && !hasLocalIdentityClaims(bearerToken, args.tenant, args.principal, args.command)
    && !batchScopedOidcSubmit) {
    writeError(
      'LOCAL_DEV_IDENTITY_REJECTED',
      'The local-development CLI requires a current DEV_ONLY identity or configured OIDC identity matching tenant and principal.',
      {},
      3,
      args.command,
      commandIds,
    );
    return;
  }
  let requestTimeoutMs: number;
  try { requestTimeoutMs = parseRequestTimeout(process.env.GHATANA_MEDIA_REQUEST_TIMEOUT_MS); }
  catch (error) {
    writeError('INVALID_CONFIGURATION', error instanceof Error ? error.message : 'Request timeout configuration is invalid.', {}, 2, args.command, commandIds);
    return;
  }
  let endpoint: string;
  try {
    endpoint = channel === 'local-development'
      ? validateLocalDevelopmentEndpoint(args.endpoint)
      : validateEndpoint(args.endpoint);
  }
  catch (error) {
    if (channel === 'local-development') {
      writeError('LOCAL_DEV_ENDPOINT_REQUIRED', 'The local-development CLI only accepts a valid loopback Media endpoint.', {}, 3, args.command, commandIds);
    } else {
      writeError('INVALID_ENDPOINT', error instanceof Error ? error.message : 'Endpoint is invalid.', {}, 2, args.command, commandIds);
    }
    return;
  }

  let knownUploadId: string | undefined;
  let knownArtifactId: string | undefined;
  let knownJobId: string | undefined;
  try {
    const config = {
      baseUrl: endpoint,
      tenantId: args.tenant,
      requestTimeoutMs,
      defaultHeaders: { 'X-Principal-Id': args.principal },
      getAccessToken: () => bearerToken,
      fetchImpl: (input: RequestInfo | URL, init?: RequestInit) => fetch(input, { ...init, redirect: 'error' }),
    };
    if (args.command === 'artifact inspect') {
      const artifact = await createMediaOperationClient(config).getArtifact(args.values['--artifact']!);
      writeArtifact(artifact, bearerToken, args.command, commandIds);
      return;
    }
    if (channel === 'local-development' && args.command === 'artifact get') {
      const request = parseExactArtifactVersionRequest(args.values['--request-json']!);
      const result = await new MediaDevArtifactMetadataClient(config)
        .inspectArtifactVersion(request.artifactId, request.artifactVersionId);
      if (containsCredential(result, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned an artifact-version result containing credential material.',
          {}, 1, args.command, commandIds);
        return;
      }
      process.stdout.write(`${JSON.stringify({
        schemaVersion: 'media.cli-result.v1',
        commandId: commandIds[args.command],
        result: canonicalizeJsonValue(result),
      })}\n`);
      return;
    }
    if (channel === 'local-development' && args.command === 'job reconcile-recovered-outcome') {
      const request = parseExactRecoveredOutcomeRequest(args.values['--request-json']!);
      const reconciliation = await new MediaDevOnlyRecoveredOutcomeClient(config).reconcile(request, signal);
      if (containsCredential(reconciliation, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned a recovered-outcome result containing credential material.',
          { jobId: request.jobId, requestId: request.requestId }, 1, args.command, commandIds);
        return;
      }
      process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1',
        commandId: commandIds[args.command], reconciliation: canonicalizeJsonValue(reconciliation) })}\n`);
      if (reconciliation.outcome === 'UNKNOWN_OUTCOME') process.exitCode = JOB_NOT_FINAL_EXIT_CODE;
      return;
    }
    if (args.command === 'artifact upload') {
      const artifact = await uploadArtifact(args, endpoint, bearerToken, requestTimeoutMs, (uploadId) => {
        knownUploadId = uploadId;
      }, (artifactId) => { knownArtifactId = artifactId; });
      writeArtifact(artifact, bearerToken, args.command, commandIds,
        { ...(knownUploadId === undefined ? {} : { uploadId: knownUploadId }),
          ...(knownArtifactId === undefined ? {} : { artifactId: knownArtifactId }) });
      return;
    }
    if (channel === 'local-development' && args.command === 'job cancel') {
      const cancellation = await new MediaDevOnlyJobCancellationClient(config).cancelJob(
        args.values['--job']!,
        {
          requestId: args.values['--request-id']!,
          ...(args.values['--expected-version'] === undefined
            ? {}
            : { expectedVersion: Number(args.values['--expected-version']) }),
        },
      );
      if (containsCredential(cancellation, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned a cancellation response containing credential material.', {}, 1, args.command, commandIds);
        return;
      }
      process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1', commandId: commandIds[args.command], cancellation: canonicalizeJsonValue(cancellation) })}\n`);
      return;
    }
    if (channel === 'local-development' && DEV_RENDER_EXPORT_COMMANDS.has(args.command)) {
      const devClient = new MediaDevOnlyRenderExportClient(config);
      if (args.command === 'project render' || args.command === 'project render-get') {
        const render = args.command === 'project render'
          ? await devClient.renderProject(args.values['--project-id']!, {
            requestId: args.values['--request-id']!, revisionId: args.values['--revision-id']!,
            timelineId: args.values['--timeline-id']!, width: Number(args.values['--width']),
            height: Number(args.values['--height']), framesPerSecond: Number(args.values['--fps']),
            ...(args.values['--format'] === undefined ? {} : { format: args.values['--format'] as DevRenderFormat }),
          })
          : await devClient.getRender(args.values['--project-id']!, args.values['--render-id']!);
        if (containsCredential(render, bearerToken)) {
          writeError('INVALID_MEDIA_RESPONSE', 'Media returned a render response containing credential material.',
            mutationExtra(args), 1, args.command, commandIds);
          return;
        }
        process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1', commandId: commandIds[args.command], render: canonicalizeJsonValue(render) })}\n`);
        return;
      }
      const exported = args.command === 'export create'
        ? await devClient.createExport({
          requestId: args.values['--request-id']!, artifactId: args.values['--artifact-id']!,
          artifactVersionId: args.values['--artifact-version-id']!, destinationId: args.values['--destination-id']!,
        })
        : await devClient.getExport(args.values['--request-id']!);
      if (containsCredential(exported, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned an export response containing credential material.',
          mutationExtra(args), 1, args.command, commandIds);
        return;
      }
      const view = canonicalizeJsonValue(exported satisfies DevExportResult);
      if (!exported.destinationConfirmed) {
        // Never report confirmation without the destination receipt: surface this on stderr with a distinct exit code.
        writeError('EXPORT_NOT_CONFIRMED',
          'The destination has not confirmed this export. Retry export create with the same request ID to reconcile; no receipt exists.',
          { requestId: exported.requestId, export: view }, EXPORT_NOT_CONFIRMED_EXIT_CODE, args.command, commandIds);
        return;
      }
      process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1', commandId: commandIds[args.command], export: view })}\n`);
      return;
    }
    const canonical = createMediaCanonicalClient(config);
    if (channel === 'production' && args.command === 'job cancel') {
      const request = {
        requestId: args.values['--request-id']!,
        expectedJobVersion: Number(args.values['--expected-version']),
        ...(args.values['--reason'] === undefined
          ? {} : { reason: args.values['--reason'] as 'USER_REQUEST' | 'POLICY_CHANGE' | 'ADMINISTRATIVE_STOP' }),
      };
      let cancellation: CanonicalJobCancellationResponse;
      try {
        cancellation = await canonical.cancelJob(args.values['--job']!, request);
      } catch (failure) {
        if (!(failure instanceof MediaOperationAmbiguousError)) throw failure;
        try {
          const readback = await canonical.getJob(args.values['--job']!);
          if (!cancellationRequestMatchesJob(readback, args)) {
            writeError('OUTCOME_UNKNOWN',
              'Cancellation acknowledgement was lost and no matching durable request was visible. Reconcile the same job and request ID; do not issue a new cancellation request.',
              { jobId: args.values['--job'], requestId: request.requestId, finality: 'UNKNOWN',
                reconcilePath: `/api/v1/jobs/${args.values['--job']}`, automaticRetryAllowed: false },
              JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
            return;
          }
          if (containsCredential(readback, bearerToken)) {
            writeError('INVALID_MEDIA_RESPONSE', 'Media returned a job response containing credential material.',
              { jobId: args.values['--job'], requestId: request.requestId }, 1, args.command, commandIds);
            return;
          }
          if (TERMINAL_JOB_STATES.has(readback.status)) {
            process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1',
              commandId: commandIds[args.command], cancellation: {
                state: 'ALREADY_TERMINAL', requestId: request.requestId,
                currentJobState: readback.status, reconcilePath: `/api/v1/jobs/${args.values['--job']}`,
                automaticRetryAllowed: false, job: canonicalizeJsonValue(readback),
              } })}\n`);
            return;
          }
          const cancellationRequest = readback.result.cancellationRequest as Record<string, unknown>;
          const state = cancellationRequest.providerOutcome === 'UNKNOWN'
            || cancellationRequest.providerOutcome === 'DISPATCH_STARTED' ? 'UNKNOWN_OUTCOME' : 'CANCEL_REQUESTED';
          writeError('OUTCOME_UNKNOWN',
            'The same cancellation request is durably recorded, but the job is not terminal. Reconcile the same job; do not submit another cancellation identity.',
            { jobId: readback.jobId, requestId: request.requestId, state, currentJobState: readback.status,
              reconcilePath: `/api/v1/jobs/${readback.jobId}`, automaticRetryAllowed: false,
              cancellationRequest: canonicalizeJsonValue(cancellationRequest), job: canonicalizeJsonValue(readback) },
            JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
          return;
        } catch (readbackFailure) {
          if (readbackFailure instanceof MediaOperationAmbiguousError) {
            // A failed GET cannot settle the already-dispatched cancellation request.
          }
          throw failure;
        }
      }
      if (containsCredential(cancellation, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned a cancellation response containing credential material.',
          { requestId: request.requestId }, 1, args.command, commandIds);
        return;
      }
      process.stdout.write(`${JSON.stringify({ schemaVersion: 'media.cli-result.v1',
        commandId: commandIds[args.command], cancellation: canonicalizeJsonValue(cancellation) })}\n`);
      if (cancellation.state === 'UNKNOWN_OUTCOME') process.exitCode = JOB_NOT_FINAL_EXIT_CODE;
      return;
    }
    const awaitMs = Number(args.values['--await-finality-ms'] ?? 0);
    const readJob = (jobId: string, readSignal = signal) => args.values['--request-id'] === undefined || args.command === 'job submit'
      ? canonical.getJob(jobId, readSignal)
      : canonical.getJobByRequest(jobId, args.values['--request-id'], readSignal);
    const transcodeBinding = channel === 'local-development' && args.command === 'job submit'
      && args.values['--job-type'] === 'TRANSCODE'
      ? (fromBatchRun ? batchBinding : await loadDevTranscodeBinding(args.tenant, args.principal)) : undefined;
    let job = args.command === 'job submit' && transcodeBinding !== undefined
      ? await (async () => {
        if (args.values['--provider-hint'] !== undefined) throw new Error('A pinned transcode binding cannot use a provider hint.');
        const request = transcodeBinding.request(args.values['--artifact']!, args.values['--request-id']!);
        const receipt = await canonical.submitTranscodeJob(request, signal);
        knownJobId = receipt.jobId;
        const observed = await canonical.getJob(receipt.jobId, signal);
        if (observed.jobId !== receipt.jobId || observed.requestId !== request.requestId
          || observed.artifactId !== args.values['--artifact'] || observed.jobType !== 'TRANSCODE'
          || observed.requestFingerprint !== receipt.requestFingerprint) {
          throw new MediaOperationAmbiguousError('/api/v2/jobs', new Error('Transcode readback differs.'),
            { requestId: request.requestId, requestKey: request.requestId });
        }
        return observed;
      })()
      : args.command === 'job submit'
      ? await canonical.submitJob({
        requestId: args.values['--request-id']!, correlationId: `cli-${args.values['--request-id']!}`.slice(0, 128),
        artifactId: args.values['--artifact']!,
        jobType: (args.values['--job-type'] ?? 'TRANSCODE') as 'TRANSCODE',
        ...(args.values['--provider-hint'] === undefined ? {} : { providerHint: args.values['--provider-hint'] }),
        idempotencyKey: args.values['--request-id']!,
      }, signal)
      : await readJob(args.values['--job']!);
    if (args.command === 'job submit' && !containsCredential(job.jobId, bearerToken)) knownJobId = job.jobId;
    // A 202/ACCEPTED/RUNNING observation is never finality. With --await-finality-ms the same read is
    // repeated until the job is COMPLETED, FAILED or CANCELLED or the bound elapses (then JOB_NOT_FINAL).
    const deadline = performance.now() + awaitMs;
    while (awaitMs > 0 && !TERMINAL_JOB_STATES.has(job.status) && performance.now() < deadline) {
      await delay(Math.min(FINALITY_POLL_MS, Math.max(1, deadline - performance.now())), undefined, { signal });
      const remaining = Math.ceil(deadline - performance.now());
      if (remaining <= 0) break;
      const pollDeadline = AbortSignal.timeout(remaining);
      const pollSignal = signal === undefined ? pollDeadline : AbortSignal.any([signal, pollDeadline]);
      let observed: typeof job;
      try {
        observed = await readJob(job.jobId, pollSignal);
      } catch (failure) {
        if (pollDeadline.aborted && !signal?.aborted) break;
        throw failure;
      }
      if (pollDeadline.aborted || performance.now() >= deadline) break;
      if (observed.requestId !== job.requestId
        || observed.requestFingerprint !== job.requestFingerprint
        || observed.artifactId !== job.artifactId
        || observed.expectedArtifactVersion !== job.expectedArtifactVersion
        || observed.jobType !== job.jobType
        || observed.createdAt !== job.createdAt
        || observed.version < job.version
        || (observed.version === job.version && !isDeepStrictEqual(observed, job))) {
        writeError('OUTCOME_UNKNOWN',
          'The job readback changed identity or returned inconsistent progress. Reconcile the same job without resubmitting.',
          { finality: 'UNKNOWN', ...(containsCredential([job.jobId, job.requestId], bearerToken)
            ? {} : { jobId: job.jobId, requestId: job.requestId }) },
          JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
        return;
      }
      job = observed;
    }
    if (awaitMs > 0 && !TERMINAL_JOB_STATES.has(job.status)) {
      if (containsCredential(job, bearerToken)) {
        writeError('INVALID_MEDIA_RESPONSE', 'Media returned a job response containing credential material.', {}, 1, args.command, commandIds);
        return;
      }
      writeError('JOB_NOT_FINAL', 'The job did not reach COMPLETED, FAILED or CANCELLED within the bound; finality is UNKNOWN. Re-read the same job to resume; do not submit a new request.',
        { jobId: job.jobId, requestId: job.requestId, observedStatus: job.status, finality: 'UNKNOWN' },
        JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
      return;
    }
    const jobWritten = writeJob(job, bearerToken, args.command, commandIds);
    if (jobWritten && channel === 'production'
      && (args.command === 'job get' || args.command === 'job submit')
      && job.status === 'OUTCOME_UNKNOWN') {
      // The GET succeeded, but its observed job outcome is explicitly unresolved.
      // Preserve the structured observation on stdout while making automation fail closed.
      process.exitCode = JOB_NOT_FINAL_EXIT_CODE;
    }
  } catch (error) {
    if (signal?.aborted && args.command === 'job submit') {
      writeError('OUTCOME_UNKNOWN',
        'Local observation was interrupted. Reconcile this exact request ID; the interruption did not cancel the job.',
        { requestId: args.values['--request-id']!, finality: 'UNKNOWN',
          ...(knownJobId === undefined ? {} : { jobId: knownJobId }) },
        JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
      return;
    }
    if (args.command === 'job submit' && knownJobId !== undefined) {
      writeError('OUTCOME_UNKNOWN',
        'The submission returned a job ID, but finality readback failed. Reconcile the same job without resubmitting.',
        { requestId: args.values['--request-id']!, jobId: knownJobId, finality: 'UNKNOWN' },
        JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
      return;
    }
    if (error instanceof MediaOperationAmbiguousError) {
      if (args.command === 'job reconcile-recovered-outcome') {
        const request = parseExactRecoveredOutcomeRequest(args.values['--request-json']!);
        writeError('OUTCOME_UNKNOWN',
          'Recovered-outcome reconciliation may have committed. Replay the exact same request JSON to read or resume its durable result; do not change the request ID or expected version.',
          { jobId: request.jobId, requestId: request.requestId, finality: 'UNKNOWN' },
          JOB_NOT_FINAL_EXIT_CODE, args.command, commandIds);
      } else if (DEV_MUTATING_COMMANDS.has(args.command)) {
        writeError('OUTCOME_UNKNOWN', 'The operation may have taken effect. Reconcile with the same request ID and idempotency key; do not submit a new request identity.',
          { requestId: args.values['--request-id'] },
          channel === 'production' && args.command === 'job submit' ? JOB_NOT_FINAL_EXIT_CODE : 1,
          args.command, commandIds);
      } else if (args.command === 'artifact upload') {
        const checkpointError = error.cause;
        if (knownUploadId === undefined && checkpointError instanceof MediaUploadCheckpointError
          && OPAQUE_ID_PATTERN.test(checkpointError.uploadId) && !containsCredential(checkpointError.uploadId, bearerToken)) {
          knownUploadId = checkpointError.uploadId;
        }
        writeError('OUTCOME_UNKNOWN', knownUploadId === undefined
          ? 'Upload begin may have taken effect, but no upload ID was returned. Do not retry until the outcome can be reconciled.'
          : 'Upload may have taken effect. Do not retry; reconcile the known upload session before continuing.',
        { ...(knownUploadId === undefined ? {} : { uploadId: knownUploadId }),
          ...(knownArtifactId === undefined ? {} : { artifactId: knownArtifactId }) }, 1, args.command, commandIds);
      } else {
        writeError(args.command === 'job cancel' ? 'OUTCOME_UNKNOWN' : 'OBSERVATION_UNAVAILABLE',
          args.command === 'job cancel'
            ? 'Cancellation may have been durably reserved or dispatched. Reuse the same request ID to reconcile; do not issue a new cancellation request.'
            : 'No observation was received. Check endpoint availability before requesting another read.',
          args.command === 'job cancel' ? { requestId: args.values['--request-id'] } : {}, 1, args.command, commandIds);
      }
      return;
    }
    if (error instanceof LocalUploadSourceError) {
      const extra = knownUploadId === undefined ? {} : { uploadId: knownUploadId };
      const message = error.code === 'LOCAL_SOURCE_CHANGED'
        ? 'The upload source changed while it was being read. Completion was not attempted; inspect the known upload session before any retry.'
        : error.code === 'LOCAL_FILE_INVALID'
          ? 'Upload source must be a readable regular file with a size in the supported range.'
          : 'The upload source could not be read completely.';
      writeError(error.code, message, extra, 1, args.command, commandIds);
      return;
    }
    if (error instanceof UploadSessionReadbackMismatchError) {
      writeError('OUTCOME_UNKNOWN', 'Upload-session readback differed from the last confirmed chunk. Completion was not attempted; reconcile the upload ID before proceeding.', { uploadId: knownUploadId }, 1, args.command, commandIds);
      return;
    }
    if (error instanceof ArtifactReadbackMismatchError) {
      writeError('OUTCOME_UNKNOWN', 'The completed artifact did not match durable metadata readback. Inspect the known artifact ID before proceeding.',
        { ...(knownUploadId === undefined ? {} : { uploadId: knownUploadId }),
          ...(knownArtifactId === undefined ? {} : { artifactId: knownArtifactId }) }, 1, args.command, commandIds);
      return;
    }
    if (error instanceof UnsafeUploadSessionIdentityError) {
      writeError(
        'OUTCOME_UNKNOWN',
        'Upload may have taken effect, but Media returned an unsafe upload identity. No identity was included; reconcile through a trusted channel before proceeding.',
        {},
        1,
        args.command,
        commandIds,
      );
      return;
    }
    if (error instanceof MediaClientError) {
      if (channel === 'local-development' && args.command === 'artifact get') {
        const code = ['INVALID_REQUEST', 'ACCESS_DENIED', 'NOT_FOUND_IN_CALLER_SCOPE', 'UNAVAILABLE']
          .includes(error.detail.code)
          ? error.detail.code
          : error.statusCode === 403 ? 'ACCESS_DENIED' : undefined;
        if (code !== undefined) {
          writeError(code, 'The exact artifact-version metadata read did not succeed; no broader lookup was attempted.',
            { statusCode: error.statusCode }, 1, args.command, commandIds);
          return;
        }
      }
      const typed = error.statusCode === undefined ? undefined : error.statusCode === 422
        ? DEV_TYPED_422_PATTERN.test(error.detail.code) : DEV_TYPED_ERROR_CODES[error.statusCode]?.has(error.detail.code);
      if (DEV_RENDER_EXPORT_COMMANDS.has(args.command) && typed) {
        writeError(error.detail.code, 'Media rejected the request with a typed DEV_ONLY error; no success is inferred.', {
          statusCode: error.statusCode, ...mutationExtra(args),
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken),
        }, 1, args.command, commandIds);
      } else if (args.command === 'artifact upload' && knownArtifactId !== undefined) {
        writeError('OUTCOME_UNKNOWN', 'Upload completed, but durable artifact readback was unavailable. Inspect the known artifact ID before retrying.', {
          uploadId: knownUploadId,
          artifactId: knownArtifactId,
          statusCode: error.statusCode,
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken),
        }, 1, args.command, commandIds);
      } else if (channel === 'local-development' && (error.statusCode === 401 || error.statusCode === 403)) {
        // Definitive authentication/authorization refusal: no effect occurred and none is inferred.
        writeError(error.statusCode === 401 ? 'UNAUTHENTICATED' : 'FORBIDDEN',
          error.statusCode === 401
            ? 'Media did not accept the bearer identity; the operation had no effect.'
            : 'Media denied this operation for the token\'s scopes or ownership; the operation had no effect.',
          { statusCode: error.statusCode, ...(SERVER_CODE_PATTERN.test(error.detail.code) ? { serverCode: error.detail.code } : {}),
            ...mutationExtra(args), ...(knownUploadId === undefined ? {} : { uploadId: knownUploadId }),
            ...safeCorrelationExtra(error.detail.correlationId, bearerToken) }, 1, args.command, commandIds);
      } else if (error.statusCode === 404 && error.detail.code === 'ARTIFACT_NOT_FOUND' && args.command === 'artifact inspect') {
        writeError('ARTIFACT_NOT_FOUND', 'Artifact was not visible in the requested tenant and principal scope.', {
          statusCode: 404,
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken),
        }, 1, args.command, commandIds);
      } else if (error.statusCode === 404 && error.detail.code === 'JOB_NOT_FOUND' && args.command.startsWith('job ')) {
        writeError('JOB_NOT_FOUND', 'Job was not visible in the requested tenant and principal scope.', {
          statusCode: 404,
          jobId: args.values['--job'],
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken),
        }, 1, args.command, commandIds);
      } else if (args.command === 'job cancel' && error.statusCode === 409
        && ['VERSION_CONFLICT', 'IDEMPOTENCY_CONFLICT'].includes(error.detail.code)) {
        writeError(error.detail.code, error.detail.code === 'VERSION_CONFLICT'
          ? 'The job version changed before cancellation was reserved. Re-read the job and choose whether to issue a new cancellation request.'
          : 'A different cancellation request already owns this job. Reconcile using the existing request identity before proceeding.',
        { statusCode: 409, requestId: args.values['--request-id'],
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken) }, 1, args.command, commandIds);
      } else if (args.command === 'job cancel' && error.statusCode === 422
        && error.detail.code === 'JOB_CANCELLATION_NOT_ADMITTED') {
        writeError('JOB_CANCELLATION_NOT_ADMITTED', 'This local-development host or provider does not admit job cancellation.',
          { statusCode: 422, requestId: args.values['--request-id'] }, 1, args.command, commandIds);
      } else if (channel === 'local-development' && args.command === 'job submit'
        && (error.statusCode === 400
          || error.statusCode === 409 && ['IDEMPOTENCY_CONFLICT', 'VERSION_CONFLICT'].includes(error.detail.code))) {
        // CanonicalMediaClient.submitJob treats 400 and exact 409 conflicts as definitive rejections.
        // Preserve that no-new-submission result for the batch classifier instead of flattening it to
        // MEDIA_REQUEST_FAILED/OUTCOME_UNKNOWN. A 422 remains ambiguous under the existing client contract.
        const code = error.statusCode === 400 ? 'INVALID_REQUEST' : error.detail.code;
        writeError(code, error.statusCode === 400
          ? 'Media rejected the job submission as invalid; no job was accepted.'
          : 'Media rejected the job submission as a request conflict; no new job was accepted.',
        { statusCode: error.statusCode, ...mutationExtra(args),
          ...(SERVER_CODE_PATTERN.test(error.detail.code) ? { serverCode: error.detail.code } : {}),
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken) },
        1, args.command, commandIds);
      } else {
        writeError('MEDIA_REQUEST_FAILED', 'Media did not return the requested observation; success is not inferred.', {
          statusCode: error.statusCode,
          ...mutationExtra(args),
          ...(knownUploadId === undefined ? {} : { uploadId: knownUploadId }),
          ...safeCorrelationExtra(error.detail.correlationId, bearerToken),
        }, 1, args.command, commandIds);
      }
      return;
    }
    if (error instanceof TypeError && /^Canonical Media (?:artifact|job|upload|DEV_ONLY)/u.test(error.message)) {
      writeError('INVALID_MEDIA_RESPONSE', 'Media returned a response that did not match the canonical runtime DTO.', {
        ...mutationExtra(args),
        ...(args.command === 'artifact upload' && knownUploadId !== undefined ? { uploadId: knownUploadId } : {}),
        ...(args.command === 'artifact upload' && knownArtifactId !== undefined ? { artifactId: knownArtifactId } : {}),
      }, 1, args.command, commandIds);
      return;
    }
    if (error instanceof SyntaxError) {
      writeError('INVALID_MEDIA_RESPONSE', 'Media returned a response that was not valid JSON.', mutationExtra(args), 1, args.command, commandIds);
      return;
    }
    writeError('OBSERVATION_UNAVAILABLE', 'No observation was received. Check endpoint availability before requesting another read.', {}, 1, args.command, commandIds);
  }
}

export function runLocalDevelopmentCli(argv: readonly string[], token: string | undefined): Promise<void> {
  return run(argv, token, 'local-development');
}

function isMainEntrypoint(expectedFileName: string): boolean {
  const argvPath = process.argv[1];
  if (!argvPath) return false;
  try {
    return basename(realpathSync(argvPath)) === expectedFileName;
  } catch {
    return basename(resolve(argvPath)) === expectedFileName;
  }
}

if (isMainEntrypoint('cli.js')) {
  void run(process.argv.slice(2), process.env.GHATANA_MEDIA_BEARER_TOKEN, 'production');
}
