import React from "react";
import type { MediaArtifactVersionInspection, MediaDevArtifactMetadataClient } from "@audio-video/client/dev-artifact-metadata";
import { DevReviewSection, type DevReviewPort } from "@audio-video/ui/screens";
import { J22DeliveryReadback, type DeliveryRead } from "./j22-delivery-readback";
import { J18PublishedExport, type StudioExportClient } from "./j18-published-export";
import type { MediaOperationClient } from "@audio-video/client/operations";

interface Props {
  readonly metadata: Pick<MediaDevArtifactMetadataClient, "inspectArtifactVersion">;
  readonly readDelivery: DeliveryRead;
  readonly review: DevReviewPort;
  readonly artifactClient: Pick<MediaOperationClient, "getArtifact">;
  readonly exportClient: StudioExportClient;
  readonly tenant: string;
  readonly principal: string;
}

const ARTIFACT_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const DIGEST = /^(?:sha256:)?[a-f0-9]{64}$/u;

/** Inspect an existing exact version before reading its delivery ledger. Neither action sends media. */
export function ExistingArtifactDelivery({ metadata, readDelivery, review, artifactClient, exportClient, tenant, principal }: Props): React.ReactElement {
  const [artifact, setArtifact] = React.useState("");
  const [version, setVersion] = React.useState("");
  const [state, setState] = React.useState<
    { kind: "idle" | "loading" | "unavailable" } |
    { kind: "observed"; artifact: string; version: string; metadata: Props["metadata"]; value: MediaArtifactVersionInspection; digest: string }
  >({ kind: "idle" });
  const active = React.useRef<AbortController | null>(null);
  React.useEffect(() => () => { active.current?.abort(); active.current = null; }, [metadata]);
  const reset = () => {
    active.current?.abort(); active.current = null;
    setState({ kind: "idle" });
  };
  const artifactId = artifact.trim();
  const versionId = version.trim();
  const valid = ARTIFACT_ID.test(artifactId) && VERSION_ID.test(versionId) && !DIGEST.test(versionId);
  const inspect = async () => {
    if (!valid || active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setState({ kind: "loading" });
    try {
      const value = await metadata.inspectArtifactVersion(artifactId, versionId, controller.signal);
      const artifact = await artifactClient.getArtifact(artifactId, controller.signal);
      if (artifact.artifactId !== artifactId || artifact.tenantId !== tenant || artifact.principalId !== principal
        || !/^[a-f0-9]{64}$/u.test(artifact.sha256)) throw new Error("Artifact scope or digest mismatch");
      if (active.current === controller && !controller.signal.aborted) {
        setState({ kind: "observed", artifact: artifactId, version: versionId, metadata, value, digest: artifact.sha256 });
      }
    } catch {
      if (active.current === controller && !controller.signal.aborted) setState({ kind: "unavailable" });
    } finally {
      if (active.current === controller) active.current = null;
    }
  };
  const observed = state.kind === "observed" && state.metadata === metadata
    && state.artifact === artifactId && state.version === versionId
    ? state : null;
  return <section id="studio-existing-delivery" tabIndex={-1} aria-label="Existing artifact delivery">
    <h2>Inspect existing artifact delivery</h2>
    <p>Read an exact artifact version and its existing delivery acknowledgment. These reads do not send media or establish rights.</p>
    <form onSubmit={(event) => { event.preventDefault(); void inspect(); }}>
      <label>Artifact ID <input value={artifact} autoComplete="off" onChange={(event) => { reset(); setArtifact(event.currentTarget.value); }} /></label>
      <label>Artifact version ID <input value={version} autoComplete="off" onChange={(event) => { reset(); setVersion(event.currentTarget.value); }} /></label>
      <button type="submit" disabled={!valid || state.kind === "loading"}>Inspect existing version</button>
    </form>
    {state.kind === "loading" && <p role="status">Reading exact version metadata…</p>}
    {state.kind === "unavailable" && <p role="status">The exact artifact version could not be confirmed for this caller.</p>}
    {observed && <>
      <p role="status">Observed version {observed.artifact} / {observed.version} · {observed.value.outputs[0].payload.declaredMediaType}</p>
      <J22DeliveryReadback key={JSON.stringify([observed.artifact, observed.version])}
        read={readDelivery} artifactId={observed.artifact} versionId={observed.version} digest={observed.digest} />
      <J18PublishedExport key={JSON.stringify([tenant, principal, observed.artifact, observed.version, observed.digest])}
        label="Artifact version export" client={exportClient} tenant={tenant} principal={principal}
        project="existing-artifact" revision={observed.version} artifactId={observed.artifact}
        versionId={observed.version} digest={observed.digest} />
      <DevReviewSection key={JSON.stringify([observed.artifact, observed.version])}
        outputs={review} locked={false} newRequestId={() => `studio-review:${crypto.randomUUID()}`}
        projectId={null} headKey={null} idPrefix="studio-artifact-review"
        requiredSubjectReference={`artifact_version:${observed.artifact}@${observed.version}`}
        subjectChoices={[{ id: "render", label: <>Artifact version <code>{observed.artifact} / {observed.version}</code></>,
          subject: { kind: "ARTIFACT_VERSION", artifactId: observed.artifact, artifactVersionId: observed.version },
          wantedReference: `artifact_version:${observed.artifact}@${observed.version}` }]} />
    </>}
  </section>;
}
