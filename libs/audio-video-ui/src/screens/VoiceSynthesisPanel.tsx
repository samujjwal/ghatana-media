import React from "react";
import { DevContentError, describeContentFailure, readVerifiedContent, sha256Hex, type RegisteredArtifact } from "./devArtifactContent";
import {
  describeVoiceFailure, DevVoiceHostError, languageLabel, parseVoiceCapabilities, parseVoiceSynthesisView, voicePcmSampleCount,
  verifyVoiceSynthesisResponse, voicesForLocale,
  type DevVoiceSynthesisPort, type DevVoiceTimelinePlacement, type VoiceCapabilities, type VoiceFailure, type VoiceSynthesisView,
} from "./devVoiceSynthesis";
import { DevVerifiedContent } from "./DevVerifiedContent";

export interface VoiceSynthesisPanelProps {
  /** Keep one stable port object per host/authorization context; replace it when switching contexts. Retry IDs are scoped to this object. */
  readonly voice: DevVoiceSynthesisPort;
  readonly locked?: boolean;
  /** Open the real mixer with this exact, verified output. Does not submit a mix. */
  readonly onOpenInMixer?: (artifact: RegisteredArtifact) => void;
  /** Open the host's rights inspector for this exact output. Does not grant source-use rights. */
  readonly onInspectSourceRights?: (artifact: RegisteredArtifact) => void;
  /** Optional host controls for the exact verified output. */
  readonly renderWavPlayer?: (url: string, artifact: RegisteredArtifact) => React.ReactNode;
  /** Injectable for deterministic tests; must return a fresh opaque id per call. */
  readonly newRequestId?: () => string;
}

type CapabilitiesState =
  | { readonly phase: "loading" }
  | { readonly phase: "failed"; readonly failure: VoiceFailure }
  | { readonly phase: "loaded"; readonly capabilities: VoiceCapabilities };
type Attempt = { readonly requestId: string; readonly pending: Set<symbol>; unknown: boolean; known: boolean; fenced?: VoiceFailure };
type AttemptHistory = { currentFingerprint: string | null; readonly unresolvedByFingerprint: Map<string, Attempt> };
type ActiveAttempt = { readonly owner: DevVoiceSynthesisPort; readonly fingerprint: string; readonly requestId: string; completed: boolean };
type Synthesis = { readonly view: VoiceSynthesisView; readonly via: "created" | "replayed" | "reopened"; readonly requestId: string; readonly scope: "text" | "phrase" };
type FormField = "voice" | "locale" | "text" | "rate";
type Placement = { readonly phase: "idle" } | { readonly phase: "pending"; readonly reading: boolean }
  | { readonly phase: "placed"; readonly placement: DevVoiceTimelinePlacement } | { readonly phase: "failed"; readonly text: string };
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const STREAM_PREFLIGHT_REFUSALS = new Set([
  "RENDER_CAPACITY_EXHAUSTED", "LOCALE_NOT_ADMITTED", "VOICE_NOT_ADMITTED", "VOICE_LOCALE_MISMATCH",
  "VOICE_CLONING_NOT_SUPPORTED",
]);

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

/** Split only at visible sentence endings or explicit line breaks; these are previews, not timed alignments. */
function speechPhrases(value: string): string[] {
  return value.split(/(?<=[.!?…])\s+|\r?\n+/u).map((phrase) => phrase.trim()).filter(Boolean);
}

/**
 * DEV_ONLY voice synthesis. The voices, locales, limits, licence and attribution notice are read from the host and
 * never hard-coded; a stock-voice clip is synthesized from the typed text, verified against its registered SHA-256
 * before it can be played, and may be placed on a project timeline audio track. No voice cloning exists here.
 */
