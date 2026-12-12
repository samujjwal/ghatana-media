import React from "react";
import { DevContentError, sha256Hex } from "./devArtifactContent";
import {
  describeVoiceFailure, DevVoiceHostError, languageLabel, parseVoiceCapabilities, parseVoiceSynthesisView,
  verifyVoiceSynthesisResponse, voicesForLocale,
  type DevVoiceSynthesisPort, type DevVoiceTimelinePlacement, type VoiceCapabilities, type VoiceFailure, type VoiceSynthesisView,
} from "./devVoiceSynthesis";
import { DevVerifiedContent } from "./DevVerifiedContent";

export interface VoiceSynthesisPanelProps {
  /** Keep one stable port object per host/authorization context; replace it when switching contexts. Retry IDs are scoped to this object. */
  readonly voice: DevVoiceSynthesisPort;
  readonly locked?: boolean;
  /** Injectable for deterministic tests; must return a fresh opaque id per call. */
  readonly newRequestId?: () => string;
}

type CapabilitiesState =
  | { readonly phase: "loading" }
  | { readonly phase: "failed"; readonly failure: VoiceFailure }
  | { readonly phase: "loaded"; readonly capabilities: VoiceCapabilities };
type Attempt = { readonly requestId: string; readonly pending: Set<symbol>; unknown: boolean; known: boolean };
type AttemptHistory = { currentFingerprint: string | null; readonly unresolvedByFingerprint: Map<string, Attempt> };
type ActiveAttempt = { readonly owner: DevVoiceSynthesisPort; readonly fingerprint: string; readonly requestId: string };
type Synthesis = { readonly view: VoiceSynthesisView; readonly via: "created" | "replayed" | "reopened"; readonly requestId: string };
type FormField = "voice" | "locale" | "text" | "rate";
type Placement = { readonly phase: "idle" } | { readonly phase: "pending" }
  | { readonly phase: "placed"; readonly placement: DevVoiceTimelinePlacement } | { readonly phase: "failed"; readonly text: string };

let counter = 0;
const defaultRequestId = (): string => {
  const random = typeof globalThis.crypto?.randomUUID === "function" ? globalThis.crypto.randomUUID() : `${Date.now().toString(36)}-${(counter++).toString(36)}`;
  return `voice-${random}`;
};

const TONE_HEADING: Readonly<Record<VoiceFailure["tone"], string>> = {
  denied: "Denied", unsupported: "Not supported", unknown: "Outcome unknown", unavailable: "Unavailable", invalid: "Not registered",
};

function settleAttempt(
  history: AttemptHistory, fingerprint: string, attempt: Attempt, operation: symbol, outcome: "known" | "unknown",
): void {
  attempt.pending.delete(operation);
  if (outcome === "known") {
    attempt.known = true;
    attempt.unknown = false;
  } else if (!attempt.known) {
    attempt.unknown = true;
  }
  if (attempt.pending.size === 0 && !attempt.unknown
    && history.unresolvedByFingerprint.get(fingerprint) === attempt) {
    history.unresolvedByFingerprint.delete(fingerprint);
  }
}

/**
 * DEV_ONLY voice synthesis. The voices, locales, limits, licence and attribution notice are read from the host and
 * never hard-coded; a stock-voice clip is synthesized from the typed text, verified against its registered SHA-256
 * before it can be played, and may be placed on a project timeline audio track. No voice cloning exists here.
 */
