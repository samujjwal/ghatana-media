import React from "react";
import { RigPreviewView } from "@audio-video/ui/screens";
import { createStudioRigPreviewPort, type StudioRigPreviewIdentity, type StudioRigPreviewResult } from "./dev-rig-preview-port";

export interface StudioRigPreviewProps extends StudioRigPreviewIdentity {
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly locked?: boolean;
}

/** Read-only exact-version preview for the selected Studio project revision. */
export function StudioRigPreview(props: StudioRigPreviewProps): React.ReactElement {
  const { tenantId, principalId, workspaceId, projectId, revisionId } = props;
  return <RigPreviewSession key={JSON.stringify([tenantId, principalId, workspaceId, projectId, revisionId])} {...props} />;
}

function RigPreviewSession({ tenantId, principalId, workspaceId, projectId, revisionId, getAccessToken, locked }: StudioRigPreviewProps): React.ReactElement {
  const token = React.useRef(getAccessToken);
  token.current = getAccessToken;
  const request = React.useRef<AbortController | null>(null);
  const [id, setId] = React.useState("");
  const [result, setResult] = React.useState<StudioRigPreviewResult | null>(null);
  const [status, setStatus] = React.useState("Enter the registered rig render ID for this revision.");
  const [busy, setBusy] = React.useState(false);
  React.useEffect(() => () => { request.current?.abort(); }, []);
  React.useEffect(() => {
    if (locked) {
      request.current?.abort(); request.current = null;
      setId(""); setResult(null); setBusy(false); setStatus("Preview access is locked.");
    } else {
      setStatus("Enter the registered rig render ID for this revision.");
    }
  }, [locked]);
  async function load(event: React.FormEvent): Promise<void> {
    event.preventDefault();
    if (locked || busy) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setResult(null); setBusy(true); setStatus("Reading and verifying the registered rig…");
    try {
      const port = createStudioRigPreviewPort({ tenantId, principalId, workspaceId, projectId, revisionId,
        getAccessToken: () => token.current(), signal: controller.signal });
      const loaded = await port.load(id.trim());
      if (!controller.signal.aborted) {
        setResult(loaded);
        setStatus(`Verified GLB ${loaded.glb.artifactId} version ${loaded.glb.artifactVersionId}, SHA-256 ${loaded.glb.sha256}.`);
      }
    } catch {
      if (!controller.signal.aborted) setStatus("The rig could not be verified for this project revision. Nothing is shown.");
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }
  return <section aria-label="Exact-version 3D rig preview">
    <h3>3D rig preview</h3>
    <p>DEV_ONLY readback of a registered rig for the selected project revision.</p>
    <form onSubmit={event => void load(event)}>
      <label>Rig render ID <input value={id} maxLength={128} required disabled={locked || busy}
        onChange={event => { setId(event.currentTarget.value); setResult(null); setStatus("Enter the registered rig render ID for this revision."); }} /></label>
      <button type="submit" disabled={locked || busy || !id.trim()}>Verify and preview rig</button>
    </form>
    <p role="status" aria-live="polite">{status}</p>
    {!locked && result && <RigPreviewView rig={result.preview} />}
  </section>;
}
