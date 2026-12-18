import React from "react";
import type { DevProject, DevProjectRevision, DevTimelineClip } from "@audio-video/client/dev-project-timeline";
import {
  DevRegionEditHostError, DevRegionEditPanel, parseRegionLineage,
  type DevProjectTimelineWorkspacePort, type DevRegionEditPort,
} from "@audio-video/ui/screens";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";
import { createStudioRegionEditPort } from "./dev-region-edit-port";

type Target = NonNullable<React.ComponentProps<typeof DevRegionEditPanel>["projectTarget"]>;
type RevisionObserved = (project: DevProject, revision: DevProjectRevision) => void;
type Props = {
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly client: DevProjectTimelineWorkspacePort;
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly tenantId: string;
  readonly principalId: string;
  readonly onRevisionObserved: RevisionObserved;
};

function conflict(): never {
  throw new DevRegionEditHostError("REGION_PROJECT_CONFLICT", 409, "The selected clip, source or project revision changed. Reopen the editor from the current head.");
}
const clipAt = (revision: DevProjectRevision, timelineId: string, clipId: string): DevTimelineClip | undefined => {
  const graph = revision.timelines.find(item => item.graph.timelineId === timelineId)?.graph;
  const clip = graph?.clips.find(item => item.clipId === clipId);
  return clip && !clip.registeredCreditSource && !clip.fileNarrationSource
    && graph?.tracks.some(track => track.trackId === clip.trackId && track.kind === "VIDEO") ? clip : undefined;
};
const matchesSource = (clip: DevTimelineClip | undefined, source: { artifactId: string; artifactVersionId: string }): boolean =>
  !!clip && clip.source.artifactId === source.artifactId && clip.source.artifactVersionId === source.artifactVersionId;

