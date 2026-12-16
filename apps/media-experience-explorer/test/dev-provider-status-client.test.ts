import { afterEach, describe, expect, it, vi } from "vitest";
import { createDevProviderCatalogClient } from "../src/dev-provider-status-client.js";

afterEach(() => vi.restoreAllMocks());

describe("DEV_ONLY provider catalog client", () => {
  it("allows the host's bounded refresh and lock wait to return a diagnostic", async () => {
    const timeout = vi.spyOn(AbortSignal, "timeout").mockReturnValue(new AbortController().signal);
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ error: { code: "PROVIDER_CATALOG_BUSY", message: "busy" } }), { status: 503 }));
    const catalog = createDevProviderCatalogClient({ origin: "http://127.0.0.1:1", bearerToken: () => "fixture",
      connectionSignal: new AbortController().signal, fetch: fetcher as typeof fetch });
    await expect(catalog.get()).rejects.toMatchObject({ code: "PROVIDER_CATALOG_BUSY", status: 503 });
    expect(timeout).toHaveBeenCalledWith(40_000);
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("still cancels a pending read when the host connection closes", async () => {
    const connection = new AbortController();
    const fetcher = vi.fn(async (_url: string, init: RequestInit) => {
      connection.abort();
      expect(init.signal?.aborted).toBe(true);
      throw new Error("aborted");
    });
    const catalog = createDevProviderCatalogClient({ origin: "http://127.0.0.1:1", bearerToken: () => "fixture",
      connectionSignal: connection.signal, fetch: fetcher as typeof fetch });
    await expect(catalog.get()).rejects.toMatchObject({ code: "TRANSPORT_ERROR" });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });
});
