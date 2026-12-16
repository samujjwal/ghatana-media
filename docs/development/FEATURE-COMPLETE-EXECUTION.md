# Media implementation plan for Luna

**Implementation is paused. Resume only when the owner requests it.** The register currently has 62 verified and 40 open core tasks, plus one optional deferred task. No task is complete merely because a local fixture passes.

## First minute after resume

1. Open [remaining-work.json](remaining-work.json). It owns task state and evidence. Select an OPEN task below and read only its row, especially `where`, `progress`, `verificationEvidence`, `requires` and `acceptance`.
2. Inspect the working tree before editing. Preserve the interrupted moving-video work in `MediaDevProjectVideoFrames`, `MediaDevProjectRenderRuntime` and `FfmpegMultitrackRenderer` and its test. Its focused Gradle run had no confirmed verdict. Check its current result or run the focused test once, fix failures and commit only those files.
3. Dispatch independent rows to available Luna agents. Give each agent its own files and task ID. Start all useful independent work. Coordinate overlapping files and use the existing managed Gradle lock for shared builds. An unavailable input blocks only its dependent effect.
4. Resume a protected effect only when the named owner input changes. Reuse the original request or job ID after a lost reply. Keep uncertain outcomes UNKNOWN and reconcile read-only. Never dispatch a duplicate.

Copy this assignment into Luna.

> Take `media.dev.<task>`. Read its register row and the matching action below. Inspect current changes and reuse compatible results. Implement the next missing behavior in its existing owner, run focused checks and commit your files. Return the commit, exact checks and results, remaining input and retry trigger. Leave the register to the coordinator. Do not invent rights, approvals or completed effects.

## Coordinator rules

- One owner updates the affected register rows after each handoff. Record the next action and missing input in `progress`, and exact checks and source identities in `verificationEvidence`. Change `state` only when the original acceptance is met.
- Reuse the 62 verified tasks and compatible partial results. A new commit alone does not invalidate a check. Rerun only changed inputs, failed or interrupted checks and affected dependants. Run a full journey once on its integrated candidate.
- Use the existing task `requires` for integrated effects. Implement independent code and negative tests before dependencies are ready. Do not add approval meetings, inventories, evidence bundles or duplicate task ledgers.
- Keep real authorization, consent, rights, signing, custody and qualification intact. Fixture identities and test results do not authorize protected effects. Park a denied effect until its specific input changes.
- The [selector manifest](../../integration-tests/journey-selectors.v1.json) selects existing journey methods. A runnable selector does not prove acceptance. Use the [managed runbook](../../deploy/local-dev/README.md) for installed work and reuse the recovered target without resetting it.

## Work lanes

IDs below omit `media.dev.`. Each line is independently assignable for implementation. For full acceptance and paths, use the matching register row. Journey IDs refer to the existing selector manifest.

### Capture and recovery

- `stream-session-authority` — Keep the verified local fencing checks. Finish source-validated clock, current rights and consent, exhaustive prior outcomes and reconnect finality when the trusted source authority is available.
- `grpc-source-capture` — Reuse the bounded mTLS reader and cursor checks. Connect the actual authenticated peer and exact source index when supplied. Verify lost ACK and ordered EOS without redispatch.
- `camera-source-capture` — Reuse browser permission, bounds and unplug tests. Exercise a real device only with fresh permission and trusted clock/session inputs. The prior three-frame permission is spent.
- `outcome-live-session-recovery` · J-29 — Reuse the DEV restart, revoke, abort and 1/16/64 client results. Run the admitted source-clock and device-recovery path when available.

### Speech and voice

- `stt-model-and-quality` — Reuse the pinned Whisper checkpoint. Bind a runnable inference stack and authorized English/Nepali held-out references; measure WER, CER, latency, PCM and EOT. FLEURS stays deferred.
- `stt-streaming-and-caption` — Connect qualified audio to the canonical stream and exact transcript/correction/caption revisions. Verify gaps, revoke and restart.
- `tts-model-and-rights` — Bind the selected Piper/Kokoro profile, locale, license and current purpose consent. Independently decode audio and measure reference quality. Verify revoke and no embedding disclosure.
- `tts-streaming-and-finality` — Use admitted speech output for bounded streaming, exact-once persistence and lost-ACK recovery. Reuse existing refusal tests.
- `voice-workflow-ui` — Bind real consent, revocation and source-authorized timeline placement to existing controls. Verify playback, keyboard and responsive behavior.

### Vision and grounded results

- `vision-model-and-geometry` — Bind legally usable exact weights and independent annotated references. Measure geometry, tracking, EXIF/VFR and inverse letterbox; exercise worker failure and cancellation.
- `multimodal-child-orchestration` — Reuse bounded fanout and typed result checks. Connect admitted child attempts, propagate cancellation and verify durable parent recovery without false full success.
- `multimodal-grounding-and-quality` — Use independent ground truth and explicit thresholds. Check source/time/ROI correspondence, conflicting evidence, uncertainty and confidence provenance.
- `outcome-vision-detection-and-tracking` · J-05 — Reuse generated-source geometry and browser evidence. Run qualified detector against authorized annotated media and verify reopen/revoke.
- `outcome-grounded-cross-modal-result` · J-06 — Reuse installed DI and the scoped Big Buck Bunny OCR rule. Tears of Steel needs its own performer consent and exact Shared policy before the three-child positive and restart replay.

### Creative editing and Studio

