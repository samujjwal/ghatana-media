import React from "react";
import { DevCreativeOutputsPanel, type DevCreativeOutputsPort } from "@audio-video/ui/screens";
import { createStudioCreativeOutputsPort, type StudioCreativeIdentity } from "./dev-creative-outputs-port";

export interface StudioCreativeOutputsProps extends StudioCreativeIdentity {
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly locked?: boolean;
}

/** Mounts the shared creative panel only after the host confirms the active workspace identity. */
export function StudioCreativeOutputs(props: StudioCreativeOutputsProps): React.ReactElement {
  return <CreativeSession key={JSON.stringify([props.tenantId, props.principalId, props.workspaceId])} {...props} />;
}

function CreativeSession({ tenantId, principalId, workspaceId, getAccessToken, locked }: StudioCreativeOutputsProps): React.ReactElement {
  const token = React.useRef(getAccessToken);
  token.current = getAccessToken;
  const [outputs, setOutputs] = React.useState<DevCreativeOutputsPort | null>(null);
  const [failure, setFailure] = React.useState("");
  const [attempt, setAttempt] = React.useState(0);
  React.useEffect(() => {
    const controller = new AbortController();
    const port = createStudioCreativeOutputsPort({ tenantId, principalId, workspaceId,
      getAccessToken: () => token.current(), signal: controller.signal });
    setOutputs(null); setFailure("");
    void port.checkIdentity().then(() => {
      if (!controller.signal.aborted) setOutputs(port);
    }).catch((error: unknown) => {
      if (!controller.signal.aborted) setFailure(error instanceof Error ? error.message : "Creative outputs are unavailable.");
    });
    return () => controller.abort();
  }, [tenantId, principalId, workspaceId, attempt]);
  if (!outputs) return <section aria-label="Creative outputs">
    <p role="status">{failure || "Verifying the creative workspace identity…"}</p>
    {failure && <button type="button" onClick={() => setAttempt(value => value + 1)}>Retry creative workspace</button>}
  </section>;
  return <DevCreativeOutputsPanel outputs={outputs} locked={locked} />;
}