/** Bind the shared editor to the observed source and revision before invoking the canonical project operation. */
export function bindStudioTrackedRegionPort(options: {
  readonly port: DevRegionEditPort;
  readonly client: DevProjectTimelineWorkspacePort;
  readonly project: DevProject;
  readonly target: Target;
  readonly tenantId: string;
  readonly principalId: string;
  readonly onRevisionObserved: RevisionObserved;
  readonly isCurrent: () => boolean;
}): DevRegionEditPort {
  const { port, client, project, target, tenantId, principalId } = options;
  const source = async () => {
    if (!options.isCurrent()) conflict();
    const artifact = await client.getProjectSourceArtifact(target.projectId, target.artifactId);
    if (!options.isCurrent() || artifact.scope !== "DEV_ONLY" || artifact.tenantId !== tenantId || artifact.principalId !== principalId
      || artifact.projectId !== target.projectId || artifact.artifactId !== target.artifactId
      || artifact.artifactVersionId !== target.artifactVersionId || !/^[0-9a-f]{64}$/u.test(artifact.sha256)
      || !artifact.contentType.split(";", 1)[0]!.trim().toLowerCase().startsWith("video/")) conflict();
    return artifact;
  };
  const lineage = async (id: string) => {
    const artifact = await source();
    const response = await port.getLineage(id);
    const base = parseRegionLineage(response, id).versions[0]!;
    if (base.artifactId !== artifact.artifactId || base.artifactVersionId !== artifact.artifactVersionId || base.sha256 !== artifact.sha256) conflict();
    return response;
  };
  const checkProject = (read: Awaited<ReturnType<typeof client.getProject>>) => {
    if (!options.isCurrent() || read.scope !== "DEV_ONLY" || read.project.projectId !== target.projectId
      || read.project.tenantId !== tenantId || read.project.workspaceId !== project.workspaceId
      || read.project.ownerPrincipalId !== project.ownerPrincipalId || read.currentRevision.projectId !== target.projectId
      || read.currentRevision.tenantId !== tenantId || read.currentRevision.revisionId !== read.project.headRevisionId) conflict();
  };
  return {
    ...port,
    createLineage: async request => {
      if (request.artifactId !== target.artifactId || request.artifactVersionId !== target.artifactVersionId) conflict();
      const artifact = await source();
      const response = await port.createLineage(request);
      const base = parseRegionLineage(response, request.lineageId).versions[0]!;
      if (base.artifactId !== artifact.artifactId || base.artifactVersionId !== artifact.artifactVersionId || base.sha256 !== artifact.sha256) conflict();
      return response;
    },
    getLineage: lineage,
    edit: async (id, request) => { await lineage(id); return port.edit(id, request); },
    undo: async (id, request) => { await lineage(id); return port.undo(id, request); },
    projectEdit: async (id, request) => {
      if (!port.projectEdit || request.projectId !== target.projectId || request.timelineId !== target.timelineId
        || request.clipId !== target.clipId || request.previousRevisionId !== target.previousRevisionId) conflict();
      const view = parseRegionLineage(await lineage(id), id);
      const selected = view.versions.find(version => version.versionNumber === request.version && version.kind === "EDIT");
      const base = selected?.parentVersionNumber ? view.versions[selected.parentVersionNumber - 1] : undefined;
      const artifact = await source();
      if (!selected || !base || base.artifactId !== artifact.artifactId || base.artifactVersionId !== artifact.artifactVersionId
        || base.sha256 !== artifact.sha256) conflict();
      const prior = await client.getRevision(target.projectId, target.previousRevisionId);
      if (prior.scope !== "DEV_ONLY" || prior.revision.projectId !== target.projectId || prior.revision.tenantId !== tenantId
        || prior.revision.revisionId !== target.previousRevisionId
        || !matchesSource(clipAt(prior.revision, target.timelineId, target.clipId), target)) conflict();
      const before = await client.getProject(target.projectId);
      checkProject(before);
      const current = before.currentRevision;
      const currentClip = clipAt(current, target.timelineId, target.clipId);
      const applyId = request.applyRevisionId;
      const valid = applyId
        ? (current.revisionId === applyId && current.parentRevisionId === target.previousRevisionId && matchesSource(currentClip, selected))
          || (current.parentRevisionId === applyId && matchesSource(currentClip, target))
        : (current.revisionId === target.previousRevisionId && matchesSource(currentClip, target))
          || (current.parentRevisionId === target.previousRevisionId && matchesSource(currentClip, selected));
      if (!valid || !options.isCurrent()) conflict();
      const response = await port.projectEdit!(id, request);
      const receipt = response.body as Record<string, unknown> | null;
      const expected = { projectId: request.projectId, timelineId: request.timelineId, clipId: request.clipId,
        previousRevisionId: request.previousRevisionId, lineageId: id, version: request.version, restored: !!applyId };
      if (response.status !== 200 || !receipt || Object.entries(expected).some(([key, value]) => receipt[key] !== value)
        || typeof receipt.revisionId !== "string" || (applyId ? receipt.applyRevisionId !== applyId : receipt.applyRevisionId !== receipt.revisionId)) {
        throw new DevRegionEditHostError("OUTCOME_UNKNOWN", 0, "The project receipt could not be matched.");
      }
      try {
        const after = await client.getProject(target.projectId);
        checkProject(after);
        if (after.currentRevision.revisionId !== receipt.revisionId
          || after.currentRevision.parentRevisionId !== (applyId ?? target.previousRevisionId)
          || !matchesSource(clipAt(after.currentRevision, target.timelineId, target.clipId), applyId ? target : selected)) conflict();
        if (options.isCurrent()) options.onRevisionObserved(after.project, after.currentRevision);
      } catch {
        throw new DevRegionEditHostError("OUTCOME_UNKNOWN", 0, "The project head could not be reconciled. Retry the same operation.");
      }
      return response;
    },
  };
}

/** Choose a video clip from the exact observed revision before opening the shared region editor. */
export function StudioTrackedRegionEditor(props: Props): React.ReactElement {
  const { project, tenantId, principalId } = props;
  return <StudioTrackedRegionEditorSession key={JSON.stringify([tenantId, principalId, project.projectId, project.workspaceId, project.ownerPrincipalId])} {...props} />;
}

