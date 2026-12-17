import React from "react";
import { useAudioPlayer } from "@ghatana/ai-voice-ui-react/hooks";
import type { RegisteredArtifact } from "@audio-video/ui/screens";

/** Controls the same native element for the exact WAV already verified by DevVerifiedContent. */
export function DevVerifiedVoicePlayer({ url, artifact }: {
  readonly url: string;
  readonly artifact: RegisteredArtifact;
}): React.ReactElement {
  const [element, setElement] = React.useState<HTMLAudioElement | null>(null);
  const player = useAudioPlayer({ audioPath: url, audioElement: element });
  const duration = Number.isFinite(player.state.duration) ? player.state.duration : 0;
  return <section aria-label={`Voice player for ${artifact.artifactId}`}>
    <audio ref={setElement} src={url} controls preload="metadata"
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
  </section>;
}
