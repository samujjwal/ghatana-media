import React from "react";

const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SUBJECT = /^artifact_version:[A-Za-z0-9][A-Za-z0-9._:-]{0,127}@[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const ETAG = /^"sha256:([a-f0-9]{64})"$/u;
const TYPES = new Set(["image/png", "image/gif", "image/jpeg", "video/mp4", "audio/wav"]);
const MAX_BYTES = 8 * 1024 * 1024;

interface Props {
  readonly reviewCaseId: string;
  readonly subjectReference: string;
  readonly tenantId: string;
  readonly getAccessToken: () => Promise<string>;
}

/** Read through the case authority, which also admits assigned reviewers without owner access. */
export function StudioReviewContent({ reviewCaseId, subjectReference, tenantId, getAccessToken }: Props): React.ReactElement {
  const [state, setState] = React.useState<{ kind: "idle" | "loading" | "failed" } |
    { kind: "ready"; url: string; type: string }>({ kind: "idle" });
  const active = React.useRef<AbortController | null>(null);
  const url = React.useRef<string | null>(null);
  React.useEffect(() => {
    setState({ kind: "idle" });
    return () => {
      active.current?.abort(); active.current = null;
      if (url.current) URL.revokeObjectURL(url.current);
      url.current = null;
    };
  }, [reviewCaseId, subjectReference, tenantId, getAccessToken]);

  const load = async () => {
    if (active.current || !ID.test(reviewCaseId) || !SUBJECT.test(subjectReference)) return;
    const controller = new AbortController();
    active.current = controller;
    setState({ kind: "loading" });
    try {
      const token = (await getAccessToken()).trim();
      if (!token || !crypto.subtle) throw new Error("Unavailable");
      const response = await fetch(`/dev/v1/reviews/${encodeURIComponent(reviewCaseId)}/content`, {
        method: "GET", headers: { Authorization: `Bearer ${token}`, "X-Tenant-ID": tenantId, Accept: "application/octet-stream" },
        credentials: "omit", cache: "no-store", redirect: "error", mode: "same-origin", signal: controller.signal,
      });
      const digest = ETAG.exec(response.headers.get("ETag") ?? "")?.[1];
      const type = (response.headers.get("Content-Type") ?? "").split(";", 1)[0]!.trim().toLowerCase();
      const length = response.headers.get("Content-Length");
      if (response.status !== 200 || !digest || !TYPES.has(type) || !response.body
        || (length !== null && (!/^\d+$/u.test(length) || Number(length) > MAX_BYTES))) {
        await response.body?.cancel().catch(() => undefined);
        throw new Error("Invalid content");
      }
      const reader = response.body.getReader();
      const chunks: Uint8Array[] = [];
      let size = 0;
      for (;;) {
        const next = await reader.read();
        if (next.done) break;
        size += next.value.byteLength;
        if (size > MAX_BYTES) { await reader.cancel().catch(() => undefined); throw new Error("Content too large"); }
        chunks.push(next.value);
      }
      if (!size || (length !== null && size !== Number(length))) throw new Error("Invalid length");
      const bytes = new Uint8Array(size);
      let offset = 0;
      for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
      const actual = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes.buffer)),
        byte => byte.toString(16).padStart(2, "0")).join("");
      if (actual !== digest) throw new Error("Digest mismatch");
      if (active.current !== controller || controller.signal.aborted) return;
      const objectUrl = URL.createObjectURL(new Blob([bytes.buffer], { type }));
      url.current = objectUrl;
      setState({ kind: "ready", url: objectUrl, type });
    } catch {
      if (active.current === controller && !controller.signal.aborted) setState({ kind: "failed" });
    } finally {
      if (active.current === controller) active.current = null;
    }
  };
  return <section aria-label="Exact review subject content">
    <h6>Review subject content</h6>
    <p>Read the case-authorized immutable version. Whole-file preview is limited to 8 MiB.</p>
    {state.kind !== "ready" && <button type="button" disabled={state.kind === "loading" || !ID.test(reviewCaseId)
      || !SUBJECT.test(subjectReference)} onClick={() => void load()}>Load verified review subject</button>}
    {state.kind === "loading" && <p role="status">Reading and verifying the review subject…</p>}
    {state.kind === "failed" && <p role="alert">The exact review subject could not be read and verified. No content is shown.</p>}
    {state.kind === "ready" && <>
      <p role="status">Review subject bytes verified against the host's SHA-256.</p>
      {state.type === "video/mp4" ? <video controls preload="metadata" src={state.url} aria-label="Review subject video" />
        : state.type === "audio/wav" ? <audio controls preload="metadata" src={state.url} aria-label="Review subject audio" />
          : <img src={state.url} alt="Review subject" />}
    </>}
  </section>;
}