- `tracked-region-reversible-edits` — Bind trusted tracks to the exact project revision and VFR mapping. Verify mask drift, stale CAS and byte-accurate undo.
- `dubbing-and-translation` — Reuse strict PCM timing checks. Connect admitted translation, voice and alignment profiles with current source rights; measure alignment and intelligibility.
- `recorder-mux-and-final-artifact` — Bind narration approval and credits to canonical publication. Decode MP4/VTT and verify partial rollback, replay and restart.
- `production-studio-host` — Reuse persisted-plan handoff and exact clip/review bindings. Finish remaining timeline, render, review and export interactions against the same revision.
- `outcome-brief-to-reviewed-media` · J-09 — Reuse the verified DEV render/restart handoff and unambiguous clip suggestions. Obtain current source rights and an assigned reviewer for the exact output.
- `outcome-reversible-tracked-edit` · J-11 — Reuse the DEV lineage, revocation and undo checks. Verify qualified tracks and independently compare rendered pixels and PTS.
- `outcome-translated-dubbed-video` · J-16 — Verify the licensed translated render against WAV, VTT and video timing. Obtain the required human assessment.
- `outcome-multitrack-finished-master` · J-18 — Reuse the canonical master selector and moving-video work. Wait for owner-authored ov-1, truthful narration, credits, source rights and admitted output profile/destination.

### Operations and agent execution

- `service-observability` — Connect the actual scrape and alert targets. Verify fire, authorized notification, clear and restart without provider data leakage.
- `load-and-quality-profiles` — Reuse the bounded harness. Measure qualified host/model baselines and quality budgets at 1/16/64 clients. Missing metrics stay unknown.
- `authorized-agent-delegation` — Connect the authenticated Tools host to the existing Media submission context. Reject forged identities and preserve durable claims and read-only reconciliation.
- `cross-surface-integration-harness` — Reuse compatible journey selectors and results. Fill only missing positive/fault/restart methods; run each integrated journey when its actual inputs are ready.
- `outcome-authorized-agent-outcome` · J-25 — Run the four authorized tools through the real host with typed fourth result. Verify duplicates, revocation, ambiguity and tenant isolation.
- `outcome-provider-outage-safe-path` · J-27 — Reuse no-fallback and UNKNOWN replay checks. Interrupt one authorized provider job and reconcile its original identity after restart.
- `outcome-eligible-provider-catalog` · J-30 — Reuse catalog refusal checks. Compare qualified admission and freshness with the UI before, during and after the same outage.

### Delivery, custody and recovery

- `outcome-durable-job-recovery` · J-20 — Use the owner-approved transcode profile, FFmpeg and destination. Interrupt and reconcile the same job, then decode the single 8 kHz mono FLAC.
- `outcome-version-specific-review` · J-21 — Obtain the assigned human reviewer’s decision on the immutable subject. Reopen it and prove version B cannot inherit approval.
- `outcome-acknowledged-delivery` · J-22 — Send only the approved version to the authorized receiver. Verify independent signed ACK, bytes, lost-ACK recovery and revocation.
- `outcome-offline-conflict-reconnect` · J-23 — Reuse scene and source-bound clip drivers, including the 400d37dac preflight. Supply exact authorized source and device-key custody; verify conflict, reload and receipt without duplicate.
- `outcome-structured-command-batch` · J-24 — Reuse read-only batch inspection. Run mixed results against the authorized profile/destination and reconcile uncertain jobs without redispatch.
- `outcome-retention-and-erasure` · J-26 — Reuse the isolated restore/inventory checks. Obtain the data owner’s erasable tree and retention decision; verify no resurrection and preserve lawful records.
- `historical-artifact-retirement` — Reuse the 42 verified exported blobs. Require approved immutable custody, retention, access and link migration before any removal.

### Additional creative outcomes

- `outcome-transcript-to-reviewed-captions` · J-03 — Carry licensed audio through qualified STT, exact correction and assigned review. Render captions and independently check timing.
- `outcome-authorized-voice-synthesis` · J-04 — Use current lawful voice authorization. Decode and reopen the timeline output, and verify denied locale/profile and revoke.
- `outcome-reference-continuity` · J-10 — Bind authorized references to the SceneGraph revision and admitted generation profile. Independently compare output and restart readback.
- `outcome-spatial-interactive-delivery` · J-28 — Bind approved coordinates, clock, viewer and destination. Check seam, poles, orientation, playback and authoritative receipt.

## Inputs that unblock protected effects

| Owner | Supply once for the affected rows |
|---|---|
| Device/security | Trusted peer, source clock, fresh device permission and offline key custody. PXD-160 remains NOT_ADMITTED until its source authority exists. |
| Deployment | PXD-291 profile, qualified FFmpeg and destination decisions via [V079 provisioning](../../deploy/local-dev/transcode-authority.sql), plus separate job-scoped reconciliation authority. |
| Review/receiver | Assigned reviewer for the exact revision, receiver-approved endpoint and independent ACK signing key. |
| Data custody | Authorized isolated erasure tree or immutable archive custody and retention decision, as applicable. |
| Rights/model | Exact licensed corpus, voices, detector weights, reference sets, consent, held-out thresholds and admitted providers for each purpose. |
| Operations/Tools | Actual alert channel, load budget and reference host; authenticated Tools workspace and Media submission context. |
| Project owner | J-18 ov-1, narration, credits and exact source-use authority. |

## Checkpoint

The committed source at `400d37dac` includes the source-bound J-23 driver and `c75293f18` includes unambiguous Studio clip suggestions. Their focused checks passed. Installed positive effects remain dependent on owner inputs. The moving-video files in the working tree were interrupted before a confirmed verdict and must be inspected on resume.

The [previous plan](FEATURE-COMPLETE-EXECUTION-2026-12-15.md) is retained for historical context. It does not select work. The [register](remaining-work.json) remains the task authority.

## Usable headless artifact and job API

The existing local-development command crosswalk points here. The command’s submission receipt is not terminal job finality. Preserve request identity and reconcile known jobs through the existing public operations.
