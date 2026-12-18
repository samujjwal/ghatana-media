import React from "react";
import { isOpaqueArtifactVersionId, isOpaqueId } from "@audio-video/ui/screens";
import { createDevTranscriptionStreamClient, type TranscriptionEvent, type TranscriptionSource, type TranscriptionStream, type TranscriptionWordTiming } from "./dev-transcription-stream-client";

type Client = ReturnType<typeof createDevTranscriptionStreamClient>;
type Session = { readonly source: TranscriptionSource; readonly stream: TranscriptionStream };

/** Operate on an exact registered audio version. Resume keeps the original stream credential in page memory. */
export function DevTranscriptionStream({ client, onCaptionReady }: {
  readonly client: Client;
  readonly onCaptionReady: (captionId: string) => void;
}): React.ReactElement {
  const [artifactId, setArtifactId] = React.useState("");
  const [versionId, setVersionId] = React.useState("");
  const [language, setLanguage] = React.useState("en");
  const [session, setSession] = React.useState<Session | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [finished, setFinished] = React.useState(false);
  const [openUnconfirmed, setOpenUnconfirmed] = React.useState(false);
  const [status, setStatus] = React.useState("No stream opened.");
  const [partial, setPartial] = React.useState("");
  const [words, setWords] = React.useState<readonly TranscriptionWordTiming[]>([]);
  const active = React.useRef<AbortController | null>(null);
  const mounted = React.useRef(true);
  React.useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; active.current?.abort(); };
  }, []);
  const valid = isOpaqueId(artifactId.trim()) && isOpaqueArtifactVersionId(versionId.trim()) && /^[a-z]{2,3}$/u.test(language.trim());
  const locked = busy || session !== null || openUnconfirmed;

  async function run(existing: Session | null): Promise<void> {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(true);
    setFinished(false);
    setPartial("");
    setWords([]);
    let current = existing;
    try {
      if (!current) {
        const source = { artifactId: artifactId.trim(), artifactVersionId: versionId.trim(), language: language.trim() };
        setStatus("Opening a source-bound DEV stream…");
        const stream = await client.open(source, controller.signal);
        current = { source, stream };
        if (!mounted.current) return;
        setSession(current);
      }
      setStatus("Reading acknowledged audio and partial transcription…");
      const receive = (event: TranscriptionEvent): void => {
        if (!mounted.current) return;
        if (event.event === "ack") setStatus(`Source frame ${event.sequence} acknowledged.`);
        else if (event.event === "partial") { setPartial(event.text); setWords(event.words ?? []); }
      };
      const result = await client.run(current.source, current.stream, receive, controller.signal);
      if (!mounted.current) return;
      setPartial(result.text);
      setWords([]);
      setFinished(true);
      setStatus(`Exact caption ${result.captionArtifactId} verified by readback. It remains unreviewed.`);
      onCaptionReady(result.captionArtifactId);
    } catch (failure) {
      if (!mounted.current) return;
      if (!current) setOpenUnconfirmed(true);
      setStatus(current
        ? `Stream outcome unconfirmed. Resume this same stream to reconcile. ${controller.signal.aborted ? "Reading stopped locally." : failure instanceof Error ? failure.message : ""}`
        : `Stream opening was not confirmed. No stream credential is available to resume. ${failure instanceof Error ? failure.message : ""}`);
    } finally {
      if (active.current === controller) active.current = null;
      if (mounted.current) setBusy(false);
    }
  }

  function reset(): void {
    if (active.current) return;
    setSession(null); setFinished(false); setOpenUnconfirmed(false); setPartial(""); setWords([]);
    setStatus("Local stream reference cleared. Clearing it does not cancel server work.");
  }

  return <section className="panel" aria-labelledby="stream-transcription-title">
    <h2 id="stream-transcription-title">Transcribe a registered audio version</h2>
    <p>DEV_ONLY. The host checks source rights and uses its canonical audio session. Partial text is unreviewed. A final caption opens only after exact version readback.</p>
    <form onSubmit={(event) => { event.preventDefault(); if (valid && !locked) void run(null); }}>
      <label htmlFor="stream-audio-id">Audio artifact id</label>
      <input id="stream-audio-id" value={artifactId} disabled={locked} autoComplete="off" onChange={(event) => setArtifactId(event.target.value)} />
      <label htmlFor="stream-audio-version">Exact audio version id</label>
      <input id="stream-audio-version" value={versionId} disabled={locked} autoComplete="off" onChange={(event) => setVersionId(event.target.value)} />
      <label htmlFor="stream-language">Language code</label>
      <input id="stream-language" value={language} disabled={locked} maxLength={3} pattern="[a-z]{2,3}" onChange={(event) => setLanguage(event.target.value)} />
      {!session && !openUnconfirmed && <button type="submit" disabled={!valid || busy}>Open and transcribe</button>}
      {session && !finished && <button type="button" disabled={busy} onClick={() => void run(session)}>Resume same stream</button>}
      {busy && <button type="button" onClick={() => active.current?.abort()}>Stop reading</button>}
      {(session || openUnconfirmed) && <button type="button" disabled={busy} onClick={reset}>Clear local stream reference</button>}
    </form>
    <p role="status" aria-live="polite">{status}</p>
    {partial && <p aria-label={finished ? "Final transcript" : "Unreviewed partial transcript"}>{partial}</p>}
    {words.length > 0 && !finished && <details><summary>Estimated partial word times</summary>
      <ol>{words.map((word, index) => <li key={index}>{word.text} · {word.startMillis}–{word.endMillis} ms</li>)}</ol>
    </details>}
  </section>;
}
