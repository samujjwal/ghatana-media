import { sha256 } from "@noble/hashes/sha2.js";

/**
 * Narrow client for the source-defined first-use workspace and project-list routes.
 * This page only asserts token context; the Media host verifies identity and authority.
 */

export const J01_RETURN_TARGET = "media.return.first-use.project-list.v1" as const;
const RETURN_TARGET_KEY = "media.j01.return-target";
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const OPAQUE_TOKEN = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}$/u;
const QUERY_FINGERPRINT = /^sha256:[a-f0-9]{64}$/u;
const IDENTITY_CONTROL = /[\u0000-\u001f\u007f-\u009f]/u;

function isJavaWhitespace(codePoint: number): boolean {
  return (codePoint >= 0x09 && codePoint <= 0x0d)
    || (codePoint >= 0x1c && codePoint <= 0x20)
    || codePoint === 0x1680
    || (codePoint >= 0x2000 && codePoint <= 0x2006)
    || (codePoint >= 0x2008 && codePoint <= 0x200a)
    || codePoint === 0x2028 || codePoint === 0x2029 || codePoint === 0x205f || codePoint === 0x3000;
}

function isBoundedIdentityClaim(value: unknown, maxLength: number): value is string {
  if (typeof value !== "string" || value.length === 0 || value.length > maxLength || IDENTITY_CONTROL.test(value)) return false;
  const codePoints = [...value];
  return !isJavaWhitespace(codePoints[0].codePointAt(0)!)
    && !isJavaWhitespace(codePoints.at(-1)!.codePointAt(0)!);
}

export interface J01IdentityAssertion {
  readonly tenantId: string;
  readonly principalId: string;
}

export interface J01AccessSession extends J01IdentityAssertion {
  readonly accessToken: string;
  readonly expiresAtMs: number;
  /** Resolves the current in-memory OIDC token after any required renewal. */
  readonly getAccessToken?: () => Promise<string>;
}

export interface J01ProjectRecord {
  readonly projectId: string;
  readonly workspaceId: string;
  readonly title: string;
  readonly projectState: string;
  readonly headRevisionId: string;
}

export interface J01ObservedPage extends J01IdentityAssertion {
  readonly outcome: "OBSERVED";
  readonly workspaceId: string;
  readonly queryFingerprint: string;
  readonly snapshotRef: string;
  readonly observedAt: string;
  readonly records: readonly J01ProjectRecord[];
  readonly nextPageToken: string | null;
}

export interface J01UnavailablePage {
  readonly outcome: "UNKNOWN";
  readonly reason: string;
}

export interface J01DeniedPage {
  readonly outcome: "DENIED";
}

export type J01ProjectPage = J01ObservedPage | J01UnavailablePage | J01DeniedPage;

export interface J01PageState {
  readonly outcome: "OBSERVED" | "UNKNOWN" | "DENIED";
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly workspaceId: string | null;
  readonly queryFingerprint: string | null;
  readonly snapshotRef: string | null;
  readonly observedAt: string | null;
  readonly records: readonly J01ProjectRecord[];
  readonly nextPageToken: string | null;
  readonly reason: string | null;
}

export const EMPTY_J01_PAGE: J01PageState = Object.freeze({
  outcome: "UNKNOWN",
  tenantId: null,
  principalId: null,
  workspaceId: null,
  queryFingerprint: null,
  snapshotRef: null,
  observedAt: null,
  records: [],
  nextPageToken: null,
  reason: null,
});

export class J01ApiError extends Error {
  constructor(readonly outcome: "DENIED" | "UNKNOWN", message: string, readonly httpStatus: number | null = null) {
    super(message);
    this.name = "J01ApiError";
  }
}

/** Persists only the fixed in-app return target while the browser visits the identity provider. */
export function preserveJ01ReturnTarget(storage: Pick<Storage, "setItem">): void {
  storage.setItem(RETURN_TARGET_KEY, J01_RETURN_TARGET);
}

/** Returns null when no J-01 navigation is pending and rejects any non-allowlisted value. */
export function consumeJ01ReturnTarget(storage: Pick<Storage, "getItem" | "removeItem">): typeof J01_RETURN_TARGET | null {
  const target = storage.getItem(RETURN_TARGET_KEY);
  storage.removeItem(RETURN_TARGET_KEY);
  if (target === null) return null;
  if (target !== J01_RETURN_TARGET) throw new Error("The saved return destination is not allowed.");
  return target;
}

/**
 * Reads the standard tenant_id, issuer, and subject claims needed for request assertions. The
 * host independently verifies the signed token and requires the tenant header to match its claim.
 * The expected principal uses the same issuer-derived ID as Media's verified-identity contract.
 */