export function VoiceSynthesisPanel({ voice, locked = false, onOpenInMixer, onInspectSourceRights, renderWavPlayer, newRequestId = defaultRequestId }: VoiceSynthesisPanelProps): React.ReactElement {
  const idPrefix = React.useId().replace(/:/gu, "");
  const scopedId = (value: string): string => idPrefix + "-" + value;
  const [state, setState] = React.useState<CapabilitiesState>({ phase: "loading" });
  const [selectedVoice, setSelectedVoice] = React.useState("");
  const [selectedLocale, setSelectedLocale] = React.useState("");
  const [text, setText] = React.useState("");
  const [selectedPhrase, setSelectedPhrase] = React.useState(0);
  const [rate, setRate] = React.useState("1");
  const [pending, setPending] = React.useState<"synthesize" | "read" | null>(null);
  const [streamSamples, setStreamSamples] = React.useState<number | null>(null);
  const [outputId, setOutputId] = React.useState("");
  const [outputVersionId, setOutputVersionId] = React.useState("");
  const [failure, setFailure] = React.useState<VoiceFailure | null>(null);
  const [formErrors, setFormErrors] = React.useState<Partial<Record<FormField, string>>>({});
  const [shown, setShown] = React.useState<Synthesis | null>(null);
  const [resultStale, setResultStale] = React.useState(false);
  const [placement, setPlacement] = React.useState<Placement>({ phase: "idle" });
  const [mixerRead, setMixerRead] = React.useState<{ phase: "idle" | "loading" | "opened" | "failed"; text?: string }>({ phase: "idle" });
  const mixerGeneration = React.useRef(0);
  const attemptsByVoice = React.useRef(new WeakMap<DevVoiceSynthesisPort, AttemptHistory>());
  const currentAttempt = React.useRef<ActiveAttempt | null>(null);
  const synthesisInFlight = React.useRef<symbol | null>(null);
  const resultHeading = React.useRef<HTMLHeadingElement | null>(null);
  const resultSection = React.useRef<HTMLElement | null>(null);
  const interactionGeneration = React.useRef(0);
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
      setSelectedPhrase(0);
      setPending(null);
      setStreamSamples(null);
      setOutputId("");
      setOutputVersionId("");
      setFailure(null);
      setFormErrors({});
      setShown(null);
      setResultStale(false);
      setPlacement({ phase: "idle" });
    }
    voiceGeneration.current += 1;
    return () => { voiceGeneration.current += 1; };
  }, [voice]);

  // Locking withdraws the result and invalidates pending work even if the same host subsequently unlocks.
  React.useLayoutEffect(() => {
    interactionGeneration.current += 1;
    if (locked) {
      synthesisInFlight.current = null;
      setPending(null);
      setStreamSamples(null);
      setShown(null);
      setResultStale(false);
      setFailure(null);
      setPlacement({ phase: "idle" });
    }
    return () => { interactionGeneration.current += 1; };
  }, [voice, locked]);

  const ownsInteraction = (owner: DevVoiceSynthesisPort, generation: number): boolean =>
    alive.current && currentVoice.current === owner && interactionGeneration.current === generation;

  // A pending read cannot hand off an output after the result or authorization context changes.
  React.useLayoutEffect(() => {
    mixerGeneration.current += 1;
    setMixerRead({ phase: "idle" });
    return () => { mixerGeneration.current += 1; };
  }, [shown, voice, locked, onOpenInMixer]);

  // Revoking a blob URL alone does not stop an already buffered media element.
  React.useLayoutEffect(() => {
    const result = resultSection.current;
    return () => {
      const audio = result?.querySelector("audio");
      if (audio) {
        audio.pause();
        audio.removeAttribute("src");
        audio.load();
      }
    };
  }, [shown]);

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
  const phrases = speechPhrases(text);
  const selectedPhraseText = phrases[selectedPhrase] ?? phrases[0] ?? "";
  const usable = !!capabilities && capabilities.ready && capabilities.voices.length > 0
    && capabilities.verifiedLanguages.length > 0 && !!capabilities.modelId && !!capabilities.revision
    && !!capabilities.manifestSha256 && !!capabilities.licenseSpdx;
  const capabilitiesStatusId = scopedId("voice-capabilities-status");
  const unavailableDescription = usable ? undefined : capabilitiesStatusId;
  // The visible clip belongs to the submitted inputs. Withdraw playback and
  // placement when the form changes so a previous version cannot be mistaken
  // for the edited request. The registered output remains available to reopen.
  const invalidateResult = (): void => {
    if (!shown) return;
    mixerGeneration.current += 1;
    setShown(null);
    setResultStale(true);
    setPlacement({ phase: "idle" });
  };
  const verifiedVoiceReader = shown && voice.readArtifactContent ? {
    async readArtifactContent(request: Parameters<NonNullable<DevVoiceSynthesisPort["readArtifactContent"]>>[0]) {
      const response = await voice.readArtifactContent!(request);
      const samples = voicePcmSampleCount(response.bytes, shown.view.sampleRate);
      if (samples === null || Math.floor(samples * 1000 / shown.view.sampleRate) !== shown.view.durationMillis) {
        throw new DevContentError("INVALID_VOICE_AUDIO", response.status,
          "The WAV format or sample duration differs from the registered voice result. Nothing was played or saved.");
      }
      return response;
    },
  } : undefined;
  const openInMixer = async (): Promise<void> => {
    if (locked || !shown || !verifiedVoiceReader || !onOpenInMixer || mixerRead.phase === "loading") return;
    const generation = ++mixerGeneration.current;
    const artifact = shown.view.artifact;
    setMixerRead({ phase: "loading" });
    try {
      await readVerifiedContent(verifiedVoiceReader, artifact);
      if (!alive.current || mixerGeneration.current !== generation) return;
      onOpenInMixer(artifact);
      setMixerRead({ phase: "opened" });
    } catch (error) {
      if (!alive.current || mixerGeneration.current !== generation) return;
      const failure = describeContentFailure(error);
      setMixerRead({ phase: "failed", text: `${failure.code}: ${failure.text}` });
    }
  };
  const describedBy = (...ids: (string | undefined)[]): string | undefined => {
    const present = ids.filter((id): id is string => !!id);
    return present.length > 0 ? present.join(" ") : undefined;
  };
  const chooseLocale = (locale: string): void => {
    invalidateResult();
    setSelectedLocale(locale);
    clearFormErrors("locale", "voice");
    if (!capabilities) return;
    const offered = voicesForLocale(capabilities, locale);
    setSelectedVoice((current) => offered.includes(current) ? current
      : capabilities.defaultVoice && offered.includes(capabilities.defaultVoice) ? capabilities.defaultVoice : offered[0] ?? "");
  };
  const disabled = locked || pending !== null || placement.phase === "pending" || !usable;
  const validOutputId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(outputId.trim());
  const validOutputVersion = !outputVersionId.trim() || OPAQUE_ID.test(outputVersionId.trim());
  const errorId = (field: FormField): string => scopedId(`voice-${field}-error`);
  const clearFormErrors = (...fields: FormField[]): void => {
    setFormErrors((current) => {
      const next = { ...current };
      for (const field of fields) delete next[field];
      return next;
    });
  };

  const synthesizeText = async (inputText: string, scope: "text" | "phrase", streaming = false): Promise<void> => {
    if (!capabilities || disabled || synthesisInFlight.current !== null) return;
    const errors: Partial<Record<FormField, string>> = {};
    const trimmed = inputText.trim();
    if (!selectedVoice) errors.voice = "Choose a voice.";
    if (!selectedLocale) errors.locale = "Choose a locale.";
    if (!trimmed) errors.text = "Enter the text to speak.";
    else if (inputText.length > capabilities.maxTextChars) errors.text = `The text is limited to ${capabilities.maxTextChars} characters.`;
    const speakingRate = Number(rate);
    if (!rate.trim() || !Number.isFinite(speakingRate) || speakingRate < 0.5 || speakingRate > 2) errors.rate = "Speaking rate must be a number from 0.5 to 2.0.";
    if (scope === "text" || errors.voice || errors.locale || errors.rate) setFormErrors(errors);
    if (errors.voice) voiceField.current?.focus();
    else if (errors.locale) localeField.current?.focus();
    else if (errors.text && scope === "text") textField.current?.focus();
    else if (errors.rate) rateField.current?.focus();
    if (Object.keys(errors).length > 0) return;

    // Hash the text so the retained retry key identifies the input without retaining its contents.
    const owner = voice;
    const generation = interactionGeneration.current;
    const operation = Symbol("voice-synthesis");
    synthesisInFlight.current = operation;
    setPending("synthesize"); setFailure(null); setShown(null); setResultStale(false); setPlacement({ phase: "idle" });
    let dispatched = false;
    let fingerprint: string | null = null;
    let history: AttemptHistory | null = null;
    let attempt: Attempt | null = null;
    let replayOnly = false;
    let streamed = false;
    try {
      const textFingerprint = await sha256Hex(new TextEncoder().encode(inputText));
      if (!ownsInteraction(owner, generation)) return;
      fingerprint = JSON.stringify([selectedVoice, selectedLocale, speakingRate, textFingerprint]);
      history = attemptsByVoice.current.get(owner) ?? null;
      if (!history) {
        history = { currentFingerprint: null, unresolvedByFingerprint: new Map() };
        attemptsByVoice.current.set(owner, history);
      }
      const unresolved = history.unresolvedByFingerprint.get(fingerprint) ?? null;
      // A server-side fence is durable. Repeating this request cannot dispatch
      // again; preserve its outcome across edits and host switches.
      if (unresolved?.fenced) {
        setFailure(unresolved.fenced);
        return;
      }
      const active = currentAttempt.current;
      const requestId = unresolved?.requestId
        ?? (history.currentFingerprint === fingerprint && active?.owner === owner && active.fingerprint === fingerprint
          ? active.requestId : newRequestId());
      // A lost acknowledgement or a previously verified result may only be read back.
      // A missing ledger entry must never turn a retry into another synthesis.
      replayOnly = unresolved !== null || (active?.owner === owner && active.fingerprint === fingerprint
        && active.requestId === requestId && active.completed);
      const activeAttempt = { owner, fingerprint, requestId, completed: false };
      currentAttempt.current = activeAttempt;
      history.currentFingerprint = fingerprint;
      attempt = unresolved ?? { requestId, pending: new Set(), unknown: false, known: false };
      const request = { requestId, text: inputText, voice: selectedVoice, locale: selectedLocale, speakingRate };
      // Record the request as pending before dispatch so a host switch preserves its identity until outcome is known.
      attempt.pending.add(operation);
      history.unresolvedByFingerprint.set(fingerprint, attempt);
      dispatched = true;
      if (streaming && owner.streamSynthesize) setStreamSamples(0);
      const onProgress = (count: number) => {
        if (ownsInteraction(owner, generation)) setStreamSamples(count);
      };
      streamed = Boolean(streaming && owner.streamSynthesize);
      let response;
      if (streamed) {
        const send = replayOnly ? owner.replayStreamSynthesis : owner.streamSynthesize;
        if (!send) throw new DevVoiceHostError("SYNTHESIS_REPLAY_NOT_SUPPORTED", 503, "The host cannot read back this stream.");
        response = await send.call(owner, request, onProgress);
      } else {
        const send = replayOnly ? owner.replaySynthesis : owner.synthesize;
        if (!send) throw new DevVoiceHostError("SYNTHESIS_REPLAY_NOT_SUPPORTED", 503, "The host cannot read back this request.");
        response = await send.call(owner, request);
      }
      const view = await verifyVoiceSynthesisResponse(response, request, capabilities);
      activeAttempt.completed = true;
      settleAttempt(history, fingerprint, attempt, operation, "known");
      if (!ownsInteraction(owner, generation)) return;
      setShown({ view, via: view.replayed ? "replayed" : "created", requestId, scope });
    } catch (error) {
      const invalidConfiguration = dispatched && error instanceof DevVoiceHostError
        && error.code === "INVALID_CONFIGURATION" && error.status === 0;
      const described = dispatched && !invalidConfiguration ? describeVoiceFailure(error) : null;
      if (dispatched && history && fingerprint && attempt) {
        if (error instanceof DevVoiceHostError
          && (error.code === "SPEECH_OUTCOME_UNKNOWN" || error.code === "REQUEST_OUTCOME_UNKNOWN")) {
          attempt.fenced = described ?? undefined;
        }
        settleAttempt(history, fingerprint, attempt, operation,
          replayOnly || (streamed && !invalidConfiguration && !STREAM_PREFLIGHT_REFUSALS.has(described?.code ?? ""))
            || (!invalidConfiguration && described?.tone === "unknown") ? "unknown" : "known");
      }
      if (ownsInteraction(owner, generation)) {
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
      if (ownsInteraction(owner, generation)) { setPending(null); setStreamSamples(null); }
    }
  };

  const synthesize = async (event: React.FormEvent): Promise<void> => {
    event.preventDefault();
    await synthesizeText(text, "text");
  };

  const reopen = async (event: React.FormEvent): Promise<void> => {
    event.preventDefault();
    if (locked || pending || placement.phase === "pending" || !validOutputId || !validOutputVersion || !voice.readOutput) return;
    const owner = voice;
    const generation = interactionGeneration.current;
    setPending("read"); setFailure(null); setShown(null); setResultStale(false); setPlacement({ phase: "idle" });
    try {
      const id = outputId.trim();
      const versionId = outputVersionId.trim();
      const response = versionId ? await owner.readOutput!(id, versionId) : await owner.readOutput!(id);
      const view = parseVoiceSynthesisView(response, id);
      if (versionId && view.artifact.artifactVersionId !== versionId) {
        throw new DevVoiceHostError("INVALID_RESPONSE", response.status, "The host returned a different voice artifact version.");
      }
      if (ownsInteraction(owner, generation)) setShown({ view, via: "reopened", requestId: view.requestId ?? id, scope: "text" });
    } catch (error) {
      if (ownsInteraction(owner, generation)) setFailure({
        code: error instanceof DevVoiceHostError ? error.code : "INVALID_RESPONSE",
        tone: error instanceof DevVoiceHostError && error.status === 403 ? "denied" : "unavailable",
        text: error instanceof DevVoiceHostError ? error.message : "The saved synthesis could not be read.",
      });
    } finally {
      if (ownsInteraction(owner, generation)) setPending(null);
    }
  };

  const inspectTimeline = async (saved?: { projectId: string; revisionId: string }): Promise<void> => {
    if (locked || !shown || placement.phase === "pending") return;
    const owner = voice;
    if (saved ? !owner.readTimelinePlacement : !owner.addToTimeline) return;
    if (saved && (!OPAQUE_ID.test(saved.projectId) || !OPAQUE_ID.test(saved.revisionId))) {
      setPlacement({ phase: "failed", text: "Enter valid project and revision IDs. No read or edit was requested." });
      return;
    }
    const generation = interactionGeneration.current;
    const clip = shown;
    let dispatched = false;
    setPlacement({ phase: "pending", reading: !!saved });
    try {
      const key = `voice-${clip.requestId}`;
      const clipId = key.length <= 128 ? key : `voice-${await sha256Hex(new TextEncoder().encode(key))}`;
      if (!ownsInteraction(owner, generation)) return;
      const request = {
        clipId, artifactId: clip.view.artifact.artifactId,
        artifactVersionId: clip.view.artifact.artifactVersionId, sha256: clip.view.artifact.sha256,
        durationMillis: clip.view.durationMillis, sampleRate: clip.view.sampleRate,
      };
      dispatched = true;
      const result = saved
        ? await owner.readTimelinePlacement!(request, saved.projectId, saved.revisionId)
        : await owner.addToTimeline!(request);
      if (!ownsInteraction(owner, generation)) return;
      if (![result.projectId, result.timelineId, result.revisionId, result.clipId, result.trackId]
        .every(id => typeof id === "string" && OPAQUE_ID.test(id))
        || result.clipId !== clipId || (saved && (result.projectId !== saved.projectId
          || result.revisionId !== saved.revisionId))) {
        throw new DevVoiceHostError(saved ? "REVISION_CONFLICT" : "OUTCOME_UNKNOWN", saved ? 409 : 0,
          "The host returned an invalid clip or revision identity.");
      }
      setPlacement({ phase: "placed", placement: saved ? { ...result, observedOnly: true } : result });
    } catch (error) {
      if (!ownsInteraction(owner, generation)) return;
      const host = error instanceof DevVoiceHostError ? error : null;
      const explanation = saved ? "The saved placement could not be verified. No edit was requested."
        : dispatched && (!host || host.code === "OUTCOME_UNKNOWN" || host.status === 0 || host.status >= 500)
          ? "Placement is unconfirmed. Retry Add to timeline for this clip or check the saved revision."
          : "No timeline placement was confirmed.";
      setPlacement({ phase: "failed", text: `${host?.code ?? "INVALID_RESPONSE"}: ${host?.message ?? ""} ${explanation}` });
    }
  };

  return <section aria-labelledby={scopedId("voice-synthesis-title")} className="voice-synthesis" data-voice-state={state.phase}>
    <h2 id={scopedId("voice-synthesis-title")}>Voice synthesis</h2>
    <p className="voice-scope">DEV_ONLY local text-to-speech with stock voices. No voice cloning; no quality, approval or delivery claim.</p>

    <p id={capabilitiesStatusId} role={state.phase === "failed" ? "alert" : "status"} aria-live="polite" aria-atomic="true" aria-busy={state.phase === "loading"} data-capabilities-status>
      {state.phase === "loading" && "Reading the admitted voices and locales from the host…"}
      {state.phase === "failed" && `${state.failure.code}: ${state.failure.text}`}
      {capabilities && usable && `Model ${capabilities.modelId ?? "unknown"} is verified on this host with ${capabilities.voices.length} admitted voice${capabilities.voices.length === 1 ? "" : "s"}.`}
      {capabilities && !usable && `Voice synthesis is not available on this host (model state ${capabilities.installState}). Nothing can be synthesized.`}
    </p>
    {state.phase === "failed" && <p><button type="button" disabled={locked} onClick={() => void loadCapabilities()}>Retry reading capabilities</button></p>}

    {capabilities && <aside aria-labelledby={scopedId("voice-licence-title")} className="voice-licence" data-voice-licence>
      <h3 id={scopedId("voice-licence-title")}>Licence and attribution</h3>
      <p>
        Model <strong>{capabilities.modelId ?? "unknown"}</strong>{capabilities.revision ? <> (revision <code>{capabilities.revision}</code>)</> : null},
        licence <strong>{capabilities.licenseSpdx ?? "unknown"}</strong>.
      </p>
      {capabilities.manifestSha256 && <p data-engine-manifest-sha256={capabilities.manifestSha256}>
        Installed model manifest SHA-256: <code className="voice-hash">{capabilities.manifestSha256}</code>.
      </p>}
      {capabilities.attributionNotice
        ? <p data-attribution-notice>{capabilities.attributionNotice}{capabilities.noticeRequired ? " The notice must accompany redistribution." : ""}</p>
        : <p>The host returned no attribution notice.</p>}
      <p>This identifies the installed stock model. Its license is not a consent record for a person's voice.</p>
      <p>Synthesized speech: disclose it as synthetic when you share it. Voice cloning is {capabilities.voiceCloning === "NOT_SUPPORTED" ? "not supported" : `reported as ${capabilities.voiceCloning ?? "unknown"}`} by this model.</p>
    </aside>}

    <aside aria-labelledby={scopedId("voice-authority-title")} className="voice-licence" data-voice-authority>
      <h3 id={scopedId("voice-authority-title")}>Voice source and consent</h3>
      <p>This host has not supplied a person-voice source, exact source version, intended purpose, or current consent/revocation observation. Person-specific training, cloning, and voice-stem processing are unavailable in this workflow.</p>
      <p>The hosted operation below uses only a host-listed stock voice. A model licence does not establish a person's consent.</p>
    </aside>

    <form onSubmit={(event) => void synthesize(event)} aria-describedby={scopedId("voice-synthesis-help")} noValidate>
      <p id={scopedId("voice-synthesis-help")}>Only voices and locales the installed model verifies are offered.</p>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-select")}>Voice</label>
        <select id={scopedId("voice-select")} ref={voiceField} value={selectedVoice} disabled={disabled}
          aria-describedby={unavailableDescription}
          aria-invalid={formErrors.voice ? true : undefined} aria-errormessage={formErrors.voice ? errorId("voice") : undefined}
          onChange={(event) => { invalidateResult(); setSelectedVoice(event.currentTarget.value); clearFormErrors("voice"); }}>
          {offeredVoices.map((name) => <option key={name} value={name}>{name}</option>)}
        </select>
      </div>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-locale")}>Locale</label>
        <select id={scopedId("voice-locale")} ref={localeField} value={selectedLocale} disabled={disabled}
          aria-describedby={unavailableDescription}
          aria-invalid={formErrors.locale ? true : undefined} aria-errormessage={formErrors.locale ? errorId("locale") : undefined}
          onChange={(event) => chooseLocale(event.currentTarget.value)}>
          {capabilities?.verifiedLanguages.map((tag) => <option key={tag} value={tag}>{languageLabel(tag)}</option>)}
        </select>
      </div>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-text")}>Text to speak</label>
        <textarea id={scopedId("voice-text")} ref={textField} rows={4} value={text} disabled={disabled}
          maxLength={capabilities?.maxTextChars} aria-describedby={describedBy(scopedId("voice-text-count"), unavailableDescription)}
          aria-invalid={formErrors.text ? true : undefined} aria-errormessage={formErrors.text ? errorId("text") : undefined}
          onChange={(event) => { invalidateResult(); setText(event.currentTarget.value); setSelectedPhrase(0); clearFormErrors("text"); }} />
        <p id={scopedId("voice-text-count")} className="voice-count">{text.length} of {capabilities?.maxTextChars ?? "…"} characters</p>
      </div>
      <fieldset aria-describedby={describedBy(scopedId("voice-phrase-help"), unavailableDescription)}>
        <legend>Phrase preview</legend>
        <p id={scopedId("voice-phrase-help")}>Choose one sentence or line from the text. The selected phrase is sent as its own real stock-voice synthesis request; this does not add timing or source authorization.</p>
        <div className="voice-field">
          <label htmlFor={scopedId("voice-phrase-select")}>Phrase to preview</label>
          <select id={scopedId("voice-phrase-select")} value={phrases.length ? Math.min(selectedPhrase, phrases.length - 1) : ""}
            disabled={disabled || phrases.length === 0}
            aria-describedby={describedBy(scopedId("voice-phrase-help"), unavailableDescription)}
            onChange={(event) => { invalidateResult(); setSelectedPhrase(Number(event.currentTarget.value)); }}>
            {phrases.map((phrase, index) => <option key={`${index}-${phrase}`} value={index}>
              {`Phrase ${index + 1}: ${phrase.length > 90 ? `${phrase.slice(0, 87)}…` : phrase}`}
            </option>)}
          </select>
        </div>
        <button type="button" onClick={() => void synthesizeText(selectedPhraseText, "phrase")}
          disabled={disabled || phrases.length === 0}
          aria-describedby={describedBy(scopedId("voice-phrase-help"), unavailableDescription)}>
          Preview selected phrase
        </button>
      </fieldset>
      <div className="voice-field">
        <label htmlFor={scopedId("voice-rate")}>Speaking rate (0.5 to 2.0)</label>
        <input id={scopedId("voice-rate")} ref={rateField} type="number" inputMode="decimal" min={0.5} max={2} step={0.1} value={rate} disabled={disabled}
          aria-describedby={unavailableDescription}
          aria-invalid={formErrors.rate ? true : undefined} aria-errormessage={formErrors.rate ? errorId("rate") : undefined}
          onChange={(event) => { invalidateResult(); setRate(event.currentTarget.value); clearFormErrors("rate"); }} />
      </div>
      {Object.keys(formErrors).length > 0 && <ul role="alert" className="voice-errors">
        {(Object.entries(formErrors) as [FormField, string][]).map(([field, message]) => <li key={field} id={errorId(field)}>{message}</li>)}
      </ul>}
      <p><button type="submit" disabled={disabled} aria-describedby={unavailableDescription} aria-busy={pending === "synthesize"}>{pending === "synthesize" ? "Synthesizing…" : "Synthesize"}</button>
        {voice.streamSynthesize && <button type="button" disabled={disabled}
          onClick={() => void synthesizeText(text, "text", true)}>Stream synthesis</button>}</p>
    </form>

    {voice.readOutput && <form aria-label="Reopen a saved synthesis" onSubmit={(event) => void reopen(event)}>
      <div className="voice-field"><label htmlFor={scopedId("voice-output-id")}>Synthesis artifact ID</label>
        <input id={scopedId("voice-output-id")} value={outputId} onChange={(event) => { invalidateResult(); setOutputId(event.currentTarget.value); }}
          maxLength={128} autoComplete="off" disabled={locked || pending !== null || placement.phase === "pending"} /></div>
      <div className="voice-field"><label htmlFor={scopedId("voice-output-version")}>Artifact version ID (optional)</label>
        <input id={scopedId("voice-output-version")} value={outputVersionId}
          onChange={(event) => { invalidateResult(); setOutputVersionId(event.currentTarget.value); }}
          maxLength={128} autoComplete="off" disabled={locked || pending !== null || placement.phase === "pending"} /></div>
      <p><button type="submit" disabled={locked || pending !== null || placement.phase === "pending" || !validOutputId || !validOutputVersion}>Reopen synthesis</button></p>
    </form>}

    <p role="status" aria-live="polite" aria-atomic="true" data-synthesis-status>
      {pending === "read" ? "Reading the saved synthesis." : pending === "synthesize" && streamSamples !== null
        ? `Receiving PCM: ${streamSamples} samples. Verifying the registered output before playback.`
        : pending === "synthesize" ? "Synthesizing with the local model. The result is shown only after the host registers it." : shown?.via === "reopened" ? "Saved synthesis reopened." : shown?.scope === "phrase" ? "Phrase preview registered." : shown ? "Synthesis registered." : resultStale ? "Inputs changed. Synthesize again or reopen a saved clip to review it." : "Nothing synthesized yet."}
    </p>

    {failure && <div role="alert" className="voice-failure" data-failure-code={failure.code} data-failure-tone={failure.tone}>
      <h3>{TONE_HEADING[failure.tone]}</h3>
      <p><code>{failure.code}</code> {failure.text}</p>
    </div>}

    {shown && <section ref={resultSection} aria-labelledby={scopedId("voice-result-title")} className="voice-result" data-synthesis-result>
      <h3 id={scopedId("voice-result-title")} ref={resultHeading} tabIndex={-1}>{shown.scope === "phrase" ? "Synthesized phrase preview" : "Synthesized clip"}</h3>
      <dl>
        <dt>Voice</dt><dd data-result-voice>{shown.view.voice}</dd>
        <dt>Locale</dt><dd>{shown.view.locale ?? "not reported"}</dd>
        <dt>Model</dt><dd>{shown.view.model.modelId} (revision <code>{shown.view.model.revision}</code>)</dd>
        <dt>Model manifest</dt><dd><code className="voice-hash">{shown.view.model.manifestSha256}</code></dd>
        <dt>Model weights</dt><dd><code className="voice-hash">{shown.view.model.weightsSha256}</code></dd>
        <dt>Duration</dt><dd data-result-duration>{(shown.view.durationMillis / 1000).toFixed(2)} s</dd>
        <dt>Sample rate</dt><dd>{shown.view.sampleRate} Hz, mono</dd>
        <dt>Artifact</dt><dd><code>{shown.view.artifact.artifactId}</code></dd>
        <dt>Version</dt><dd><code>{shown.view.artifact.artifactVersionId}</code></dd>
        <dt>Outcome</dt><dd>{shown.via === "reopened" ? "Reopened the stored clip." : shown.via === "replayed" ? "Replayed: the same request identifier returned the existing clip." : "Created."}</dd>
      </dl>
      {shown.view.note && <p>{shown.view.note}</p>}
      <DevVerifiedContent key={shown.view.artifact.artifactVersionId} reader={verifiedVoiceReader}
        artifact={shown.view.artifact} kind="wav" locked={locked} {...(renderWavPlayer ? { renderWavPlayer } : {})} />
      {onInspectSourceRights && <p>
        <button type="button" disabled={locked} onClick={() => onInspectSourceRights(shown.view.artifact)}>
          Inspect source rights
        </button>
        {" "}Opens the rights inspector for this exact version. No rights are granted by opening it.
      </p>}
      {onOpenInMixer && <>
        <p><button type="button" disabled={locked || !verifiedVoiceReader || mixerRead.phase === "loading"}
          onClick={() => void openInMixer()} aria-describedby={scopedId("voice-mixer-status")}>Open verified clip in mixer</button></p>
        <p id={scopedId("voice-mixer-status")} role={mixerRead.phase === "failed" ? "alert" : "status"} aria-live="polite">
          {!verifiedVoiceReader ? "This host exposes no content route to verify the clip."
            : mixerRead.phase === "loading" ? "Verifying the exact clip before opening the mixer."
            : mixerRead.phase === "failed" ? mixerRead.text
            : mixerRead.phase === "opened" ? "The exact clip was opened in the mixer. No mix was submitted."
            : "The mixer opens this exact version with mono 24 to 48 kHz conversion selected. The host checks current source-use authority when a mix is submitted."}
        </p>
      </>}
      <p>
        <button type="button" onClick={() => void inspectTimeline()} disabled={locked || !voice.addToTimeline || placement.phase === "pending"
          || (placement.phase === "placed" && !placement.placement.observedOnly)}
          aria-describedby={scopedId("voice-timeline-status")}>{placement.phase === "pending" && !placement.reading ? "Adding to timeline…" : "Add to timeline"}</button>
      </p>
      <p id={scopedId("voice-timeline-status")} role="status" aria-live="polite" aria-atomic="true" data-timeline-status={placement.phase}>
        {!voice.addToTimeline && "This host exposes no project timeline to this page."}
        {voice.addToTimeline && placement.phase === "idle" && "Requests placement of this exact version as an audio clip. The host checks current exact-version source-use authority and may refuse; this page does not treat stock-model licensing as that authority."}
        {placement.phase === "pending" && (placement.reading ? "Checking the saved revision…" : "Writing and verifying the audio clip…")}
        {placement.phase === "placed" && placement.placement.observedOnly && `Found clip ${placement.placement.clipId} on audio track ${placement.placement.trackId} in project ${placement.placement.projectId}, revision ${placement.placement.revisionId}. This confirms the saved version only. No new edit or permission was requested.`}
        {placement.phase === "placed" && !placement.placement.observedOnly && `Added clip ${placement.placement.clipId} to audio track ${placement.placement.trackId} of project ${placement.placement.projectId} (revision ${placement.placement.revisionId}).`}
        {placement.phase === "failed" && placement.text}
      </p>
      {voice.readTimelinePlacement && <details key={`placement-${shown.view.artifact.artifactVersionId}`}>
        <summary>Check a saved timeline placement</summary>
        <p>Check this exact audio version in a previous revision without editing the project.</p>
        <form aria-label="Check a saved timeline placement" onSubmit={(event) => {
          event.preventDefault();
          const fields = new FormData(event.currentTarget);
          void inspectTimeline({ projectId: String(fields.get("projectId")).trim(),
            revisionId: String(fields.get("revisionId")).trim() });
        }}>
          <label className="voice-field">Project ID<input name="projectId" required maxLength={128}
            disabled={locked || placement.phase === "pending"} autoComplete="off" /></label>
          <label className="voice-field">Revision ID<input name="revisionId" required maxLength={128}
            disabled={locked || placement.phase === "pending"} autoComplete="off" /></label>
          <button type="submit" disabled={locked || placement.phase === "pending"}
            aria-describedby={scopedId("voice-timeline-status")}>Check saved revision</button>
        </form>
      </details>}
    </section>}
  </section>;
}
