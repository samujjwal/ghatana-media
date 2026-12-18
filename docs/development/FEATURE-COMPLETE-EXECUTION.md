# Media implementation plan for Luna

As of 2026-12-18 the [canonical register](remaining-work.json) records **82/102 VERIFIED, 20 OPEN (12 engineering, 8 journeys)** and one optional deferred adapter. The packets below describe the original 30 open tasks at `8dae83427cacbb4aa6e0c73da465f259de801c1e`. Use the live selection for current work. Scoped DEV results retain their original limits, including J18’s generated-stock scenario and J21’s test identities.

## Autonomous completion policy

No recurring human participation for routine development rights, models, trust, technical decisions, configuration or objective qualification. Reuse authorized machine principals, licensed source catalog, actual measured qualification, and isolated DEV services. Do not request the same human input again. Do not bypass actual current rights, consent, device permission, retention, independent custody, or qualification authorities. Do not claim a human action occurred. Distinguish objective machine review and engineering acceptance from expressly human-specific product outcomes. Where the original source mandates an actual human decision or physical-device action, perform all authorized machine-executable work and retain only the genuine unmet requirement; no fixture substitution or silent weakening. Product/release acceptance remains separate.

## First minute after resume

Run the read-only compact view (no Gradle, browser, manifest validation, or external calls):

```sh
node scripts/check-journey-selectors.mjs --open-tasks
```

The compact view reads OPEN tasks, owner paths, engineering approval scope, direct and indirect open prerequisites, and the next action. An indirect prerequisite can still block installed acceptance through a scoped VERIFIED task. Authorization to start engineering never grants source rights, a qualified provider, or a review decision.

### Original P0 guidance and current exceptions

