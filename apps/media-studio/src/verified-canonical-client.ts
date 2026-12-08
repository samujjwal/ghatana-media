import { MediaCanonicalClient } from "@audio-video/client/canonical-operations";

export interface VerifiedStudioIdentity {
  readonly tenantId: string;
  readonly principalId: string;
}

/** Bind canonical client scope headers to the identity read back from Media after OIDC sign-in. */
export function createVerifiedStudioCanonicalClient(
  baseUrl: string,
  accessToken: string,
  identity: VerifiedStudioIdentity,
  fetchImpl?: typeof fetch,
): MediaCanonicalClient {
  const tenantId = identity.tenantId.trim();
  const principalId = identity.principalId.trim();
  if (!tenantId || !principalId || !accessToken.trim()) {
    throw new Error("A host-verified tenant, principal, and access token are required.");
  }
  return new MediaCanonicalClient({
    baseUrl,
    tenantId,
    defaultHeaders: { "X-Principal-Id": principalId },
    getAccessToken: () => accessToken,
    ...(fetchImpl ? { fetchImpl } : {}),
  });
}