export function readOidcIdentityAssertion(accessToken: string): J01IdentityAssertion | null {
  try {
    const pieces = accessToken.split(".");
    if (pieces.length !== 3 || !pieces[1]) return null;
    const base64 = pieces[1].replace(/-/gu, "+").replace(/_/gu, "/");
    const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
    const payload = JSON.parse(atob(padded)) as Record<string, unknown>;
    const issuer = payload.iss;
    const tenantId = payload.tenant_id;
    const subject = payload.sub;
    if (!isBoundedIdentityClaim(issuer, 255) || !isBoundedIdentityClaim(tenantId, 128)
      || !isBoundedIdentityClaim(subject, 255)) return null;
    const issuerHashPrefix = Array.from(sha256(new TextEncoder().encode(issuer)).subarray(0, 12),
      (byte) => byte.toString(16).padStart(2, "0")).join("");
    const principalId = `oidc:${issuerHashPrefix}:${subject}`;
    return { tenantId, principalId };
  } catch {
    return null;
  }
}

function hasExactKeys(value: Record<string, unknown>, required: readonly string[]): boolean {
  const keys = Object.keys(value);
  return keys.length === required.length && required.every((key) => Object.hasOwn(value, key));
}

function isProjectRecord(value: unknown): value is J01ProjectRecord {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const record = value as Record<string, unknown>;
  return hasExactKeys(record, ["projectId", "workspaceId", "title", "projectState", "headRevisionId"])
    && typeof record.projectId === "string" && OPAQUE_ID.test(record.projectId)
    && typeof record.workspaceId === "string" && OPAQUE_ID.test(record.workspaceId)
    && typeof record.title === "string" && record.title.length >= 1 && record.title.length <= 255
    && typeof record.projectState === "string" && record.projectState.length >= 1 && record.projectState.length <= 64
    && typeof record.headRevisionId === "string" && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(record.headRevisionId);
}

function parseObservedPage(value: unknown, expected: J01IdentityAssertion & { readonly workspaceId: string }): J01ObservedPage | null {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return null;
  const page = value as Record<string, unknown>;
  const required = ["operationRef", "outcome", "tenantId", "principalId", "workspaceId", "queryFingerprint", "snapshotRef", "observedAt", "records", "nextPageToken"];
  if (!hasExactKeys(page, required) || page.operationRef !== "media.operation-slice.list-projects" || page.outcome !== "OBSERVED"
    || page.tenantId !== expected.tenantId || page.principalId !== expected.principalId || page.workspaceId !== expected.workspaceId
    || typeof page.queryFingerprint !== "string" || !QUERY_FINGERPRINT.test(page.queryFingerprint)
    || typeof page.snapshotRef !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$/u.test(page.snapshotRef)
    || typeof page.observedAt !== "string" || !Number.isFinite(Date.parse(page.observedAt))
    || !Array.isArray(page.records) || page.records.length > 1000 || !page.records.every(isProjectRecord)
    || !(page.nextPageToken === null || (typeof page.nextPageToken === "string" && OPAQUE_TOKEN.test(page.nextPageToken)))) return null;
  if (page.records.some((record) => record.workspaceId !== expected.workspaceId)) return null;
  return page as unknown as J01ObservedPage;
}

function parseUnknownPage(value: unknown): J01UnavailablePage | null {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return null;
  const page = value as Record<string, unknown>;
  const allowedReasons = ["AUTHORITY_UNAVAILABLE", "SNAPSHOT_UNAVAILABLE", "PAGE_TOKEN_INVALID", "QUERY_UNAVAILABLE"];
  if (!hasExactKeys(page, ["operationRef", "outcome", "reason"])
    || page.operationRef !== "media.operation-slice.list-projects" || page.outcome !== "UNKNOWN_OBSERVATION"
    || typeof page.reason !== "string" || !allowedReasons.includes(page.reason)) return null;
  return { outcome: "UNKNOWN", reason: page.reason };
}

export class J01FirstUseClient {
  constructor(
    private readonly session: () => J01AccessSession | null,
    private readonly fetcher: typeof fetch = globalThis.fetch,
    private readonly now: () => number = () => Date.now(),
  ) {}

  async confirmWorkspaceSelection(workspaceId: string): Promise<void> {
    const session = await this.currentSession();
    if (!OPAQUE_ID.test(workspaceId)) throw new J01ApiError("UNKNOWN", "Enter a valid workspace ID before continuing.");
    let response: Response;
    try {
      response = await this.fetcher("/api/v1/workspace-context", {
        method: "PUT",
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        headers: {
          Accept: "application/json",
          Authorization: `Bearer ${session.accessToken}`,
          "Content-Type": "application/json",
          "X-Tenant-Id": session.tenantId,
        },
        body: JSON.stringify({ workspaceId }),
      });
    } catch {
      throw new J01ApiError("UNKNOWN", "The host did not confirm this workspace selection.");
    }
    if (response.status === 204) return;
    if (response.status === 403) throw new J01ApiError("DENIED", "Access to this workspace was denied.", response.status);
    throw new J01ApiError("UNKNOWN", "The host did not confirm this workspace selection.", response.status);
  }

