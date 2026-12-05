/** Exact PXD-293 browser adapter for the existing Shared workspace continuation handoff. */
export type WorkspaceSelectionOutcome = "DENIED" | "UNKNOWN";
export class MediaWorkspaceSelectionError extends Error {
  constructor(readonly outcome: WorkspaceSelectionOutcome, message: string) { super(message); this.name = "MediaWorkspaceSelectionError"; }
}
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
export class MediaWorkspaceContextClient {
  constructor(private readonly fetcher: typeof fetch = globalThis.fetch) {}
  /** Workspace is a selector; the host verifies bearer and accepts it only after current Shared ALLOWED. */
  async confirmWorkspaceSelection(input: { readonly accessToken: string; readonly verifiedTenantId: string; readonly workspaceId: string }): Promise<void> {
    if (!input.accessToken || !OPAQUE_ID.test(input.verifiedTenantId) || !OPAQUE_ID.test(input.workspaceId)) throw new MediaWorkspaceSelectionError("UNKNOWN", "The exact workspace selection could not be validated.");
    let response: Response;
    try {
      response = await this.fetcher.call(globalThis, "/api/v1/workspace-context", { method: "PUT", credentials: "omit", cache: "no-store", redirect: "error",
        headers: { Accept: "application/json", Authorization: `Bearer ${input.accessToken}`, "Content-Type": "application/json", "X-Tenant-Id": input.verifiedTenantId },
        body: JSON.stringify({ workspaceId: input.workspaceId }) });
    } catch { throw new MediaWorkspaceSelectionError("UNKNOWN", "The host did not confirm this workspace selection."); }
    if (response.status === 204) return;
    if (response.status === 403) throw new MediaWorkspaceSelectionError("DENIED", "Access to this workspace was denied.");
    throw new MediaWorkspaceSelectionError("UNKNOWN", "The host did not confirm this workspace selection.");
  }
}
