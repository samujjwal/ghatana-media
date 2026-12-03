import {
  MediaCanonicalErrorSchema,
  type MediaCanonicalError,
} from "@audio-video/types/contracts";

export interface RuntimeParser<T> {
  parse(input: unknown): T;
}

interface StatusAwareRuntimeParser<T> {
  parseWithStatus(input: unknown, status: number): T;
}

export interface MediaTransportConfig {
  readonly baseUrl: string;
  readonly tenantId: string;
  readonly fetchImpl?: typeof fetch;
  readonly getAccessToken?: () => string | undefined | Promise<string | undefined>;
  readonly defaultHeaders?: Readonly<Record<string, string>>;
  readonly requestTimeoutMs?: number;
  readonly pollIntervalMs?: number;
  /** Causal context propagated across service boundaries; a fresh request ID is always generated. */
  readonly requestContext?: Readonly<{
    correlationId?: string;
    causationId?: string;
    parentRunId?: string;
    principalDelegation?: string;
  }>;
}

export class MediaClientError extends Error {
  public readonly detail: MediaCanonicalError;
  public readonly statusCode?: number;

  public constructor(detail: MediaCanonicalError, statusCode?: number) {
    super(detail.message);
    this.name = "MediaClientError";
    this.detail = detail;
    this.statusCode = statusCode;
  }
}

/**
 * A mutation was dispatched but no authoritative acknowledgement confirmed its
 * outcome. The result is OUTCOME_UNKNOWN, never a clean failure. Callers must
 * not retry blindly; reconcile the durable operation state before proceeding.
 */
export class MediaOperationAmbiguousError extends Error {
  public readonly path: string;
  public readonly requestId?: string;
  public readonly requestKey?: string;
  public constructor(
    path: string,
    cause: unknown,
    identity: { readonly requestId?: string; readonly requestKey?: string } = {},
  ) {
    super(`Media operation outcome is unconfirmed after dispatch on ${path}`);
    this.name = "MediaOperationAmbiguousError";
    this.path = path;
    if (identity.requestId !== undefined) this.requestId = identity.requestId;
    if (identity.requestKey !== undefined) this.requestKey = identity.requestKey;
    this.cause = cause;
  }
}

export class MediaOperationNotAdmittedError extends Error {
  public constructor(public readonly operation: string) {
    super(`Media operation is not admitted by the current server contract: ${operation}`);
    this.name = "MediaOperationNotAdmittedError";
  }
}

export function safeIdentityHeader(name: string, value: string | undefined): string | undefined {
  if (value === undefined) return undefined;
  if (value.length === 0 || value.length > 255 || !/^[\x21-\x7e]+$/u.test(value)) {
    throw new Error(`Invalid media client request identity field: ${name}.`);
  }
  return value;
}

export function boundedPositive(value: number | undefined, fallback: number): number {
  return Number.isFinite(value) && (value ?? 0) > 0
    ? Math.max(1, Math.round(value as number))
    : fallback;
}

