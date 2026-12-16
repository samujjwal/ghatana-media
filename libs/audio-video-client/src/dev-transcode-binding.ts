/** Explicit, deployment-pinned DEV transcode inputs for the existing four-field CLI batch. */
import { createHash } from 'node:crypto';
import type { CanonicalTranscodeJobRequest } from './canonical-operations.js';
import { decodeBatchFile, readBatchFileBytes, rejectDuplicateKeys } from './dev-batch.js';

const opaque = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const version = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const sha256 = /^sha256:[0-9a-f]{64}$/u;
const profileId = 'media.dev.transcode.flac-8khz-mono';
const destination = 'delivery-destination:media.dev.private-artifact-registration:1';

export interface DevTranscodeBinding {
  request(artifact: string, requestId: string): CanonicalTranscodeJobRequest;
}

/** The file is selection input only. The Media host independently authorizes every request. */
export async function loadDevTranscodeBinding(tenant: string, principal: string): Promise<DevTranscodeBinding | undefined> {
  const path = process.env.GHATANA_MEDIA_DEV_TRANSCODE_BINDING;
  const pin = process.env.GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256;
  if (path === undefined && pin === undefined) return undefined;
  const invalid = (): never => { throw new Error('DEV transcode binding is invalid or does not match the request.'); };
  if (!path || !pin || !sha256.test(pin)) return invalid();
  const bytes = await readBatchFileBytes(path);
  if (`sha256:${createHash('sha256').update(bytes).digest('hex')}` !== pin) return invalid();
  let value: unknown;
  try {
    const source = decodeBatchFile(bytes);
    rejectDuplicateKeys(source);
    value = JSON.parse(source) as unknown;
  } catch { return invalid(); }
  const object = (v: unknown, fields: readonly string[]): Record<string, unknown> => {
    if (!v || typeof v !== 'object' || Array.isArray(v) || Object.keys(v).length !== fields.length
      || fields.some(key => !Object.hasOwn(v, key))) return invalid();
    return v as Record<string, unknown>;
  };
  const b = object(value, ['schemaVersion', 'tenantId', 'principalId', 'artifactId', 'artifactVersionId',
    'profileId', 'profileVersion', 'destinationRef', 'configurationDigest', 'maximumDurationMs', 'resourceBudget']);
  const budget = object(b.resourceBudget, ['maximumInputBytes', 'maximumOutputBytes', 'maximumAttempts', 'maximumCostUnits']);
  const bounded = (n: unknown, max: number): number => typeof n === 'number' && Number.isSafeInteger(n) && n >= 1 && n <= max ? n : invalid();
  if (b.schemaVersion !== 'media.dev.transcode-binding.v1' || b.tenantId !== tenant || b.principalId !== principal
    || typeof b.artifactId !== 'string' || !opaque.test(b.artifactId)
    || typeof b.artifactVersionId !== 'string' || !version.test(b.artifactVersionId)
    || b.profileId !== profileId || b.profileVersion !== '1' || b.destinationRef !== destination
    || typeof b.configurationDigest !== 'string' || !sha256.test(b.configurationDigest) || budget.maximumAttempts !== 1) return invalid();
  const input = bounded(budget.maximumInputBytes, 268_435_456);
  const output = bounded(budget.maximumOutputBytes, 1_073_741_824);
  const cost = bounded(budget.maximumCostUnits, 100_000_000);
  const duration = bounded(b.maximumDurationMs, 600_000);
  const artifact = b.artifactId;
  const artifactVersion = b.artifactVersionId;
  const configDigest = b.configurationDigest;
  const encode = (s: string) => Buffer.from(s).toString('base64url');
  const ref = `media-artifact-version:v1:${encode(artifact)}:${encode(artifactVersion)}`;
  return Object.freeze({ request(selected: string, requestId: string): CanonicalTranscodeJobRequest {
    // The request key binds the complete file, so a changed profile cannot silently reuse a plan's key.
    if (selected !== artifact || !requestId.startsWith(`transcode-j24-${pin.slice(7)}-`)
      || !opaque.test(requestId) || requestId.length <= 79) return invalid();
    return {
      operationRef: 'media.operation.job.submit.v1', operationVersion: 1, capabilityRef: 'media.deliver.transcode',
      targetOperationRef: 'media.operation.capability.media-deliver-transcode', targetOperationVersion: 1, requestId,
      typedInputs: [
        { artifactType: 'accepted-media-artifact-or-composition', payload: { kind: 'accepted-media-artifact',
          artifactId: artifact, versionId: artifactVersion, sourceRef: ref } },
        { artifactType: 'requested-delivery-profile-and-destination', payload: { profileId, profileVersion: '1' } },
      ],
      parameters: { destinationRef: destination, deliveryProfileRef: `delivery-profile:${profileId}:1`, expectedSourceVersionRefs: [ref] },
      profile: { profileRef: 'local-ffmpeg-transcode', profileVersion: 'local-ffmpeg-transcode-v1',
        profileVersionRef: `${profileId}:1`, configurationDigest: configDigest },
      fallbackPolicy: { mode: 'DENY', alternatives: [] }, deadline: { maximumDurationMs: duration },
      resourceBudget: { maximumInputBytes: input, maximumOutputBytes: output, maximumAttempts: 1, maximumCostUnits: cost },
      purpose: 'media.deliver.transcode', purposeRef: 'media.deliver.transcode@v1',
    };
  } });
}