function StudioTrackedRegionEditorSession({ project, revision, client, getAccessToken, tenantId, principalId, onRevisionObserved }: Props): React.ReactElement {
  const [choice, setChoice] = React.useState("");
  const [target, setTarget] = React.useState<Target | null>(null);
  const [message, setMessage] = React.useState("");
  const alive = React.useRef(true);
  const activeTarget = React.useRef<Target | null>(null);
  const opening = React.useRef(0);
  activeTarget.current = target;
  React.useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  const clips = revision.timelines.flatMap(timeline => timeline.graph.clips.flatMap(clip =>
    clipAt(revision, timeline.graph.timelineId, clip.clipId) ? [{ timelineId: timeline.graph.timelineId, clip }] : []));
  const selected = clips.find(item => JSON.stringify([item.timelineId, item.clip.clipId]) === choice);
  const open = async (restore: boolean): Promise<void> => {
    if (!selected || !alive.current) return;
    const generation = ++opening.current;
    const observed = revision;
    try {
      let base = observed;
      if (restore) {
        if (!observed.parentRevisionId) conflict();
        const read = await client.getRevision(project.projectId, observed.parentRevisionId);
        if (read.scope !== "DEV_ONLY" || read.revision.projectId !== project.projectId || read.revision.tenantId !== tenantId
          || read.revision.revisionId !== observed.parentRevisionId) conflict();
        base = read.revision;
      }
      const clip = clipAt(base, selected.timelineId, selected.clip.clipId);
      if (!clip || (restore && matchesSource(selected.clip, clip.source))) conflict();
      if (alive.current && opening.current === generation) {
        setTarget({ projectId: project.projectId, timelineId: selected.timelineId, clipId: clip.clipId,
          previousRevisionId: base.revisionId, ...clip.source, ...(restore ? { appliedRevisionId: observed.revisionId } : {}) });
        setMessage(restore ? "Load the original lineage and select the rendered version to restore." : "");
      }
    } catch { if (alive.current && opening.current === generation) setMessage("The preceding revision could not be verified for this clip."); }
  };
  const port = React.useMemo(() => {
    if (!target) return null;
    const outputs = createMediaStudioDevProjectOutputsPort(getAccessToken, tenantId, principalId, fetch, window.location.origin);
    const raw = createStudioRegionEditPort({ getAccessToken, tenantId, principalId, readArtifactContent: outputs.readArtifactContent });
    return bindStudioTrackedRegionPort({ port: raw, client, project, target, tenantId, principalId,
      onRevisionObserved, isCurrent: () => alive.current && activeTarget.current === target });
  }, [target, client, project.projectId, project.workspaceId, project.ownerPrincipalId, getAccessToken, tenantId, principalId, onRevisionObserved]);
  return <section className="media-studio-project-tool" aria-label="Tracked region editing">
    <h3>Tracked region editing</h3>
    <p>Open a video clip from the current project revision to edit its tracked region and apply or restore a rendered version.</p>
    <label>Video clip <select value={choice} onChange={event => { opening.current += 1; activeTarget.current = null;
      setChoice(event.currentTarget.value); setTarget(null); setMessage(""); }}>
      <option value="">Choose a clip</option>
      {clips.map(item => <option key={JSON.stringify([item.timelineId, item.clip.clipId])} value={JSON.stringify([item.timelineId, item.clip.clipId])}>
        {item.timelineId} / {item.clip.clipId}</option>)}
    </select></label>
    <p><button type="button" disabled={!selected} onClick={() => void open(false)}>Open region editor</button>{" "}
      <button type="button" disabled={!selected || !revision.parentRevisionId} onClick={() => void open(true)}>Open preceding revision for restoration</button></p>
    <p role="status">{message}</p>
    {target && port && <DevRegionEditPanel key={JSON.stringify(target)} regionEdit={port} projectTarget={target} />}
  </section>;
}
