import React from "react";
import { isCurrentHostContextClient } from "./project-readback";

interface CurrentHostContextGateProps {
  readonly currentClient: object | null;
  readonly contextClient: object | null;
  readonly children: React.ReactNode;
}

/** Keeps cached authenticated workspace controls hidden while the current client's host context is unresolved. */
export function CurrentHostContextGate({ currentClient, contextClient, children }: CurrentHostContextGateProps): React.ReactElement {
  return isCurrentHostContextClient(currentClient, contextClient)
    ? <>{children}</>
    : <p role="status" aria-live="polite">Checking host-verified workspace access for the current sign-in…</p>;
}
