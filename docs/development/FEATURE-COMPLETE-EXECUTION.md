# Media implementation plan for Luna

As of 2026-12-18 the [canonical register](remaining-work.json) records **82/102 VERIFIED, 20 OPEN (12 engineering, 8 journeys)** and one optional deferred adapter. The register owns task state and original acceptance. This plan describes how to finish the work from the paused checkout. Scoped DEV results retain their original limits, including J18’s generated-stock scenario and J21’s test identities.

## Autonomous completion policy

No recurring human participation for routine development rights, models, trust, technical decisions, configuration or objective qualification. Reuse authorized machine principals, licensed source catalog, actual measured qualification, and isolated DEV services. Do not request the same human input again. Do not bypass actual current rights, consent, device permission, retention, independent custody, or qualification authorities. Do not claim a human action occurred. Distinguish objective machine review and engineering acceptance from expressly human-specific product outcomes. Where the original source mandates an actual human decision or physical-device action, perform all authorized machine-executable work and retain only the genuine unmet requirement. Do not substitute fixtures or weaken acceptance. Product/release acceptance remains separate.

## First minute after resume

Use the read-only compact view to refresh the task list before starting any build or external operation.

```sh
node scripts/check-journey-selectors.mjs --open-tasks
```

The compact view reads OPEN tasks, owner paths, engineering approval scope, direct and indirect open prerequisites, and the next action. An indirect prerequisite can still block installed acceptance through a scoped VERIFIED task. Authorization to start engineering never grants source rights, a qualified provider, or a review decision.

## Completion plan for the 20 open tasks

### Current checkpoint

The isolated native DEV target `9cc8a12892646e27` now has verified core service
bindings, admission and pool telemetry, a licensed transcode source, and an
independently decoded codec fixture. Full capacity preflight stopped before
any load or role change because the owner policy snapshot is absent. The
root-managed target allowlist is also absent. A generated nonhuman video was
registered and replayed with exact byte readback after fixing Docker-hosted
upload completion. Capture rights, expiring consent and deployment TLS remain
unestablished. The target is running for authorized follow-up. No tier or
capture journey has qualified.

When the protected deployment inputs are available, verify their exact target
bindings and current approvals before running the unchanged fixed-tier schedule
or staging the video. Continue independent engineering and scoped checks in the
meantime. The register retains all 20 open tasks and their acceptance criteria.

### Earlier capacity diagnostics

The packaged launcher now enables TCP_NODELAY for the JDK HTTP server. A
loopback probe of small responses measured approximately 41 ms median before
the option and 0.5 ms after it. The managed install succeeded and the isolated
DEV capacity run still served only 2/30 tier-1 admissions, with 28 client-shed
arrivals and no unresolved outcomes. Status p95 was 7.21 ms and admission p95
was 160.23 ms. Initial delegation creation and resolution averaged 50.8 ms and
51.7 ms respectively across three observations. The target was stopped after
restoration. No tier qualified, and the transport probe does not establish
capacity qualification.

Changes through `5efcba1b9` are pushed. Native Whisper timing and the real Kokoro-to-Whisper round trip passed with scoped DEV fixture rights. The tier-1 diagnostic still served 2/30 admissions. Its final candidate recorded initial delegation creation at 55.4 ms and resolve at 62.9 ms mean across three observations. All cancellation outcomes and temporary-role restoration were verified. No tier qualified.

These diagnostics identified the authenticated delegation round trip and durable hold-to-cancel cycle as bottlenecks. Preserve the 20 ms arrivals, exact persisted binding, live revocation checks, terminal cancellation proof and original tier sizes. Do not overlap source revalidation across a slow delegation check without an equivalent final revocation check. Production rights, qualified providers, assigned-human review, independent custody and physical permissions remain separate authorities. Record newly available evidence against the exact affected tasks.

### Earlier checkpoint

The runtime, outbox, capture and quality changes through `12cc6d9f0` were pushed to `origin/main`. Exclude the pre-existing private scratch directory from staging and builds.