  async listProjects(workspaceId: string, pageToken?: string): Promise<J01ProjectPage> {
    let session: J01AccessSession;
    try {
      session = await this.currentSession();
    } catch {
      return { outcome: "UNKNOWN", reason: "AUTHORITY_UNAVAILABLE" };
    }
    if (!OPAQUE_ID.test(workspaceId) || (pageToken !== undefined && !OPAQUE_TOKEN.test(pageToken))) {
      return { outcome: "UNKNOWN", reason: "QUERY_UNAVAILABLE" };
    }
    const query = new URLSearchParams({ workspaceId });
    if (pageToken !== undefined) query.set("pageToken", pageToken);
    let response: Response;
    try {
      response = await this.fetcher(`/api/v1/projects?${query.toString()}`, {
        method: "GET",
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        headers: {
          Accept: "application/json",
          Authorization: `Bearer ${session.accessToken}`,
          "X-Tenant-Id": session.tenantId,
        },
      });
    } catch {
      return { outcome: "UNKNOWN", reason: "AUTHORITY_UNAVAILABLE" };
    }
    if (response.status === 403) return { outcome: "DENIED" };
    if (response.status !== 200) return { outcome: "UNKNOWN", reason: "AUTHORITY_UNAVAILABLE" };
    let body: unknown;
    try { body = await response.json(); } catch { return { outcome: "UNKNOWN", reason: "QUERY_UNAVAILABLE" }; }
    const assertion = { tenantId: session.tenantId, principalId: session.principalId, workspaceId };
    return parseObservedPage(body, assertion)
      ?? parseUnknownPage(body)
      ?? { outcome: "UNKNOWN", reason: "QUERY_UNAVAILABLE" };
  }

  private async currentSession(): Promise<J01AccessSession> {
    const session = this.session();
    if (!session || !session.tenantId || !session.principalId) {
      throw new J01ApiError("UNKNOWN", "Sign in again before using the project list.");
    }
    let accessToken = "";
    try { accessToken = session.getAccessToken ? await session.getAccessToken() : session.accessToken; }
    catch { throw new J01ApiError("UNKNOWN", "Sign in again before using the project list."); }
    if (!accessToken || this.now() >= session.expiresAtMs) {
      throw new J01ApiError("UNKNOWN", "Sign in again before using the project list.");
    }
    return { ...session, accessToken };
  }
}

/** Adds only a whole, context-matching page; every adverse result clears all previously shown rows. */
export function applyJ01ProjectPage(
  current: J01PageState,
  page: J01ProjectPage,
  expected: J01IdentityAssertion & { readonly workspaceId: string },
  reset: boolean,
): J01PageState {
  if (page.outcome === "DENIED") return { ...EMPTY_J01_PAGE, outcome: "DENIED", reason: "ACCESS_DENIED" };
  if (page.outcome === "UNKNOWN") return { ...EMPTY_J01_PAGE, reason: page.reason };
  if (page.tenantId !== expected.tenantId || page.principalId !== expected.principalId || page.workspaceId !== expected.workspaceId
    || page.records.some((record) => record.workspaceId !== expected.workspaceId)) {
    return { ...EMPTY_J01_PAGE, reason: "QUERY_UNAVAILABLE" };
  }
  if (!reset && (current.outcome !== "OBSERVED" || current.tenantId !== page.tenantId || current.principalId !== page.principalId
    || current.workspaceId !== page.workspaceId || current.queryFingerprint !== page.queryFingerprint
    || current.snapshotRef !== page.snapshotRef || current.observedAt !== page.observedAt)) {
    return { ...EMPTY_J01_PAGE, reason: "QUERY_UNAVAILABLE" };
  }
  const existingIds = new Set(reset ? [] : current.records.map((record) => record.projectId));
  if (page.records.some((record) => existingIds.has(record.projectId))) return { ...EMPTY_J01_PAGE, reason: "QUERY_UNAVAILABLE" };
  return {
    outcome: "OBSERVED",
    tenantId: page.tenantId,
    principalId: page.principalId,
    workspaceId: page.workspaceId,
    queryFingerprint: page.queryFingerprint,
    snapshotRef: page.snapshotRef,
    observedAt: page.observedAt,
    records: [...(reset ? [] : current.records), ...page.records],
    nextPageToken: page.nextPageToken,
    reason: null,
  };
}
