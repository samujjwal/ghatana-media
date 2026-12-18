import React from "react";
import type { DevExportRequest, DevExportResult, MediaDevOnlyRenderExportClient } from "@audio-video/client/dev-render-export";
import { MediaClientError } from "@audio-video/client/http-core";

export type StudioExportClient = Pick<MediaDevOnlyRenderExportClient, "createExport" | "getExport">;
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA = /^[a-f0-9]{64}$/u;

interface Props {
  readonly client: StudioExportClient;
  readonly tenant: string;
  readonly principal: string;
  readonly project: string;
  readonly revision: string;
  readonly artifactId: string;
  readonly versionId: string;
  readonly digest: string;
  readonly label?: string;
}

// The marker contains no credentials. It prevents a lost response or remount
// from silently creating a second delivery for the same published version.
function markerKey(p: Props): string {
  return `media-studio:j18-export:v1:${JSON.stringify([p.tenant, p.principal, p.project, p.revision, p.artifactId, p.versionId, p.digest])}`;
}
function markerFor(key: string, p: Props): DevExportRequest | null {
  const raw = sessionStorage.getItem(key);
  if (!raw) return null;
  const value = JSON.parse(raw) as DevExportRequest;
  if (!value || typeof value.requestId !== "string" || typeof value.destinationId !== "string"
    || !ID.test(value.requestId) || !ID.test(value.destinationId)
    || value.artifactId !== p.artifactId || value.artifactVersionId !== p.versionId) throw new Error("Invalid export marker");
  return value;
}
function verify(result: DevExportResult, request: DevExportRequest, digest: string): DevExportResult {
  if (result.scope !== "DEV_ONLY" || result.requestId !== request.requestId || result.artifactId !== request.artifactId
    || result.artifactVersionId !== request.artifactVersionId || result.destinationId !== request.destinationId
    || result.artifactDigest.replace(/^sha256:/u, "") !== digest) throw new Error("Export binding mismatch");
  return result;
}
function delivered(result: DevExportResult | null): boolean {
  return !!result && result.destinationConfirmed && result.status === "DESTINATION_CONFIRMED"
    && result.ackState === "DELIVERED" && !!result.destinationReceiptRef && result.acknowledgedBytes > 0
    && (result.destinationReceivedBytes == null || result.destinationReceivedBytes === result.acknowledgedBytes);
}
const destinationKey = (key: string, destination: string): string => `${key}:destination:${destination}`;