1. **Route contract verified.** Initialize the mocked runtime’s metrics field. Both route cases passed with the original response and effect assertions. The selected cancellation, outbox and terminal manifest tests passed, including three PostgreSQL outbox integration cases.
2. **Review remaining persistence behavior.** The focused tests passed. Exercise any still-uncovered stale leases, revocation and competing cancellation before claiming full acceptance.
3. **Prevent stranded jobs and false success.** Reproduce refusal after reservation but before dispatch. For a single matching, locked, unstarted attempt, prove absence of leases, cancellation, outputs and effects before atomically recording `NO_EFFECT_PROVEN`, job failure and the lifecycle event. Check the V098 constraint and use a forward migration if required. Keep generic unclaimed-job guards intact. Test races, rollback and replay. Reconcile ambiguous effects as `UNKNOWN` using the original identity.
4. **Complete load-driver accounting.** Lane release now occurs under one lock. Run ID binding and exact terminal-event, receipt, output and lease checks passed against the drained diagnostic. The 79 focused Python tests passed. Check remaining tenant metadata and rejected or unsent slot handling before claiming qualification. Reconcile legacy journals separately. Never resubmit an ambiguous request.
5. **Review the other paused changes in parallel.** Capture checks passed 10 Python and 15 Node cases. J06 and J16 passed 8 and 23 focused cases respectively. Inspect the changed test inputs, source clocks and restart assumptions before reusing these results. Live recovery, model quality and human assessment remain outstanding.

Expired or released unmarked transcodes now enter fenced recovery. Focused real PostgreSQL/LocalStack and launcher restart tests passed. A live lease or a committed marker cannot be classified as no effect.

### First priority — tier 1 admission and cancellation

Candidate `c578d2f6` passed 40 focused launcher tests after overlapping source-rights and profile checks following workload authorization. The isolated diagnostic still served 2/30 admissions and 30/30 status reads (status p95 8.24 ms, admission p95 178.08 ms). Exact cancellation drain and role restoration passed, and the target was stopped. No measured window or higher tier ran. The next change must address the remaining delegation and hold-readback latency without changing the schedule or authority checks.

The latest isolated diagnostic, candidate `bfc96bce7`, served 30/30 status warmups at p95 9.63 ms and 2/30 admissions. It shed 28 arrivals. Mean admission time was 179.89 ms, hold verification p95 203.07 ms and cancellation p95 86.40 ms. Exact cancellation events and receipts were verified with no outputs or leases. The temporary role was removed and the target restored and stopped. No measured window or higher tier began.

1. **Check feasibility before another load run.** Trace one admission, authoritative hold readback and cancellation against the 20 ms arrival interval. Measure delegation, rights checks, activation, database writes and cleanup separately. Remove duplicate reads only when their transactions, authority and freshness are equivalent. Skip redundant cleanup only after durable terminal proof. If a lane remains occupied across scheduled arrivals, change the implementation within the concurrency contract. Do not hide waits, queue outside the measured interval or add lanes.
2. **Isolate the deployment.** Recheck the stopped capacity project's daemon, volumes, database identity, migrations, image pins, idle state, previous attempts, gateway limits and deployment policy. Confirm current authorization for the exact licensed source, operation, tenant and bounded duration. Use the existing owner mechanism for any permitted renewal. Keep the ordinary gateway unchanged. Use scoped load settings only on the verified isolated target. Arrange restoration and verify the original roles, gateway, source policy, idle database and service health on every exit.
3. **Run one bounded diagnostic after material fixes.** Confirm all scheduled warmups can be served with exact hold and cancellation proofs. Stop at the first incomplete warmup, retain the full denominator and diagnose the stage responsible. Advance only when the schedule is feasible. Missing authority or resource capacity blocks that run alone.
4. **Execute the unchanged PXD-296 schedule.** Run concurrent status/metadata and admission streams at 50 arrivals/s each. At each tier run three repetitions with 30 warmups and 1,000 measured operations per surface per repetition. Enforce admission p95 ≤500 ms and status p95 ≤300 ms, plus all original resource, deadline and error limits. Count every scheduled arrival. No retry, shedding, denial or unknown outcome can turn a failed run into a pass.

| Concurrency | CPUs | Memory | Task limit |
|---:|---:|---:|---:|
| 1 | 2 | 4,096 MiB | 128 |
| 16 | 4 | 8,192 MiB | 128 |
| 64 | 10 | 16,384 MiB | 256 |

Verify the 4,096 file descriptor limit per process, 20% headroom and actual container limits. Before heavy work check destination, home and scratch disk capacity, reserve at least 10 GiB after estimated peak use, and serialize managed builds and installs. Keep unrelated heavyweight work off the host during measurements.

### Completion criteria by workstream

The tables omit the `media.dev.` prefix. Start independent preparation in parallel. Use the register's direct and indirect prerequisites for each installed run. Its original acceptance criteria apply in full, including faults and recovery.

#### Capacity and operations