export function normalizeBaseUrl(value: string): string {
  const trimmed = value.trim();
  if (!trimmed) throw new Error("Media client baseUrl is required.");
  const maxEndpointUrlChars = 8_192;
  if (trimmed.length > maxEndpointUrlChars) {
    throw new Error(`Media client baseUrl must not exceed ${maxEndpointUrlChars} characters.`);
  }

  let endpoint: URL;
  try { endpoint = new URL(trimmed); }
  catch { throw new Error("Media client baseUrl must be an absolute HTTPS URL (HTTP is allowed only for loopback testing)."); }
  const localHosts = new Set(["localhost", "127.0.0.1", "[::1]"]);
  const loopbackHttp = endpoint.protocol === "http:" && localHosts.has(endpoint.hostname.toLowerCase());
  if ((endpoint.protocol !== "https:" && !loopbackHttp)
    || endpoint.username || endpoint.password || endpoint.search || endpoint.hash) {
    throw new Error("Media client baseUrl must use HTTPS, contain no credentials or query, and use HTTP only on loopback.");
  }

  const rawPath = trimmed.match(/^[A-Za-z][A-Za-z0-9+.-]*:\/\/[^/?#]*(\/[^?#]*)?/u)?.[1] ?? "";
  let decodedRawPath: string;
  try { decodedRawPath = decodeURIComponent(rawPath); }
  catch { throw new Error("Media client baseUrl path is invalid."); }
  if (/[\\\u0000-\u001f\u007f]/u.test(decodedRawPath)
    || decodedRawPath.split("/").some((segment) => segment === "." || segment === "..")) {
    throw new Error("Media client baseUrl path is invalid.");
  }
  let decodedPath: string;
  try { decodedPath = decodeURIComponent(endpoint.pathname); }
  catch { throw new Error("Media client baseUrl path is invalid."); }
  if (/[\\\u0000-\u001f\u007f]/u.test(decodedPath)
    || decodedPath.split("/").some((segment) => segment === "." || segment === "..")) {
    throw new Error("Media client baseUrl path is invalid.");
  }
  return `${endpoint.origin}${endpoint.pathname.replace(/\/+$/u, "")}`;
}

export function linkAbortSignal(source: AbortSignal | undefined, target: AbortController): () => void {
  if (!source) return () => undefined;
  if (source.aborted) {
    target.abort(source.reason);
    return () => undefined;
  }
  const onAbort = (): void => target.abort(source.reason);
  source.addEventListener("abort", onAbort, { once: true });
  return () => source.removeEventListener("abort", onAbort);
}

/** Stop awaiting asynchronous request setup promptly when its signal aborts. */
export function abortable<T>(promise: Promise<T>, signal: AbortSignal): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    let settled = false;
    const cleanup = (): void => signal.removeEventListener("abort", onAbort);
    const onAbort = (): void => {
      if (!settled) {
        settled = true;
        cleanup();
        reject(signal.reason ?? new DOMException("Operation cancelled", "AbortError"));
      }
    };
    // Always observe setup settlement, even if the signal is already aborted.
    // Otherwise a later credential-provider rejection becomes unhandled.
    promise.then(
      (value) => {
        if (!settled) {
          settled = true;
          cleanup();
          resolve(value);
        }
      },
      (failure: unknown) => {
        if (!settled) {
          settled = true;
          cleanup();
          reject(failure);
        }
      },
    );
    if (signal.aborted) {
      onAbort();
      return;
    }
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

export function wait(milliseconds: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(signal.reason ?? new DOMException("Operation cancelled", "AbortError"));
      return;
    }
    let settled = false;
    const cleanup = (): void => signal?.removeEventListener("abort", onAbort);
    const timeout = setTimeout(() => {
      if (settled) return;
      settled = true;
      cleanup();
      resolve();
    }, milliseconds);
    const onAbort = (): void => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      cleanup();
      reject(signal?.reason ?? new DOMException("Operation cancelled", "AbortError"));
    };
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

/**
 * Shared HTTP transport for all Media clients — one authority for header
 * construction, request timeout/abort linkage and canonical error mapping.
 * Bearer tokens come only from the configured credential provider; API keys
 * come only from immutable default headers. Neither credential is accepted
 * as a per-call argument.
 */
export class MediaHttpTransport {
  public readonly baseUrl: string;
  public readonly tenantId: string;
  public readonly requestTimeoutMs: number;
  public readonly pollIntervalMs: number;
  private readonly fetchImpl: typeof fetch;
  private readonly getAccessToken?: MediaTransportConfig["getAccessToken"];
  private readonly defaultHeaders: Readonly<Record<string, string>>;
  private readonly requestContext: NonNullable<MediaTransportConfig["requestContext"]>;

  public constructor(config: MediaTransportConfig) {
    this.baseUrl = normalizeBaseUrl(config.baseUrl);
    this.tenantId = safeIdentityHeader("tenantId", config.tenantId.trim()) ?? "";
    if (!this.tenantId) throw new Error("Media client tenantId is required.");
    const fetchImpl = config.fetchImpl ?? globalThis.fetch;
    if (typeof fetchImpl !== "function") {
      throw new TypeError("a fetch implementation is required");
    }
    // fetch is a Web API with a receiver brand check in browsers. Keeping the
    // default unbound and invoking it as this.fetchImpl(...) gives the
    // MediaHttpTransport instance as `this`, which rejects before dispatch.
    this.fetchImpl = config.fetchImpl === undefined ? fetchImpl.bind(globalThis) : fetchImpl;
    this.getAccessToken = config.getAccessToken;
    // The configured caller identity must not change through an external mutable alias.
    this.defaultHeaders = Object.freeze({ ...config.defaultHeaders });
    this.requestTimeoutMs = boundedPositive(config.requestTimeoutMs, 30_000);
    this.pollIntervalMs = boundedPositive(config.pollIntervalMs, 1_000);
    const requestContext = config.requestContext ?? {};
    this.requestContext = {
      ...(safeIdentityHeader("correlationId", requestContext.correlationId) === undefined
        ? {}
        : { correlationId: requestContext.correlationId }),
      ...(safeIdentityHeader("causationId", requestContext.causationId) === undefined
        ? {}
        : { causationId: requestContext.causationId }),
      ...(safeIdentityHeader("parentRunId", requestContext.parentRunId) === undefined
        ? {}
        : { parentRunId: requestContext.parentRunId }),
      ...(safeIdentityHeader("principalDelegation", requestContext.principalDelegation) === undefined
        ? {}
        : { principalDelegation: requestContext.principalDelegation }),
    };
  }

  /** The caller's immutable default headers — the principal scope never mutates per call. */
  public callerDefaultHeaders(): Readonly<Record<string, string>> {
    return this.defaultHeaders;
  }

  public async headers(
    additions: Readonly<Record<string, string>> = {},
  ): Promise<Headers> {
    const headers = new Headers(this.defaultHeaders);
    const callerPrincipalId = headers.get("X-Principal-Id");
    const callerApiKey = headers.get("X-API-Key");
    // A caller default cannot choose request identity. Operation-specific
    // additions may carry the already-generated ID across an internal retry.
    headers.delete("X-Request-ID");
    // Apply operation-specific headers before restoring the caller's trusted
    // identity/context below. Additions may carry idempotency or stream tokens,
    // but cannot change the authority under which this client was configured.
    for (const [name, value] of Object.entries(additions)) {
      headers.set(name, value);
    }
    headers.set("Accept", "application/json");
    const requestId = crypto.randomUUID();
    const stableRequestId = safeIdentityHeader(
      "requestId", headers.get("X-Request-ID") ?? undefined,
    ) ?? requestId;
    headers.set("X-Request-ID", stableRequestId);
    headers.set("X-Correlation-ID", this.requestContext.correlationId ?? stableRequestId);
    headers.set("X-Tenant-ID", this.tenantId);
    if (this.requestContext.causationId) {
      headers.set("X-Causation-ID", this.requestContext.causationId);
    } else {
      headers.delete("X-Causation-ID");
    }
    if (this.requestContext.parentRunId) {
      headers.set("X-Parent-Run-ID", this.requestContext.parentRunId);
    } else {
      headers.delete("X-Parent-Run-ID");
    }
    if (this.requestContext.principalDelegation) {
      headers.set("X-Ghatana-Delegation", this.requestContext.principalDelegation);
    } else {
      headers.delete("X-Ghatana-Delegation");
    }
    if (callerPrincipalId === null) headers.delete("X-Principal-Id");
    else headers.set("X-Principal-Id", callerPrincipalId);
    // API keys are credentials only when supplied through immutable client
    // configuration. Per-request additions cannot create authentication.
    if (callerApiKey === null) headers.delete("X-API-Key");
    else headers.set("X-API-Key", callerApiKey);
    const token = await this.getAccessToken?.();
    const hasBearerToken = typeof token === "string" && token.trim().length > 0;
    if (hasBearerToken) headers.set("Authorization", `Bearer ${token}`);
    else headers.delete("Authorization");
    if (!hasBearerToken && !callerApiKey?.trim()) {
      throw new Error("Media API authentication is required: configure a bearer-token provider or X-API-Key.");
    }
    return headers;
  }

  /** Validate public raw-transport URLs before attaching configured credentials. */
  private validateRawTarget(input: string): string {
    let configured: URL;
    let target: URL;
    try {
      configured = new URL(this.baseUrl);
      target = new URL(input, configured);
    } catch {
      throw new Error("Media raw request target must be a valid URL on the configured origin.");
    }
    const httpOrigin = (url: URL): boolean => url.protocol === "http:" || url.protocol === "https:";
    if (!httpOrigin(configured) || !httpOrigin(target)
      || configured.origin === "null" || target.origin !== configured.origin
      || configured.username.length > 0 || configured.password.length > 0
      || target.username.length > 0 || target.password.length > 0) {
      throw new Error("Media raw request target must use the configured origin without URL userinfo.");
    }
    return target.toString();
  }

  /** Raw fetch through the shared timeout/abort plumbing, for binary bodies. */
  public async fetchRaw(
    input: string,
    init: RequestInit,
    signal?: AbortSignal,
    onDispatch?: (requestId: string) => void,
  ): Promise<Response> {
    const target = this.validateRawTarget(input);
    const controller = new AbortController();
    const unlink = linkAbortSignal(signal, controller);
    const timeout = setTimeout(
      () => controller.abort(new DOMException("Request timed out", "TimeoutError")),
      this.requestTimeoutMs,
    );
    try {
      if (controller.signal.aborted) {
        throw controller.signal.reason ?? new DOMException("Operation cancelled", "AbortError");
      }
      const requestAdditions = Object.fromEntries(new Headers(init.headers).entries());
      const headers = await abortable(this.headers(requestAdditions), controller.signal);
      const requestedAccept = new Headers(init.headers).get("Accept");
      if (requestedAccept !== null) headers.set("Accept", requestedAccept);
      if (controller.signal.aborted) {
        throw controller.signal.reason ?? new DOMException("Operation cancelled", "AbortError");
      }
      const requestId = headers.get("X-Request-ID") ?? "";
      onDispatch?.(safeIdentityHeader("requestId", requestId) ?? "");
      return await this.fetchImpl(target, {
        ...init, headers, redirect: "error", signal: controller.signal,
      });
    } finally {
      clearTimeout(timeout);
      unlink();
    }
  }

  /** Raw mutation request with credential setup included in timeout/abort control. */
  public async fetchRawMutation<T>(
    input: string,
    init: RequestInit,
    additionalHeaders: Readonly<Record<string, string>>,
    consume: (response: Response) => Promise<T>,
    signal?: AbortSignal,
    onDispatch?: (requestId: string) => void,
  ): Promise<T> {
    const target = this.validateRawTarget(input);
    const controller = new AbortController();
    const unlink = linkAbortSignal(signal, controller);
    const timeout = setTimeout(
      () => controller.abort(new DOMException("Request timed out", "TimeoutError")),
      this.requestTimeoutMs,
    );
    try {
      const headers = await abortable(this.headers(additionalHeaders), controller.signal);
      if (controller.signal.aborted) {
        throw controller.signal.reason ?? new DOMException("Operation cancelled", "AbortError");
      }
      onDispatch?.(safeIdentityHeader("requestId", headers.get("X-Request-ID") ?? undefined) ?? "");
      const response = await this.fetchImpl(target, {
        ...init, headers, redirect: "error", signal: controller.signal,
      });
      // Keep the timeout and caller-abort linkage alive while the consumer
      // reads the response body. A raw mutation is not complete at headers:
      // until its acknowledgement is parsed, a dispatched effect is unknown.
      // Enforce the client deadline even when an injected fetch implementation
      // returns a body reader that does not itself observe AbortSignal.
      return await abortable(Promise.resolve().then(() => consume(response)), controller.signal);
    } finally {
      clearTimeout(timeout);
      unlink();
    }
  }

  public async request<T>(
    method: "GET" | "POST" | "PATCH" | "PUT" | "DELETE",
    path: string,
    body: unknown,
    parser: RuntimeParser<T> | StatusAwareRuntimeParser<T>,
    signal?: AbortSignal,
    additionalHeaders: Readonly<Record<string, string>> = {},
    onDispatch?: (requestId: string) => void,
  ): Promise<T> {
    // Compatibility methods remain exported for source compatibility, but
    // `/api/v1/media/*` has no current route binding. Reject before credential
    // acquisition or fetch so these paths cannot become accidental live APIs.
    if (path.startsWith("/api/v1/media/")) {
      const operation = path === "/api/v1/media/providers/capabilities"
        ? "media.sdk.listProviderCapabilities"
        : path === "/api/v1/media/transcriptions"
          ? "media.sdk.transcribe"
          : path === "/api/v1/media/syntheses"
            ? "media.sdk.synthesize"
            : path === "/api/v1/media/voice-models:train"
              ? "media.sdk.trainVoiceModel"
              : path === "/api/v1/media/voice-conversions"
                ? "media.sdk.convertVoice"
                : path.endsWith(":cancel")
                  ? "media.sdk.cancelOperation"
                  : path.endsWith("/result")
                    ? "media.sdk.getOperationResult"
                    : "media.sdk.getOperation";
      throw new MediaOperationNotAdmittedError(operation);
    }
    // Capture caller-owned request data before credential lookup can yield.
    // The bytes used for this dispatch must not change if the caller mutates
    // a nested object while an asynchronous token provider is resolving.
    const serializedBody = body === undefined ? undefined : JSON.stringify(body);
    const controller = new AbortController();
    const unlink = linkAbortSignal(signal, controller);
    const timeout = setTimeout(
      () => controller.abort(new DOMException("Request timed out", "TimeoutError")),
      this.requestTimeoutMs,
    );
    try {
      const headers = await abortable(this.headers(additionalHeaders), controller.signal);
      if (body !== undefined) headers.set("Content-Type", "application/json");
      // Credential acquisition may be asynchronous. If the caller or request
      // timeout aborts while headers are being prepared, do not enter fetch:
      // no request crossed the dispatch boundary and mutations remain safely
      // distinguishable from OUTCOME_UNKNOWN.
      if (controller.signal.aborted) {
        throw controller.signal.reason ?? new DOMException("Operation cancelled", "AbortError");
      }
      // Callers that perform mutations can distinguish local setup failures
      // from failures after the request may have crossed the network boundary.
      onDispatch?.(safeIdentityHeader("requestId", headers.get("X-Request-ID") ?? undefined) ?? "");
      const response = await abortable(Promise.resolve().then(() => this.fetchImpl(`${this.baseUrl}${path}`, {
        method,
        headers,
        ...(serializedBody === undefined ? {} : { body: serializedBody }),
        redirect: "error",
        signal: controller.signal,
      })), controller.signal);
      // Keep the deadline active through response consumption and validation.
      // Fetch implementations supplied by consumers may not reject body reads
      // when their signal aborts, so race the whole response path explicitly.
      return await abortable((async () => {
        if (!response.ok) throw await this.errorFromResponse(response);
        const payload = response.status === 204 ? undefined : await response.json();
        return "parseWithStatus" in parser
          ? parser.parseWithStatus(payload, response.status)
          : parser.parse(payload);
      })(), controller.signal);
    } finally {
      clearTimeout(timeout);
      unlink();
    }
  }

  public async errorFromResponse(response: Response): Promise<MediaClientError> {
    let value: unknown;
    try {
      value = await response.json();
    } catch {
      value = undefined;
    }
    const parsed = MediaCanonicalErrorSchema.safeParse(value);
    if (parsed.success) return new MediaClientError(parsed.data, response.status);
    if (value && typeof value === "object" && !Array.isArray(value)) {
      const envelope = value as Record<string, unknown>;
      const detail = envelope.error;
      const meta = envelope.meta;
      if (detail && typeof detail === "object" && !Array.isArray(detail)
        && meta && typeof meta === "object" && !Array.isArray(meta)) {
        const error = detail as Record<string, unknown>;
        const metadata = meta as Record<string, unknown>;
        if (typeof error.code === "string" && typeof error.message === "string"
          && typeof error.retryable === "boolean" && typeof metadata.correlationId === "string") {
          return new MediaClientError({
            code: error.code,
            message: error.message,
            correlationId: metadata.correlationId,
            retryable: error.retryable,
            category: response.status === 401 ? "AUTHENTICATION"
              : response.status === 403 ? "AUTHORIZATION"
                : response.status === 409 ? "CONFLICT"
                  : response.status === 429 ? "RATE_LIMIT"
                    : response.status >= 500 ? "INTERNAL" : "VALIDATION",
          }, response.status);
        }
      }
    }
    return new MediaClientError({
      code: `HTTP_${response.status}`,
      message: response.statusText || "Media request failed.",
      correlationId: response.headers.get("x-correlation-id") ?? "not-reported",
      retryable: response.status === 429 || response.status >= 500,
      category:
        response.status === 401
          ? "AUTHENTICATION"
          : response.status === 403
            ? "AUTHORIZATION"
            : response.status === 409
              ? "CONFLICT"
              : response.status === 429
                ? "RATE_LIMIT"
                : response.status >= 500
                  ? "INTERNAL"
                  : "VALIDATION",
      ...(response.headers.get("retry-after")
        ? {
            retryAfterMs:
              Number.parseFloat(response.headers.get("retry-after") ?? "0") *
              1_000,
          }
        : {}),
    }, response.status);
  }
}