/** Explicit export of a published version. The Media host checks current rights and destination authority. */
export function J18PublishedExport(props: Props): React.ReactElement {
  const key = markerKey(props);
  const [destination, setDestination] = React.useState("");
  const [request, setRequest] = React.useState<DevExportRequest | null>(() => {
    try { return markerFor(key, props); } catch { return null; }
  });
  const [result, setResult] = React.useState<DevExportResult | null>(null);
  const [choosingAnother, setChoosingAnother] = React.useState(false);
  const [canResume, setCanResume] = React.useState(false);
  const [message, setMessage] = React.useState(() => request ? "An existing export requires readback." : "No export requested.");
  const [busy, setBusy] = React.useState(false);
  const active = React.useRef<AbortController | null>(null);
  React.useEffect(() => () => { active.current?.abort(); active.current = null; }, []);
  const valid = ID.test(props.artifactId) && ID.test(props.versionId) && !/^(?:sha256:)?[a-f0-9]{64}$/u.test(props.versionId)
    && SHA.test(props.digest);

  const run = async (readOnly: boolean): Promise<void> => {
    if (!valid || active.current) return;
    const controller = new AbortController();
    active.current = controller;
    const current = () => active.current === controller && !controller.signal.aborted;
    setBusy(true); setResult(null); setCanResume(false);
    let selected: DevExportRequest | null = null;
    let creating = false;
    try {
      // Read storage again before every mutation, including after a remount.
      const target = destination.trim();
      selected = choosingAnother && !readOnly && ID.test(target)
        ? markerFor(destinationKey(key, target), props) : markerFor(key, props);
      if (!selected && !readOnly && ID.test(target)) selected = markerFor(destinationKey(key, target), props);
      if (selected && choosingAnother && selected.destinationId !== target) throw new Error("Destination marker mismatch");
      if (!selected) {
        if (readOnly || !ID.test(target)) return;
        selected = { requestId: `studio-export:${crypto.randomUUID()}`, artifactId: props.artifactId,
          artifactVersionId: props.versionId, destinationId: target };
        sessionStorage.setItem(destinationKey(key, target), JSON.stringify(selected));
        sessionStorage.setItem(key, JSON.stringify(selected));
        setRequest(selected);
        setChoosingAnother(false);
        setMessage("Submitting this exact version to the Media host…");
        creating = true;
        const value = verify(await props.client.createExport(selected, controller.signal), selected, props.digest);
        if (current()) setResult(value);
      } else {
        sessionStorage.setItem(key, JSON.stringify(selected));
        setRequest(selected);
        setChoosingAnother(false);
        setMessage("Reading the existing export outcome…");
        const value = verify(await props.client.getExport(selected.requestId, controller.signal), selected, props.digest);
        if (current()) {
          setResult(value);
          setCanResume(readOnly && ["QUEUED", "SENT", "OUTCOME_UNKNOWN"].includes(value.status));
        }
      }
      if (current()) setMessage("Export outcome read from the Media host.");
    } catch (error) {
      if (!current()) return;
      // An explicit rejection is safe to correct. Ambiguous or malformed
      // responses retain the marker and can only be reconciled by readback.
      if (readOnly && selected && error instanceof MediaClientError && error.statusCode === 404
        && error.detail.code === "EXPORT_NOT_FOUND") {
        setCanResume(true);
        setMessage("The host has no visible export for this request. You may explicitly retry the same request identity.");
      } else if (creating && selected && error instanceof MediaClientError
        && [400, 401, 403, 404, 422].includes(error.statusCode ?? 0)) {
        try {
          sessionStorage.removeItem(destinationKey(key, selected.destinationId));
          sessionStorage.removeItem(key); setRequest(null);
        } catch { /* keep the marker */ }
        setMessage(`Export was rejected by the host (${error.statusCode}). Check the destination and current permissions.`);
      } else {
        setMessage(selected ? `Export ${selected.requestId} is unconfirmed. Read the same request before attempting another export.`
          : "Local export tracking is unavailable. No export was submitted.");
      }
    } finally {
      if (current()) { active.current = null; setBusy(false); }
    }
  };

  // The host reconciles the destination and fences dispatch before resuming an
  // existing request. Never generate a new identity after an uncertain effect.
  const resume = async (): Promise<void> => {
    if (!valid || !request || !canResume || active.current) return;
    const controller = new AbortController();
    active.current = controller;
    const current = () => active.current === controller && !controller.signal.aborted;
    setBusy(true); setCanResume(false); setResult(null);
    try {
      const saved = markerFor(key, props);
      if (!saved || saved.requestId !== request.requestId || saved.destinationId !== request.destinationId) {
        throw new Error("Export marker changed");
      }
      setMessage("Requesting reconciliation of the same export. The host may resume an authorized transfer.");
      const value = verify(await props.client.createExport(saved, controller.signal), saved, props.digest);
      if (current()) { setResult(value); setMessage("Export outcome returned by the Media host."); }
    } catch {
      if (current()) setMessage("The existing export remains unconfirmed. Read the same request before retrying.");
    } finally {
      if (current()) { active.current = null; setBusy(false); }
    }
  };

  return <section aria-label={props.label ?? "J18 published artifact export"}>
    <h4>Export published artifact</h4>
    <p>Exact version <code>{props.artifactId} / {props.versionId}</code>. The host checks current export rights and destination authority.</p>
    {!valid && <p role="status">The published artifact identity is invalid. Export is unavailable.</p>}
    {!request && <form onSubmit={event => { event.preventDefault(); void run(false); }}>
      <label>Destination ID <input value={destination} onChange={event => setDestination(event.currentTarget.value)}
        disabled={busy || !valid} autoComplete="off" spellCheck={false} maxLength={128} /></label>
      <button type="submit" disabled={busy || !valid || !ID.test(destination.trim())}>Request export</button>
    </form>}
    {request && <>
      <p>Request <code>{request.requestId}</code> · destination <code>{request.destinationId}</code></p>
      <button type="button" disabled={busy} onClick={() => void run(true)}>Read export outcome</button>
      {canResume && <button type="button" disabled={busy} onClick={() => void resume()}>Reconcile or resume the same export</button>}
      {delivered(result) && <button type="button" disabled={busy} onClick={() => {
        setRequest(null); setResult(null); setDestination(""); setChoosingAnother(true);
        setMessage("Enter another destination. Existing requests for that destination will be read back.");
      }}>Export to another destination</button>}
    </>}
    <p role="status" aria-live="polite" aria-busy={busy}>{message}</p>
    {result && <p role="status">{delivered(result)
      ? `Delivered with destination receipt ${result.destinationReceiptRef}.`
      : `Delivery is not confirmed (${result.status}).`}</p>}
  </section>;
}
