/**
 * @ghatana/ai-voice-ui-react — components.
 */
import "@audio-video/ui/styles.css";

export { Waveform } from "./Waveform";
export type { WaveformProps } from "./Waveform";

export { StemTrack } from "./StemTrack";
export type { StemTrackProps } from "./StemTrack";

export { PhraseTimeline } from "./PhraseTimeline";
export type { PhraseTimelineProps } from "./PhraseTimeline";

export { TrainingProgress } from "./TrainingProgress";
export type { TrainingProgressProps } from "./TrainingProgress";

export { VoiceProductionWorkflow } from "./VoiceProductionWorkflow";
export type {
  VoiceCapabilityState,
  VoiceConsentState,
  VoiceConsentValidity,
  VoiceModelSummary,
  VoiceProductionWorkflowProps,
  VoiceSourceSummary,
} from "./VoiceProductionWorkflow";

export { AvWaveformElement, defineAvWaveform } from "./waveform-element";
export type { WaveformVariant } from "./waveform-element";