| Task | Work and completion criteria |
|---|---|
| `service-observability` | Reuse compatible private scrape, fire, clear and restart results. Verify bounded labels and absence of provider data on the installed build. Demonstrate the deployed SLOs across all three tiers and alert delivery and recovery through an authorized operator route. Keep external paging disabled until approved. |
| `load-and-quality-profiles` | Complete the schedule above and qualify the actual STT, TTS and vision profiles on frozen baseline and held-out inputs. Record deadlines, timeouts, errors, saturation, memory and file descriptors by tier and provider. Leave missing measurements explicit. |

#### Speech, voice and captions

| Task | Work and completion criteria |
|---|---|
| `stt-model-and-quality` | Establish authorization and disjoint provenance for Common Voice or consented app-domain references. Freeze the candidate, normalization and thresholds before evaluating WER, CER, latency, PCM and decoder termination. Reject invalid model pins and cross-actor data exposure. Reuse the provisional 100-clip result only within its original scope. |
| `stt-streaming-and-caption` | With qualified recognition and current session rights, exercise all 12 RPCs on real audio. Verify word times, partial and final revisions, exact correction parents, gaps, duplicate commits, restart and revocation. |
| `outcome-transcript-to-reviewed-captions` (J03) | Carry an authorized recording through qualified STT, correction, playback and assigned review. Read back the exact reviewed caption revision, timing and provenance. Verify stale parents, revoked access, cancellation, ambiguous delivery and recovery. |
| `tts-model-and-rights` | Pin the eligible voice, model, phoneme map and locale. Verify permitted purpose and applicable consent before synthesis. Independently decode and compare PCM checksum, timing, duration, playback and quality references. Cover absent voice, unsupported controls, revoke and embedding isolation. |
| `outcome-authorized-voice-synthesis` (J04) | Verify synthesis and timeline-use rights separately. Generate real audio, register the exact version, place it on the timeline and reopen the saved revision. Confirm refusal, cancellation and restart cannot create duplicate or unauthorized output. |

#### Capture and live recovery

| Task | Work and completion criteria |
|---|---|
| `camera-source-capture` | Reuse the emulator coverage. On this machine, use a physical camera and microphone only with current device permission. Verify indicators, native timestamps, bounded buffers, switching, unplug and revocation mid-frame with no leaked bytes. Keep the physical check open if the devices or permission are unavailable. |
| `outcome-live-session-recovery` (J29) | Verify the installed capture configuration, mutual TLS, authorized AV version, shared native clock and expiring `stream:video=capture` consent. Reproduce the intermittent 64-client failure and compare reconnect timing with the 30-second connection deadline. Preserve expiry. Inject actual loss and restart, reconcile the complete PXD-160 committed interval, then verify reconnect, replay, expiry and revocation without gaps or duplicates. |

#### Grounding, dubbing and review

| Task | Work and completion criteria |
|---|---|
| `multimodal-child-orchestration` | Bind qualified speech, vision and Document Intelligence children to the same licensed source version, tenant, clock and scoped rights. Prove bounded execution and durable parent recovery under mismatched timestamps, missing children, revocation and crashes. An unresolved required child must prevent completion. |
| `multimodal-grounding-and-quality` | Use separate calibration and held-out references for timed cues, regions and citations. Measure alignment, confidence provenance and thresholds. Test ambiguous clocks, contradictory evidence and replay. The three matching source cues establish input alignment only. |
| `outcome-grounded-cross-modal-result` (J06) | Run the licensed generated pack through real qualified children. Verify each returned citation against independent time and geometry references and the exact source version. Exercise wrong tenant, bad clock, denied rights and interrupted result readback. |
| `dubbing-and-translation` | Verify translation and voice rights for the exact source and locale. Diagnose the Spanish 36.36% WER on separate development material, freeze the candidate and retest against the unchanged 30% ceiling. Verify intelligibility, acoustic word boundaries and visual synchronization against independent references. Refuse unadmitted translation or cloning. |
| `outcome-translated-dubbed-video` (J16) | Render and decode the authorized translation, verify audio continuity and measured lip timing, and obtain the required human assessment of that exact version. Verify output recovery and refusal after revision or rights changes. |
| `outcome-version-specific-review` (J21) | Use an actual assigned human reviewer for the exact render and revision. Persist the decision and verify restart readback. Preserve the historical decision while refusing its use after an incompatible revision, reassignment or revocation. Test identities and agent reviews cannot satisfy this step. |

#### Delegation and provider availability