export function VoiceSynthesisPanel({ voice, locked = false, newRequestId = defaultRequestId }: VoiceSynthesisPanelProps): React.ReactElement {
  const idPrefix = React.useId().replace(/:/gu, "");
  const scopedId = (value: string): string => idPrefix + "-" + value;
  const [state, setState] = React.useState<CapabilitiesState>({ phase: "loading" });
  const [selectedVoice, setSelectedVoice] = React.useState("");
  const [selectedLocale, setSelectedLocale] = React.useState("");
  const [text, setText] = React.useState("");
  const [rate, setRate] = React.useState("1");
  const [pending, setPending] = React.useState<"synthesize" | "read" | null>(null);
  const [outputId, setOutputId] = React.useState("");
  const [failure, setFailure] = React.useState<VoiceFailure | null>(null);
  const [formErrors, setFormErrors] = React.useState<Partial<Record<FormField, string>>>({});
  const [shown, setShown] = React.useState<Synthesis | null>(null);
  const [placement, setPlacement] = React.useState<Placement>({ phase: "idle" });
  const attemptsByVoice = React.useRef(new WeakMap<DevVoiceSynthesisPort, AttemptHistory>());
  const currentAttempt = React.useRef<ActiveAttempt | null>(null);
  const synthesisInFlight = React.useRef<symbol | null>(null);
  const resultHeading = React.useRef<HTMLHeadingElement | null>(null);
  const voiceField = React.useRef<HTMLSelectElement | null>(null);
  const localeField = React.useRef<HTMLSelectElement | null>(null);
  const textField = React.useRef<HTMLTextAreaElement | null>(null);
  const rateField = React.useRef<HTMLInputElement | null>(null);
  const alive = React.useRef(true);
  const currentVoice = React.useRef(voice);
  const voiceGeneration = React.useRef(0);

  const ownsCurrentView = React.useCallback((owner: DevVoiceSynthesisPort, generation: number): boolean =>
    alive.current && currentVoice.current === owner && voiceGeneration.current === generation, []);

  React.useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; };
  }, []);

  React.useLayoutEffect(() => {
    if (currentVoice.current !== voice) {
      const previousHistory = attemptsByVoice.current.get(currentVoice.current);
      if (previousHistory) previousHistory.currentFingerprint = null;
      currentVoice.current = voice;
      currentAttempt.current = null;
      synthesisInFlight.current = null;
      setState({ phase: "loading" });
      setSelectedVoice("");
      setSelectedLocale("");
      setText("");
      setPending(null);
      setOutputId("");
      setFailure(null);
      setFormErrors({});
      setShown(null);
      setPlacement({ phase: "idle" });
    }
    voiceGeneration.current += 1;
    return () => { voiceGeneration.current += 1; };
  }, [voice]);

  const loadCapabilities = React.useCallback(async (): Promise<void> => {
    const owner = voice;
    const generation = voiceGeneration.current;
    setState({ phase: "loading" });
    try {
      const response = await voice.getCapabilities();
      const capabilities = parseVoiceCapabilities(response.body);
      if (!ownsCurrentView(owner, generation)) return;
      setState({ phase: "loaded", capabilities });
      const locale = capabilities.verifiedLanguages.includes(selectedLocale) ? selectedLocale : capabilities.verifiedLanguages[0] ?? "";
      setSelectedLocale(locale);
      const offered = voicesForLocale(capabilities, locale);
      setSelectedVoice((current) => offered.includes(current) ? current
        : capabilities.defaultVoice && offered.includes(capabilities.defaultVoice) ? capabilities.defaultVoice : offered[0] ?? "");
    } catch (error) {
      if (ownsCurrentView(owner, generation)) setState({ phase: "failed", failure: describeVoiceFailure(error) });
    }
  }, [voice, ownsCurrentView]); // eslint-disable-line react-hooks/exhaustive-deps -- the selected locale is only a first-load default
  React.useEffect(() => { void loadCapabilities(); }, [loadCapabilities]);

  // A new result takes focus so keyboard and screen-reader users land on it.
  React.useEffect(() => { if (shown) resultHeading.current?.focus(); }, [shown]);

  const capabilities = state.phase === "loaded" ? state.capabilities : null;
  const offeredVoices = capabilities ? voicesForLocale(capabilities, selectedLocale) : [];
  const usable = !!capabilities && capabilities.ready && capabilities.voices.length > 0 && capabilities.verifiedLanguages.length > 0;
  const chooseLocale = (locale: string): void => {
    setSelectedLocale(locale);
    clearFormErrors("locale", "voice");
    if (!capabilities) return;
    const offered = voicesForLocale(capabilities, locale);
    setSelectedVoice((current) => offered.includes(current) ? current
      : capabilities.defaultVoice && offered.includes(capabilities.defaultVoice) ? capabilities.defaultVoice : offered[0] ?? "");
  };
  const disabled = locked || pending !== null || placement.phase === "pending" || !usable;
  const validOutputId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(outputId.trim());
  const errorId = (field: FormField): string => scopedId(`voice-${field}-error`);
  const clearFormErrors = (...fields: FormField[]): void => {
    setFormErrors((current) => {
      const next = { ...current };
      for (const field of fields) delete next[field];
      return next;
    });
  };

  const synthesize = async (event: React.FormEvent): Promise<void> => {
    event.preventDefault();
    if (!capabilities || disabled || synthesisInFlight.current !== null) return;
    const errors: Partial<Record<FormField, string>> = {};
    const trimmed = text.trim();
    if (!selectedVoice) errors.voice = "Choose a voice.";
    if (!selectedLocale) errors.locale = "Choose a locale.";
    if (!trimmed) errors.text = "Enter the text to speak.";
    else if (text.length > capabilities.maxTextChars) errors.text = `The text is limited to ${capabilities.maxTextChars} characters.`;
    const speakingRate = Number(rate);
    if (!rate.trim() || !Number.isFinite(speakingRate) || speakingRate < 0.5 || speakingRate > 2) errors.rate = "Speaking rate must be a number from 0.5 to 2.0.";
    setFormErrors(errors);
    if (errors.voice) voiceField.current?.focus();
    else if (errors.locale) localeField.current?.focus();
    else if (errors.text) textField.current?.focus();
    else if (errors.rate) rateField.current?.focus();
    if (Object.keys(errors).length > 0) return;

    // Hash the text so the retained retry key identifies the input without retaining its contents.
    const owner = voice;
    const generation = voiceGeneration.current;
    const operation = Symbol("voice-synthesis");
    synthesisInFlight.current = operation;
    setPending("synthesize"); setFailure(null); setShown(null); setPlacement({ phase: "idle" });
    let dispatched = false;
    let fingerprint: string | null = null;
    let history: AttemptHistory | null = null;
    let attempt: Attempt | null = null;
    try {
      const textFingerprint = await sha256Hex(new TextEncoder().encode(text));
      if (!ownsCurrentView(owner, generation)) return;
      fingerprint = JSON.stringify([selectedVoice, selectedLocale, speakingRate, textFingerprint]);
      history = attemptsByVoice.current.get(owner) ?? null;
      if (!history) {
        history = { currentFingerprint: null, unresolvedByFingerprint: new Map() };
        attemptsByVoice.current.set(owner, history);
      }
      const unresolved = history.unresolvedByFingerprint.get(fingerprint) ?? null;
      const active = currentAttempt.current;
      const requestId = unresolved?.requestId
        ?? (history.currentFingerprint === fingerprint && active?.owner === owner && active.fingerprint === fingerprint
          ? active.requestId : newRequestId());
      currentAttempt.current = { owner, fingerprint, requestId };
      history.currentFingerprint = fingerprint;
      attempt = unresolved ?? { requestId, pending: new Set(), unknown: false, known: false };
      const request = { requestId, text, voice: selectedVoice, locale: selectedLocale, speakingRate };
      // Record the request as pending before dispatch so a host switch preserves its identity until outcome is known.
      attempt.pending.add(operation);
      history.unresolvedByFingerprint.set(fingerprint, attempt);
      dispatched = true;
      const response = await owner.synthesize(request);
      const view = await verifyVoiceSynthesisResponse(response, request);
      settleAttempt(history, fingerprint, attempt, operation, "known");
      if (!ownsCurrentView(owner, generation)) return;
      setShown({ view, via: view.replayed ? "replayed" : "created", requestId });
    } catch (error) {
      const invalidConfiguration = dispatched && error instanceof DevVoiceHostError
        && error.code === "INVALID_CONFIGURATION" && error.status === 0;
      const described = dispatched && !invalidConfiguration ? describeVoiceFailure(error) : null;
      if (dispatched && history && fingerprint && attempt) {
        settleAttempt(history, fingerprint, attempt, operation,
          !invalidConfiguration && described?.tone === "unknown" ? "unknown" : "known");
      }
      if (ownsCurrentView(owner, generation)) {
        setShown(null);
        setFailure(described ?? {
          code: invalidConfiguration && error instanceof DevVoiceHostError ? error.code
            : error instanceof DevContentError ? error.code : "CONTENT_VERIFICATION_UNAVAILABLE",
          tone: "unavailable",
          text: `${error instanceof Error ? error.message : "The text could not be verified."} No synthesis request was sent.`,
        });
      }
    } finally {
      if (synthesisInFlight.current === operation) synthesisInFlight.current = null;
      if (ownsCurrentView(owner, generation)) setPending(null);
    }
  };

  const reopen = async (event: React.FormEvent): Promise<void> => {
    event.preventDefault();
    if (locked || pending || placement.phase === "pending" || !validOutputId || !voice.readOutput) return;
    const owner = voice;
    const generation = voiceGeneration.current;
    setPending("read"); setFailure(null); setShown(null); setPlacement({ phase: "idle" });
    try {
      const id = outputId.trim();
      const view = parseVoiceSynthesisView(await owner.readOutput!(id), id);
      if (ownsCurrentView(owner, generation)) setShown({ view, via: "reopened", requestId: view.requestId ?? id });
    } catch (error) {
      if (ownsCurrentView(owner, generation)) setFailure({
        code: error instanceof DevVoiceHostError ? error.code : "INVALID_RESPONSE",
        tone: error instanceof DevVoiceHostError && error.status === 403 ? "denied" : "unavailable",
        text: error instanceof DevVoiceHostError ? error.message : "The saved synthesis could not be read.",
      });
    } finally {
      if (ownsCurrentView(owner, generation)) setPending(null);
    }
  };

  const addToTimeline = async (): Promise<void> => {
    if (!shown || !voice.addToTimeline || placement.phase === "pending") return;
    const owner = voice;
    const generation = voiceGeneration.current;
    const clip = shown;
    setPlacement({ phase: "pending" });
    try {
      const result = await owner.addToTimeline!({
        clipId: `voice-${clip.requestId}`.slice(0, 128), artifactId: clip.view.artifact.artifactId,
        artifactVersionId: clip.view.artifact.artifactVersionId, sha256: clip.view.artifact.sha256,
        durationMillis: clip.view.durationMillis, sampleRate: clip.view.sampleRate,
      });
      if (ownsCurrentView(owner, generation)) setPlacement({ phase: "placed", placement: result });
    } catch (error) {
      const described = describeVoiceFailure(error);
      if (ownsCurrentView(owner, generation)) setPlacement({ phase: "failed", text: `${described.code}: ${described.text}` });
    }
  };

  return <section aria-labelledby={scopedId("voice-synthesis-title")} className="voice-synthesis" data-voice-state={state.phase}>
    <h2 id={scopedId("voice-synthesis-title")}>Voice synthesis</h2>
    <p className="voice-scope">DEV_ONLY local text-to-speech with stock voices. No voice cloning; no quality, approval or delivery claim.</p>

    <p role={state.phase === "failed" ? "alert" : "status"} aria-live="polite" aria-atomic="true" aria-busy={state.phase === "loading"} data-capabilities-status>
      {state.phase === "loading" && "Reading the admitted voices and locales from the host…"}
      {state.phase === "failed" && `${state.failure.code}: ${state.failure.text}`}
      {capabilities && usable && `Model ${capabilities.modelId ?? "unknown"} is verified on this host with ${capabilities.voices.length} admitted voice${capabilities.voices.length === 1 ? "" : "s"}.`}
      {capabilities && !usable && `Voice synthesis is not available on this host (model state ${capabilities.installState}). Nothing can be synthesized.`}
    </p>
    {state.phase === "failed" && <p><button type="button" onClick={() => void loadCapabilities()}>Retry reading capabilities</button></p>}

    {capabilities && <aside aria-labelledby={scopedId("voice-licence-title")} className="voice-licence" data-voice-licence>
      <h3 id={scopedId("voice-licence-title")}>Licence and attribution</h3>
      <p>
        Model <strong>{capabilities.modelId ?? "unknown"}</strong>{capabilities.revision ? <> (revision <code>{capabilities.revision}</code>)</> : null},
        licence <strong>{capabilities.licenseSpdx ?? "unknown"}</strong>.
      </p>
      {capabilities.attributionNotice
        ? <p data-attribution-notice>{capabilities.attributionNotice}{capabilities.noticeRequired ? " The notice must accompany redistribution." : ""}</p>
        : <p>The host returned no attribution notice.</p>}
      <p>Synthesized speech: disclose it as synthetic when you share it. Voice cloning is {capabilities.voiceCloning === "NOT_SUPPORTED" ? "not supported" : `reported as ${capabilities.voiceCloning ?? "unknown"}`} by this model.</p>
    </aside>}

    <form onSubmit={(event) => void synthesize(event)} aria-describedby={scopedId("voice-synthesis-help")} noValidate>
      <p id={scopedId("voice-synthesis-help")}>Only voices and locales the installed model verifies are offered.</p>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-select")}>Voice</label>
        <select id={scopedId("voice-select")} ref={voiceField} value={selectedVoice} disabled={disabled}
          aria-invalid={formErrors.voice ? true : undefined} aria-errormessage={formErrors.voice ? errorId("voice") : undefined}
          onChange={(event) => { setSelectedVoice(event.currentTarget.value); clearFormErrors("voice"); }}>
          {offeredVoices.map((name) => <option key={name} value={name}>{name}</option>)}
        </select>
      </div>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-locale")}>Locale</label>
        <select id={scopedId("voice-locale")} ref={localeField} value={selectedLocale} disabled={disabled}
          aria-invalid={formErrors.locale ? true : undefined} aria-errormessage={formErrors.locale ? errorId("locale") : undefined}
          onChange={(event) => chooseLocale(event.currentTarget.value)}>
          {capabilities?.verifiedLanguages.map((tag) => <option key={tag} value={tag}>{languageLabel(tag)}</option>)}
        </select>
      </div>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-text")}>Text to speak</label>
        <textarea id={scopedId("voice-text")} ref={textField} rows={4} value={text} disabled={disabled}
          maxLength={capabilities?.maxTextChars} aria-describedby={scopedId("voice-text-count")}
          aria-invalid={formErrors.text ? true : undefined} aria-errormessage={formErrors.text ? errorId("text") : undefined}
          onChange={(event) => { setText(event.currentTarget.value); clearFormErrors("text"); }} />
        <p id={scopedId("voice-text-count")} className="voice-count">{text.length} of {capabilities?.maxTextChars ?? "…"} characters</p>
      </div>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-rate")}>Speaking rate (0.5 to 2.0)</label>
        <input id={scopedId("voice-rate")} ref={rateField} type="number" inputMode="decimal" min={0.5} max={2} step={0.1} value={rate} disabled={disabled}
          aria-invalid={formErrors.rate ? true : undefined} aria-errormessage={formErrors.rate ? errorId("rate") : undefined}
          onChange={(event) => { setRate(event.currentTarget.value); clearFormErrors("rate"); }} />
      </div>
      {Object.keys(formErrors).length > 0 && <ul role="alert" className="voice-errors">
        {(Object.entries(formErrors) as [FormField, string][]).map(([field, message]) => <li key={field} id={errorId(field)}>{message}</li>)}
      </ul>}
      <p><button type="submit" disabled={disabled} aria-busy={pending === "synthesize"}>{pending === "synthesize" ? "Synthesizing…" : "Synthesize"}</button></p>
    </form>

    {voice.readOutput && <form aria-label="Reopen a saved synthesis" onSubmit={(event) => void reopen(event)}>
      <div className="voice-field"><label htmlFor={scopedId("voice-output-id")}>Synthesis artifact ID</label>
        <input id={scopedId("voice-output-id")} value={outputId} onChange={(event) => setOutputId(event.currentTarget.value)}
          maxLength={128} autoComplete="off" disabled={locked || pending !== null} /></div>
      <p><button type="submit" disabled={locked || pending !== null || placement.phase === "pending" || !validOutputId}>Reopen synthesis</button></p>
    </form>}

    <p role="status" aria-live="polite" aria-atomic="true" data-synthesis-status>
      {pending === "read" ? "Reading the saved synthesis." : pending === "synthesize" ? "Synthesizing with the local model. The result is shown only after the host registers it." : shown?.via === "reopened" ? "Saved synthesis reopened." : shown ? "Synthesis registered." : "Nothing synthesized yet."}
    </p>

    {failure && <div role="alert" className="voice-failure" data-failure-code={failure.code} data-failure-tone={failure.tone}>
      <h3>{TONE_HEADING[failure.tone]}</h3>
      <p><code>{failure.code}</code> {failure.text}</p>
    </div>}

    {shown && <section aria-labelledby={scopedId("voice-result-title")} className="voice-result" data-synthesis-result>
      <h3 id={scopedId("voice-result-title")} ref={resultHeading} tabIndex={-1}>Synthesized clip</h3>
      <dl>
        <dt>Voice</dt><dd data-result-voice>{shown.view.voice}</dd>
        <dt>Locale</dt><dd>{shown.view.locale ?? "not reported"}</dd>
        <dt>Duration</dt><dd data-result-duration>{(shown.view.durationMillis / 1000).toFixed(2)} s</dd>
        <dt>Sample rate</dt><dd>{shown.view.sampleRate} Hz, mono</dd>
        <dt>Artifact</dt><dd><code>{shown.view.artifact.artifactId}</code></dd>
        <dt>Version</dt><dd><code>{shown.view.artifact.artifactVersionId}</code></dd>
        <dt>Outcome</dt><dd>{shown.via === "reopened" ? "Reopened the stored clip." : shown.via === "replayed" ? "Replayed: the same request identifier returned the existing clip." : "Created."}</dd>
      </dl>
      {shown.view.note && <p>{shown.view.note}</p>}
      <DevVerifiedContent key={shown.view.artifact.artifactVersionId} reader={voice.readArtifactContent ? { readArtifactContent: voice.readArtifactContent } : undefined}
        artifact={shown.view.artifact} kind="wav" locked={locked} />
      <p>
        <button type="button" onClick={() => void addToTimeline()} disabled={locked || !voice.addToTimeline || placement.phase === "pending"}
          aria-describedby={scopedId("voice-timeline-status")}>{placement.phase === "pending" ? "Adding to timeline…" : "Add to timeline"}</button>
      </p>
      <p id={scopedId("voice-timeline-status")} role="status" aria-live="polite" aria-atomic="true" data-timeline-status={placement.phase}>
        {!voice.addToTimeline && "This host exposes no project timeline to this page."}
        {voice.addToTimeline && placement.phase === "idle" && "Places this exact version as an audio clip on a project timeline."}
        {placement.phase === "pending" && "Writing the audio clip to the timeline…"}
        {placement.phase === "placed" && `Added clip ${placement.placement.clipId} to audio track ${placement.placement.trackId} of project ${placement.placement.projectId} (revision ${placement.placement.revisionId}).`}
        {placement.phase === "failed" && placement.text}
      </p>
    </section>}
  </section>;
}
