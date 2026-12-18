import React from "react";
import type { DevExportResult } from "@audio-video/client/dev-render-export";

export type DeliveryRead = (requestId: string, signal?: AbortSignal) => Promise<DevExportResult>;
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA256 = /^(?:sha256:)?([a-f0-9]{64})$/u;

interface DeliveryBinding {
  readonly read: DeliveryRead;
  readonly artifactId: string;
  readonly versionId: string;
  readonly digest: string;
}

/** Inspect an existing delivery for a published version. This surface never sends an export. */
export function J22DeliveryReadback({ read, artifactId, versionId, digest }: DeliveryBinding): React.ReactElement {
  const [requestId, setRequestId] = React.useState("");
  const [observation, setObservation] = React.useState<{
    binding: DeliveryBinding; requestId: string; result?: DevExportResult; failed?: boolean;
  } | null>(null);
  const [busy, setBusy] = React.useState(false);
  const active = React.useRef<AbortController | null>(null);
  const current = React.useRef({ read, artifactId, versionId, digest });
  current.current = { read, artifactId, versionId, digest };
  React.useEffect(() => {
    setRequestId(""); setObservation(null); setBusy(false);
    return () => { active.current?.abort(); active.current = null; };
  }, [read, artifactId, versionId, digest]);
  const matches = observation && observation.binding.read === read
    && observation.binding.artifactId === artifactId && observation.binding.versionId === versionId && observation.binding.digest === digest
    && observation.requestId === requestId.trim() ? observation : null;

  const inspect = async () => {
    const id = requestId.trim();
    const expectedDigest = SHA256.exec(digest)?.[1];
    if (!ID.test(id) || !expectedDigest || active.current) return;
    const controller = new AbortController();
    active.current = controller;
    const binding = { read, artifactId, versionId, digest };
    const isCurrent = () => active.current === controller && !controller.signal.aborted
      && current.current.read === read && current.current.artifactId === artifactId
      && current.current.versionId === versionId && current.current.digest === digest;
    setBusy(true); setObservation(null);
    try {
      const result = await read(id, controller.signal);
      if (!isCurrent()) return;
      if (result.scope !== "DEV_ONLY" || result.requestId !== id
        || result.artifactId !== artifactId || result.artifactVersionId !== versionId
        || SHA256.exec(result.artifactDigest)?.[1] !== expectedDigest) {
        throw new Error("Delivery does not match the published version");
      }
      setObservation({ binding, requestId: id, result });
    } catch {
      if (isCurrent()) setObservation({ binding, requestId: id, failed: true });
    } finally {
      if (isCurrent()) { active.current = null; setBusy(false); }
    }
  };
  const result = matches?.result;
  const delivered = result?.ackState === "DELIVERED" && result.destinationConfirmed
    && result.status === "DESTINATION_CONFIRMED" && !!result.destinationReceiptRef && result.acknowledgedBytes > 0
    && (result.destinationReceivedBytes == null || result.destinationReceivedBytes === result.acknowledgedBytes);
  return <section aria-label="J22 delivery readback">
    <h4>Inspect destination acknowledgment</h4>
    <p>Read an existing delivery for <code>{artifactId} / {versionId}</code>. This does not send the artifact.</p>
    <form onSubmit={(event) => { event.preventDefault(); void inspect(); }}>
      <label>Delivery request ID
        <input value={requestId} disabled={busy} autoComplete="off"
          onChange={(event) => { setRequestId(event.currentTarget.value); setObservation(null); }} />
      </label>
      <button type="submit" disabled={busy || !ID.test(requestId.trim()) || !SHA256.test(digest)}>{busy ? "Reading delivery…" : "Read delivery acknowledgment"}</button>
    </form>
    <div role="status" aria-live="polite">
      {matches?.failed && <p>Delivery could not be confirmed for this exact version. Check the request ID and read again.</p>}
      {result && <>
        <p>{delivered ? "Delivered with verified destination receipt." : "Delivery is not confirmed."}</p>
        <dl>
          <dt>Request</dt><dd>{result.requestId}</dd>
          <dt>Artifact version</dt><dd>{result.artifactId} / {result.artifactVersionId}</dd>
          <dt>Artifact digest</dt><dd>{result.artifactDigest}</dd>
          <dt>Destination</dt><dd>{result.destinationId}</dd>
          <dt>ACK state</dt><dd>{result.ackState ?? "Not reported"}</dd>
          <dt>Ledger status</dt><dd>{result.status}</dd>
          {delivered && <><dt>Destination receipt</dt><dd>{result.destinationReceiptRef}</dd>
            <dt>Acknowledged bytes</dt><dd>{result.acknowledgedBytes}</dd></>}
          {result.failure && <><dt>Failure</dt><dd>{result.failure}</dd></>}
        </dl>
      </>}
    </div>
  </section>;
}