| Task | Work and completion criteria |
|---|---|
| `authorized-agent-delegation` | Connect the authenticated Tools host to canonical STT, TTS, vision and multimodal operations. Verify current actor, workspace membership, grant, policy, purpose and consent at dispatch and replay. Test redaction, wrong tenant, duplicate delivery, revocation and ambiguous retry with no provider bypass. |
| `outcome-authorized-agent-outcome` (J25) | Complete all four qualified effects through the host. Reconcile a lost response through authenticated durable readback after restart and prove each effect occurred exactly once. Verify denied cases produce no effects. |
| `outcome-eligible-provider-catalog` (J30) | With qualified model, voice, host and observability evidence, compare live eligibility with the API and UI. Exercise outage, recovery and rights loss. Verify unavailable choices cannot dispatch and restored choices return the exact registered result. |

#### Integration and preservation

| Task | Work and completion criteria |
|---|---|
| `cross-surface-integration-harness` | Check all 30 journey mappings and the 102 distinct selectors. Reuse compatible results and run affected native and hosted paths with real grants and providers. Verify actual outputs, denial, cancellation, `UNKNOWN` and restart. Check execution counts and skips. Selector coverage alone cannot close a journey. |
| `historical-artifact-retirement` | Preserve all 42 files until immutable custody and retention are authorized. Pin object versions and digests, obtain independent restoration verification, migrate consumers and check all links and authored definitions. Require explicit deletion authority before removing only the approved copies. Verify tree reduction and recovery afterward. |

### Finish and hand off

- Before each real effect, read back current source rights, identity, policy, consent and target scope. Continue unrelated work if a prerequisite is missing. Retry a blocked run only when its inputs change. Keep machine review, assigned human decisions and custody approvals distinct.
- Review each integrated change, run only affected checks, then verify each changed journey once on the frozen candidate. Reconcile unknown outcomes before any new dispatch. Preserve existing evidence when inputs and verification semantics match.
- Update each affected `NEXT` entry and its evidence in the register. Mark a row verified only after its complete original acceptance passes. Commit reviewed source and tests separately from generated outputs and private state. Verify the pushed revision against the intended remote.
- Completion means **102/102 core tasks verified**, all 30 journeys accounted for and no unresolved effects or temporary privileges. The optional data-cloud adapter remains deferred outside that denominator. Release qualification is separate.

## Reusable inputs and prior decisions

- **Deployment and sources.** J20 and J24 demonstrated the installed transcode profile. J22 used an independent receiver and J26 used isolated erasure. V099 and the product license registrar supply precedents for authorized inputs. Recheck each actual scope. The previous tier tests do not authorize a new target.
- **Speech.** The frozen SLR54 evaluation measured 47.62% WER with zero decoder failures. The interval crosses the provisional 55% gate and upstream training overlap is unknown. Use `python3 scripts/qualification/evaluate-buzzasr-nepali-development.py --check-evaluation` for readback without inference. FLEURS stays deferred.
- **Translation.** Preserve the 12-clip English Kokoro proxy (2.4% WER, 1.79% CER). On disjoint Spanish development inputs, compare Whisper Tiny with [Whisper Small](https://huggingface.co/openai/whisper-small) only if the requested profile permits it. Pin the revision and export. Separate recognition errors from pronunciation, translation and segmentation defects before retesting. Predicted timestamps cannot establish measured alignment.
- **Vision and grounding.** Reuse scoped DINO geometry, J05 licensed tracking, the J06 generated pack and installed Document Intelligence where compatible. Retain the parent and child binding from `d0c7e16d4`, exact version and rights checks from `37c229bc4` and typed evidence from `8d3dcbd85`.
- **Studio and publication.** Keep J01's pinned browser, masks and five approved images unchanged. J18's verified generated scenario uses `examples/media-reference-pack/j18-generated-creative-v1` and `prepareRender=j18-generated`. Preserve PXD-299's owner-authored branch, attribution and distinct profile. Reuse J09 render, J03 correction, J16 render and J21 test-identity results within their recorded limits.

The [previous 40-task plan](FEATURE-COMPLETE-EXECUTION-2026-12-15.md) and the 30-task packet list in Git at `e26f5da72` are historical.

## Historical checkpoint at the 72-task baseline

At this baseline, 72 rows were verified. The compact selector projection was checked against all 30 actual OPEN rows and a synthetic regression for closed/optional exclusion, deduplicated dependencies and historical evidence omission. Studio strict decoded-pixel comparison reuses the exact existing Explorer helper; its additional encoding regression passed in an isolated Node run against helper Git blob `ace93873bb6b38cfbff0c3ac9e96db6a14f39106`. Full Studio/browser and native provider/capacity/journey tests have not been run in this review; no task closure or fixed visual result is claimed.

## Usable headless artifact and job API

The existing local-development command crosswalk points here. The command’s submission receipt is not terminal job finality. Preserve request identity and reconcile known jobs through the existing public operations.