1. **Reuse the real machine-authority paths already demonstrated.** The J20/J24 installed machine-approved transcode profile, independent J22 receiver, J26 isolated erasure, V099 licensed spatial input and product license registrar are precedents. Consume only their current permitted scopes. Do not create new trust frameworks or repeat their selectors. Use the recovered target state if actually bound to the active daemon; a different daemon or missing persistent volume is not the same target. Keep exact artifact/provider/host identities, isolated project/state and safe cleanup. Use existing managed build lock and actual target-bound provisioning; no worker self-grants.
2. **Capture/session.** Existing mixed AV clock, sealed-index mTLS provider, current source check, V096 prefix, provider close ACK and lost-response reconciliation exist. Complete actual scoped machine source/purpose and consent through existing authority; select a nonpersonal licensed sealed AV source and already authorized lab device where required. Derive complete PXD-160 reconciliation interval from the actual accepted/committed source sequence history, never a caller-asserted arbitrary interval; fail closed on missing facts. Finish stream, gRPC, camera and J29 in one implementation packet; use actual physical camera only with existing lawful device permission. Virtual source proves other behavior, not physical capture. No repeated expired device permission attempts.
3. **Speech inputs.** Use authorized Common Voice or consented app-domain evaluation inputs when available. Reuse the frozen 100-clip SLR54 result (47.62% WER, zero decoder failures). Its interval crosses the provisional 55% gate and upstream training overlap is unknown. FLEURS stays deferred. Read back the recorded result without inference using `python3 scripts/qualification/evaluate-buzzasr-nepali-development.py --check-evaluation`.
4. **Vision.** Reuse the verified scoped DINO geometry and J05 licensed tracking result. The earlier Florence recall miss remains candidate-specific. Production qualification and independent video references remain separate.
5. **STT/TTS and dubbing quality.** Retain existing official Whisper Tiny and successful 12-clip English stock Kokoro proxy (2.4% WER, 1.79% CER), but proxy is not human intelligibility or person consent. Complete exact stock voice/model/purpose and qualification through authorized owner mechanisms. Spanish J16 measured 36.36% WER > 30%; do not alter threshold, references, normalization or pretend predicted word timing is measured alignment. Separate recognition error from synthesis/translation/segmentation defects by examining exact source text, real WAV, predicted text and timing on separate Spanish development references. Select official multilingual `openai/whisper-small` as a bounded alternate candidate (https://huggingface.co/openai/whisper-small, publisher card Apache-2.0; 244M params), pin actual file/revision/export, measure Tiny vs Small on disjoint development, freeze profile before retest. No automatic substitution if requested provider profile does not permit it. If TTS pronunciation fails, improve the admitted voice/segmentation on development inputs. Verify independent decode, acoustic word boundaries, actual visual synchronization, output/recovery and full frozen quality. Genuine human assessment stays distinct.
6. **Multimodal/Tools.** Reuse existing J06 generated nonhuman+stock-voice pack, actual installed DI and DEV grounding positive, d0c7e16d4 parent/child and 37c229bc4 exact version/right recheck, 8d3dcbd85 typed evidence binding. No live-action performer dependency or DI rebuild. Complete actual authorized child and calibrated grounding profile against independent timed truth (separate calibration/holdout); do not report complete if required dimension absent. Compose existing authenticated Tools host and its exact actor/workspace/delegation into canonical STT/TTS/Vision/multimodal; run J25 four real effects, not three plus fixture ABSTAINED.
7. **Capacity.** Native Linux Docker passed the CPU, memory and pinned image preflight. The PXD-296 target still requires its own deployment policy snapshot, current source authorization and idle verification. Resolve the measured admission delay before fixed-tier execution. Reuse the private monitor drill and verify deployed alert delivery separately.
8. **Studio and recorder.** The strict J01 first-use and restart test passed with all five approved images unchanged after the project controls adopted consistent spacing. Reuse compatible scoped Studio and recorder results. Preserve the pinned browser, mask contract and exact decoded pixel comparison. An assigned-human review remains a separate outcome.
9. **J18 technical scenario selection.** P0 J18 requires authorized exact graphics and composition, not personal authorship of the slate. PXD-299's owner-authored ov-1 is a selected DEV scenario, not a universal legal requirement. The repository already has `examples/media-reference-pack/j18-generated-creative-v1` and separate `prepareRender=j18-generated` binding with exact generated-credit and stock narration hashes. Select that machine-authored branch for the autonomous engineering scenario. Reconcile the exact DEV source/profile and acceptance binding explicitly under ordinary technical delegation; preserve PXD-299's historical owner-authored branch and distinct profile, never relabel machine output as owner-authored. Preserve exact attribution, license, project/source version, policy, timeline, profile, output and fault checks. The existing generated J18 prior request was UNKNOWN; reconcile its exact identity read-only, no blind resubmission. Until the alternative is legitimately bound to the task's original product outcome and executes real authorized publication/readback, J18 remains OPEN. Do not invent owner authorship. 
10. **Reviews/retirement/finality.** Existing hosted J21 TEST review, licensed J09 render, J03 caption correction and J16 render work must not repeat unchanged. Use explicitly authorized machine reviewer for objective exact-version decisions only where source permits; genuine assigned human decision or human assessment is not machine outcome. Do not involve humans during this batch or lower original acceptance by renaming it; preserve narrow unmet terminal and complete all other behavior. Reuse 42/42 historical working-copy verification, use approved immutable archive with documented retention, exact object versions/hashes and independently verified restore; redirect active refs and verify before any authorized removal. No archive destination or retention authority means preserve in place, not repeated export or deletion. Cross-surface harness consumes existing 30 journey selector entries and compatible results; only missing/affected real positive/fault/readback tests; no final 24-hour soak until release.

### Large packets (10 + 10 + 10 = 30 original open IDs)

Checked mechanically against the live register at the baseline: 30 unique, zero missing or extra. Prefix each ID with `media.dev.`. Packet boundaries organize ownership, not sequential gates. Start all independent implementation; group affected verification after integration and close each original row when fully satisfied. A packet can complete across batches if actual dependencies are ready. Run at most one managed Gradle/install writer per shared checkout and bounded heavy model workers by measured host headroom.

| Packet | Original task IDs | Count |
|---|---|---:|
| A1 | `stream-session-authority`, `grpc-source-capture`, `camera-source-capture`, `outcome-live-session-recovery` | 4 |
| A2 | `stt-model-and-quality`, `stt-streaming-and-caption` | 2 |
| A3 | `tts-model-and-rights`, `tts-streaming-and-finality`, `voice-workflow-ui`, `outcome-authorized-voice-synthesis` | 4 |
| B1 | `vision-model-and-geometry`, `outcome-vision-detection-and-tracking` | 2 |
| B2 | `multimodal-child-orchestration`, `multimodal-grounding-and-quality`, `outcome-grounded-cross-modal-result` | 3 |
| B3 | `authorized-agent-delegation`, `outcome-authorized-agent-outcome` | 2 |
| B4 | `dubbing-and-translation`, `outcome-translated-dubbed-video`, `outcome-transcript-to-reviewed-captions` | 3 |
| C1 | `service-observability`, `load-and-quality-profiles`, `outcome-eligible-provider-catalog` | 3 |
| C2 | `recorder-mux-and-final-artifact` | 1 |
| C3 | `production-studio-host`, `outcome-brief-to-reviewed-media`, `outcome-multitrack-finished-master`, `outcome-version-specific-review` | 4 |
| C4 | `cross-surface-integration-harness`, `historical-artifact-retirement` | 2 |

## Coordinator rules

- Assign three disjoint implementation lanes: A1/A2/A3 stream/speech; B1/B2/B3/B4 model/grounding/Tools; C1/C2/C3/C4 infrastructure/Studio/recorder/custody. Start independent parts of B/C while A runs. Shared Java/Gradle operations use existing serialization; TS/browser-only checks can run separately. Do not use artificial packet ordering for actual dependency gates.
- Implement every locally actionable change in the large packet first; quick compile feedback as needed. Integrate, build once, verify grouped affected real positive/fault/restart/UI/quality cases, fix all failures together, repeat only materially affected/failed checks. Reuse existing compatible results (including prior completed tasks). No broad replay, repeat denied preflight, evidence campaign, or automatic re-download.
- Maintain current NEXT first line in each OPEN row; replace on material change; preserve earlier history and actual evidence. Only inspect full history when necessary. Update state only on original acceptance. Do not confuse fixture/TEST identity, machine proxy, current loaded model, development capability, production qualification or human decision.
- Use the existing managed selectors and exact target state. A cached Gradle build is fine; actual required test execution must not be silently UP-TO-DATE, skipped or missing. No forced full-tree clean. Browser target identity/caches and model artifacts reused. Separate ongoing runtime recovery from new dispatch; reuse exact original IDs for ambiguous outcomes.
- Continue all independent work if a genuinely external fact cannot be resolved autonomously. Report it once in the affected NEXT row and retry only on material input change. The user has directed no human participation in routine work. The mathematical batch targets are 72 -> 82 -> 92 -> 102, not claims or guarantees; do not fabricate any remaining human-specific or physical acceptance.

## Work lanes

Use the live OPEN selection and the first NEXT line on each applicable task. The register retains the original acceptance, where and how fields. The [previous 40-task plan](FEATURE-COMPLETE-EXECUTION-2026-12-15.md) is historical.

## Resolution outcomes, not recurring owner requests

Use the existing authorized mechanisms for technical selections. The open rows distinguish source and provider eligibility, independent quality evidence, deployed alerting and capacity, live capture, human review and archival custody. Reuse unchanged results when the selected inputs and verification program remain compatible.

## Historical checkpoint at the 72-task baseline

At this baseline, 72 rows were verified. The compact selector projection was checked against all 30 actual OPEN rows and a synthetic regression for closed/optional exclusion, deduplicated dependencies and historical evidence omission. Studio strict decoded-pixel comparison reuses the exact existing Explorer helper; its additional encoding regression passed in an isolated Node run against helper Git blob `ace93873bb6b38cfbff0c3ac9e96db6a14f39106`. Full Studio/browser and native provider/capacity/journey tests have not been run in this review; no task closure or fixed visual result is claimed.

## Usable headless artifact and job API

The existing local-development command crosswalk points here. The command’s submission receipt is not terminal job finality. Preserve request identity and reconcile known jobs through the existing public operations.
