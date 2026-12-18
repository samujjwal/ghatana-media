import React from "react";
import { useAudioPlayer, useStemMixer } from "@ghatana/ai-voice-ui-react/hooks";
import type { RegisteredArtifact } from "@audio-video/ui/screens";

/** Controls the same native element for the exact WAV already verified by DevVerifiedContent. */
export function DevVerifiedVoicePlayer({ url, artifact }: {
  readonly url: string;
  readonly artifact: RegisteredArtifact;
}): React.ReactElement {
  const [element, setElement] = React.useState<HTMLAudioElement | null>(null);
  const player = useAudioPlayer({ audioPath: url, audioElement: element });
  const mixer = useStemMixer();
  const connection = React.useRef<(() => void) | null>(null);
  const [mixState, setMixState] = React.useState<"off" | "enabled" | "failed">("off");
  const [mixError, setMixError] = React.useState<string | null>(null);
  React.useEffect(() => () => {
    connection.current?.();
    connection.current = null;
  }, [element]);

  const enableMix = async (): Promise<void> => {
    if (!element) return;
    try {
      connection.current ??= mixer.registerStemElement("vocals", element);
      await mixer.resumeAudioContext();
      setMixState("enabled");
      setMixError(null);
    } catch {
      setMixState("failed");
      setMixError("The browser could not connect the voice preview mixer. Retry to resume audio.");
    }
  };
  const resumeMixForNativePlayback = (): void => {
    if (!connection.current) return;
    void mixer.resumeAudioContext().catch(() => {
      element?.pause();
      setMixState("failed");
      setMixError("The browser could not resume the voice preview mixer.");
    });
  };
  const voiceMix = mixer.state.stems.vocals!;
  const duration = Number.isFinite(player.state.duration) ? player.state.duration : 0;
  return <section aria-label={`Voice player for ${artifact.artifactId}`}>
    <audio ref={setElement} src={url} controls preload="metadata"
      onPlay={resumeMixForNativePlayback}
      aria-label={`Preview of WAV ${artifact.artifactId}`} data-verified-preview="wav" />
    <p><button type="button" disabled={!player.isReady} onClick={() => void player.toggle()}>
      {player.state.isPlaying ? "Pause voice clip" : "Play voice clip"}
    </button></p>
    <label className="voice-field">Playback position (seconds)
      <input type="range" min="0" max={duration} step="0.01" value={Math.min(player.state.currentTime, duration)}
        disabled={!player.isReady || duration <= 0} onChange={(event) => player.seek(Number(event.currentTarget.value))} />
    </label>
    <p role="status" aria-live="polite">{player.status === "failed" ? "Voice playback failed."
      : `Playback ${player.status}.`}</p>
    {player.error && <p role="alert">{player.error.message}</p>}
    <fieldset>
      <legend>Voice preview mix</legend>
      <p>These controls affect this verified preview only. They do not change the registered audio or authorize reuse.</p>
      {mixState !== "enabled" && <button type="button" disabled={!element || !mixer.audioGraphAvailable}
        onClick={() => void enableMix()}>Enable voice mix controls</button>}
      {!mixer.audioGraphAvailable && <p role="note">Web Audio mixing is unavailable in this browser.</p>}
      {mixState === "enabled" && <>
        <button type="button" aria-pressed={voiceMix.muted} onClick={() => mixer.toggleMute("vocals")}>Mute voice preview</button>
        <label>Voice preview volume
          <input type="range" min="0" max="2" step="0.01" value={voiceMix.volume}
            onChange={(event) => mixer.setVolume("vocals", Number(event.currentTarget.value))} />
        </label>
        {mixer.stereoPanAvailable && <label>Voice preview pan
          <input type="range" min="-1" max="1" step="0.01" value={voiceMix.pan}
            onChange={(event) => mixer.setPan("vocals", Number(event.currentTarget.value))} />
        </label>}
      </>}
      {mixError && <p role="alert">{mixError}</p>}
    </fieldset>
  </section>;
}
